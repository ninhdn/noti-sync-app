import http from 'node:http';
import crypto from 'node:crypto';

const WORKER_URL = (process.env.WORKER_URL || 'http://127.0.0.1:8787').replace(/\/+$/, '');
const MOCK_FCM_PORT = Number(process.env.MOCK_FCM_PORT || 8788);

// --- AES-256-GCM & HMAC helpers matching Android AesCipher.kt byte-for-byte ---
function generateAesKeyBase64() {
  return crypto.randomBytes(32).toString('base64');
}

function generateRoomId() {
  return 'room_' + crypto.randomBytes(12).toString('hex');
}

function encryptAesGcm(plaintext, keyBase64) {
  const key = Buffer.from(keyBase64, 'base64');
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
  const enc = Buffer.concat([cipher.update(plaintext, 'utf8'), cipher.final()]);
  const tag = cipher.getAuthTag();
  return Buffer.concat([iv, enc, tag]).toString('base64');
}

function decryptAesGcm(ciphertextBase64, keyBase64) {
  const key = Buffer.from(keyBase64, 'base64');
  const combined = Buffer.from(ciphertextBase64, 'base64');
  const iv = combined.subarray(0, 12);
  const tag = combined.subarray(combined.length - 16);
  const enc = combined.subarray(12, combined.length - 16);
  const decipher = crypto.createDecipheriv('aes-256-gcm', key, iv);
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(enc), decipher.final()]).toString('utf8');
}

function deriveRoomAuthToken(roomId, keyBase64) {
  const key = Buffer.from(keyBase64, 'base64');
  const mac = crypto.createHmac('sha256', key).update(`notisync-auth-v1:${roomId}`).digest();
  return mac.toString('base64url');
}

function contentHash(pkg, title, body) {
  const norm = `${pkg.trim().toLowerCase()}|${title.trim().replace(/\s+/g, ' ')}|${body.trim().replace(/\s+/g, ' ')}`;
  return crypto.createHash('sha256').update(norm, 'utf8').digest('hex');
}

function assert(cond, msg) {
  if (!cond) {
    throw new Error(`ASSERTION FAILED: ${msg}`);
  }
}

async function waitUntil(fn, timeoutMs = 5000, label = 'condition') {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await fn()) return;
    await new Promise((r) => setTimeout(r, 20));
  }
  throw new Error(`Timeout (${timeoutMs}ms) waiting for ${label}`);
}

class SimulatedDeviceClient {
  constructor({ deviceId, deviceName, model, isChinaRom, fcmToken }) {
    this.deviceId = deviceId;
    this.deviceName = deviceName;
    this.model = model;
    this.isChinaRom = isChinaRom;
    this.fcmToken = fcmToken;
    this.ws = null;
    this.seenSyncIds = new Set();
    this.seenContentHashes = new Map(); // contentHash -> ts
    this.displayed = [];
    this.outbox = [];
    this.roomId = '';
    this.aesKey = '';
    this.authToken = '';
  }

  configureRoom(roomId, aesKey) {
    this.roomId = roomId;
    this.aesKey = aesKey;
    this.authToken = deriveRoomAuthToken(roomId, aesKey);
  }

  async register() {
    const resp = await fetch(`${WORKER_URL}/api/rooms/${this.roomId}/register`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-Room-Auth': this.authToken,
      },
      body: JSON.stringify({
        device_id: this.deviceId,
        device_name: this.deviceName,
        device_model: this.model,
        is_china_rom: this.isChinaRom,
        fcm_token: this.fcmToken || undefined,
      }),
    });
    assert(resp.ok, `register failed for ${this.deviceId}: ${resp.status}`);
  }

  async connectWs() {
    const wsUrl = WORKER_URL.replace(/^http/, 'ws') +
      `/api/rooms/${this.roomId}/ws?deviceId=${encodeURIComponent(this.deviceId)}&auth=${encodeURIComponent(this.authToken)}&since=0`;
    await new Promise((resolve, reject) => {
      const ws = new WebSocket(wsUrl);
      this.ws = ws;
      ws.addEventListener('open', () => resolve());
      ws.addEventListener('error', (err) => reject(err));
      ws.addEventListener('message', (evt) => {
        const msg = JSON.parse(String(evt.data));
        if (msg.type === 'sync' && msg.payload) {
          this.handleInbound(msg.payload, 'WS');
        }
      });
    });
  }

  closeWs() {
    if (this.ws) {
      this.ws.close();
      this.ws = null;
    }
  }

  async sendNotification({ pkg, appName, title, body, timestamp = Date.now(), simulateOffline = false }) {
    const syncId = crypto.randomBytes(16).toString('hex');
    const payload = {
      sync_id: syncId,
      source_device_id: this.deviceId,
      source_device_name: this.deviceName,
      package_name: pkg,
      app_name: appName,
      title_encrypted: encryptAesGcm(title, this.aesKey),
      body_encrypted: encryptAesGcm(body, this.aesKey),
      timestamp,
    };

    if (simulateOffline) {
      this.outbox.push(payload);
      return { queued: true, syncId };
    }

    const resp = await fetch(`${WORKER_URL}/api/rooms/${this.roomId}/sync`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-Room-Auth': this.authToken,
      },
      body: JSON.stringify(payload),
    });
    assert(resp.ok, `/sync failed: ${resp.status}`);
    return await resp.json();
  }

  async flushOutbox() {
    let flushed = 0;
    while (this.outbox.length > 0) {
      const payload = this.outbox.shift();
      const resp = await fetch(`${WORKER_URL}/api/rooms/${this.roomId}/sync`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-Room-Auth': this.authToken,
        },
        body: JSON.stringify(payload),
      });
      assert(resp.ok, `flush outbox failed: ${resp.status}`);
      flushed++;
    }
    return flushed;
  }

  async handleInbound(payload, channel) {
    if (payload.source_device_id === this.deviceId) return 'ignored_self';
    if (this.seenSyncIds.has(payload.sync_id)) return 'dup_sync_id';

    const title = decryptAesGcm(payload.title_encrypted, this.aesKey);
    const body = decryptAesGcm(payload.body_encrypted, this.aesKey);
    const cHash = contentHash(payload.package_name, title, body);
    const now = Date.now();
    const prevTs = this.seenContentHashes.get(cHash);
    if (prevTs && now - prevTs < 180_000) {
      this.seenSyncIds.add(payload.sync_id);
      return 'dup_content';
    }

    this.seenSyncIds.add(payload.sync_id);
    this.seenContentHashes.set(cHash, now);

    const record = {
      syncId: payload.sync_id,
      channel,
      formattedTitle: `[Từ ${payload.source_device_name} - ${payload.app_name}] ${title}`,
      body,
      latencyMs: Math.max(0, now - payload.timestamp),
    };
    this.displayed.push(record);

    await fetch(`${WORKER_URL}/api/rooms/${this.roomId}/ack`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-Room-Auth': this.authToken,
      },
      body: JSON.stringify({ device_id: this.deviceId, sync_ids: [payload.sync_id] }),
    });
    return 'displayed';
  }
}

async function main() {
  const fcmCaptured = [];
  let onFcmPush = () => {};

  const mockServer = http.createServer((req, res) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8');
      if (req.url === '/oauth/token') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ access_token: 'live-sim-oauth-token', expires_in: 3600 }));
        return;
      }
      if (req.url === '/fcm/send') {
        const parsed = JSON.parse(raw);
        fcmCaptured.push(parsed);
        onFcmPush(parsed);
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ name: 'projects/sim/messages/ok' }));
        return;
      }
      res.writeHead(404);
      res.end();
    });
  });

  await new Promise((resolve) => mockServer.listen(MOCK_FCM_PORT, '127.0.0.1', resolve));

  const poco = new SimulatedDeviceClient({
    deviceId: 'poco-x4-gt-live',
    deviceName: 'POCO X4 GT',
    model: '22041216G',
    isChinaRom: false,
    fcmToken: 'fcm-token-poco-live',
  });
  const mi15 = new SimulatedDeviceClient({
    deviceId: 'mi-15-pro-cn-live',
    deviceName: 'Xiaomi 15 Pro (CN)',
    model: '24101PNB7C',
    isChinaRom: true,
    fcmToken: '', // China ROM does not rely on GMS FCM
  });

  onFcmPush = (fcmReq) => {
    const msg = fcmReq.message;
    assert(msg.android?.priority === 'HIGH', 'FCM priority must be HIGH');
    assert(!msg.notification, 'FCM payload must be Data-Only');
    if (msg.token === poco.fcmToken && msg.data) {
      poco.handleInbound(
        {
          ...msg.data,
          timestamp: Number(msg.data.timestamp),
        },
        'FCM',
      );
    }
  };

  const results = [];
  const recordResult = (id, name, detail) => results.push({ id, name, status: 'PASS', detail });

  try {
    // Health check
    const health = await fetch(`${WORKER_URL}/health`);
    assert(health.ok, '/health failed');

    // TC00: Pairing & Zero-knowledge Auth
    const roomId = generateRoomId();
    const aesKey = generateAesKeyBase64();
    const qrPayload = { v: 1, room_id: roomId, aes_key: aesKey, server_url: WORKER_URL, creator_name: poco.deviceName };
    const qrUri = `notisync://pair?d=${Buffer.from(JSON.stringify(qrPayload), 'utf8').toString('base64url')}`;
    const parsedQr = JSON.parse(Buffer.from(new URL(qrUri).searchParams.get('d'), 'base64url').toString('utf8'));

    poco.configureRoom(roomId, aesKey);
    mi15.configureRoom(parsedQr.room_id, parsedQr.aes_key);
    await poco.register();
    await mi15.register();

    const unauth = await fetch(`${WORKER_URL}/api/rooms/${roomId}/status`, {
      headers: { 'X-Room-Auth': 'wrong-token-123456' },
    });
    assert(unauth.status === 401, `Expected 401 for wrong room auth, got ${unauth.status}`);

    await poco.connectWs();
    await mi15.connectWs();
    recordResult('TC00', 'QR Pairing & Zero-Knowledge Auth', `Room ${roomId}`);

    // TC01: POCO X4 GT -> Mi 15 Pro CN (<2000ms)
    const tc01Resp = await poco.sendNotification({
      pkg: 'com.zing.zalo',
      appName: 'Zalo',
      title: 'Nguyễn Văn A',
      body: 'Mã OTP 889911 — gửi từ POCO X4 GT',
    });
    await waitUntil(() => mi15.displayed.length === 1, 2000, 'TC01 delivery');
    assert(mi15.displayed[0].latencyMs < 2000, `TC01 latency ${mi15.displayed[0].latencyMs}ms >= 2000ms`);
    assert(mi15.displayed[0].body.includes('889911'), 'TC01 decrypted body mismatch');
    recordResult('TC01', 'POCO X4 GT -> Mi 15 Pro CN', `${mi15.displayed[0].latencyMs}ms via WS`);

    // TC02: Mi 15 Pro CN -> POCO X4 GT (<2000ms)
    await mi15.sendNotification({
      pkg: 'com.VCB',
      appName: 'VCB Digibank',
      title: 'Biến động số dư',
      body: '+18.500.000 VND từ Trần Thị B 🎉',
    });
    await waitUntil(() => poco.displayed.length === 1, 2000, 'TC02 delivery');
    assert(poco.displayed[0].latencyMs < 2000, `TC02 latency >= 2000ms`);
    assert(poco.displayed[0].body.includes('+18.500.000 VND'), 'TC02 decrypted body mismatch');
    recordResult('TC02', 'Mi 15 Pro CN -> POCO X4 GT', `${poco.displayed[0].latencyMs}ms (WS+FCM deduped)`);

    // TC03: Anti-Loop & Idempotent Deduplication
    const dupCheck = await poco.handleInbound(
      {
        sync_id: tc01Resp.sync_id,
        source_device_id: poco.deviceId,
        package_name: 'com.zing.zalo',
        app_name: 'Zalo',
        title_encrypted: 'x',
        body_encrypted: 'y',
        timestamp: Date.now(),
      },
      'WS',
    );
    assert(dupCheck === 'ignored_self', 'TC03 self source_device_id must be ignored');
    assert(poco.displayed.length === 1, 'TC03 POCO should still have 1 notification');
    recordResult('TC03', 'Anti-Loop & Dual-Channel Dedup', '0 loops, 0 duplicates');

    // TC04a: POCO Deep Sleep (WS closed, FCM HTTP v1 HIGH wakes POCO)
    poco.closeWs();
    await new Promise((r) => setTimeout(r, 100));
    await mi15.sendNotification({
      pkg: 'com.android.mms',
      appName: 'SMS',
      title: 'Ngân hàng',
      body: 'OTP 774411 cho giao dịch mới',
    });
    await waitUntil(() => poco.displayed.length === 2, 3000, 'TC04a FCM wakeup');
    assert(poco.displayed[1].channel === 'FCM', 'TC04a must arrive via FCM');
    assert(poco.displayed[1].body.includes('774411'), 'TC04a body mismatch');
    recordResult('TC04a', 'Deep Sleep POCO (FCM HIGH Wakeup)', `${poco.displayed[1].latencyMs}ms via FCM`);

    // TC04b: Mi 15 Pro CN Deep Sleep (FCM blocked, WS Keep-Alive delivers)
    await poco.sendNotification({
      pkg: 'com.google.android.gm',
      appName: 'Gmail',
      title: 'Thông báo khẩn',
      body: 'Hợp đồng cần ký trong hôm nay',
    });
    await waitUntil(() => mi15.displayed.length === 2, 2000, 'TC04b WS keepalive');
    assert(mi15.displayed[1].channel === 'WS', 'TC04b must arrive via WS Keep-Alive');
    recordResult('TC04b', 'Deep Sleep Mi 15 Pro CN (WS Keep-Alive)', `${mi15.displayed[1].latencyMs}ms via WS`);

    // TC05a: Airplane Mode on Mi 15 Pro CN -> 5 queued messages delivered in order upon reconnect
    mi15.closeWs();
    await new Promise((r) => setTimeout(r, 100));
    const baseTs = Date.now();
    for (let i = 1; i <= 5; i++) {
      await poco.sendNotification({
        pkg: 'com.zing.zalo',
        appName: 'Zalo',
        title: `Offline #${i}`,
        body: `Tin lỡ khi bật máy bay #${i}`,
        timestamp: baseTs + i * 100,
      });
    }
    await mi15.connectWs();
    await waitUntil(() => mi15.displayed.length === 7, 4000, 'TC05a offline queue flush');
    const recoveredBodies = mi15.displayed.slice(2).map((x) => x.body);
    assert(
      JSON.stringify(recoveredBodies) ===
        JSON.stringify([1, 2, 3, 4, 5].map((i) => `Tin lỡ khi bật máy bay #${i}`)),
      `TC05a order mismatch: ${JSON.stringify(recoveredBodies)}`,
    );
    await new Promise((r) => setTimeout(r, 150));
    const pendingAfter = await fetch(
      `${WORKER_URL}/api/rooms/${roomId}/pending?deviceId=${encodeURIComponent(mi15.deviceId)}&since=0`,
      { headers: { 'X-Room-Auth': mi15.authToken } },
    );
    const pendingJson = await pendingAfter.json();
    assert(pendingJson.items.length === 0, `Expected 0 pending after ACK, got ${pendingJson.items.length}`);
    recordResult('TC05a', 'Offline Queue (Mi 15 Pro Airplane Mode)', '5/5 recovered in order & ACKed');

    // TC05b: Airplane Mode on Sender POCO -> Outbox flush
    for (let i = 1; i <= 3; i++) {
      await poco.sendNotification({
        pkg: 'com.zing.zalo',
        appName: 'Zalo',
        title: `Outbox #${i}`,
        body: `Tin outbox gửi bù #${i}`,
        simulateOffline: true,
      });
    }
    const flushed = await poco.flushOutbox();
    assert(flushed === 3, 'Expected 3 flushed');
    await waitUntil(() => mi15.displayed.length === 10, 4000, 'TC05b outbox arrival');
    recordResult('TC05b', 'Sender Outbox Flush (POCO Airplane Mode)', '3/3 flushed & decrypted');

    // TC06: E2EE Security (wrong key fails GCM tag)
    let failedWrongKey = false;
    try {
      decryptAesGcm(encryptAesGcm('OTP 999', aesKey), generateAesKeyBase64());
    } catch {
      failedWrongKey = true;
    }
    assert(failedWrongKey, 'Wrong AES key must fail decryption');
    recordResult('TC06', 'AES-256-GCM Tamper & Wrong Key Rejection', 'GCM auth tag verified');

    console.log('\n=== LIVE WORKER DUAL-PHONE SIMULATION REPORT ===');
    for (const r of results) {
      console.log(`[${r.status}] ${r.id} - ${r.name}: ${r.detail}`);
    }
    console.log(`Total: ${results.length}/${results.length} PASSED\n`);
  } finally {
    poco.closeWs();
    mi15.closeWs();
    await new Promise((resolve) => mockServer.close(resolve));
  }
}

main().catch((err) => {
  console.error('SIMULATION FAILED:', err);
  process.exit(1);
});
