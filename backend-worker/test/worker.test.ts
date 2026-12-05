import http from 'node:http';
import crypto from 'node:crypto';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import worker, { SyncRoomDO } from '../src/index';
import { clearFcmTokenCache, sendFcmHighPriority } from '../src/fcm';
import type { Env, SyncPayload } from '../src/types';

class InMemoryStorage {
  private map = new Map<string, unknown>();
  private alarmTs: number | null = null;

  async getAlarm(): Promise<number | null> {
    return this.alarmTs;
  }

  async setAlarm(scheduledTime: number | Date): Promise<void> {
    this.alarmTs = typeof scheduledTime === 'number' ? scheduledTime : scheduledTime.getTime();
  }

  async get<T = unknown>(key: string): Promise<T | undefined> {
    const val = this.map.get(key);
    return val === undefined ? undefined : (structuredClone(val) as T);
  }

  async put<T = unknown>(key: string, value: T): Promise<void> {
    this.map.set(key, structuredClone(value));
  }

  async delete(key: string): Promise<boolean> {
    return this.map.delete(key);
  }

  async list<T = unknown>(options?: { prefix?: string }): Promise<Map<string, T>> {
    const result = new Map<string, T>();
    const prefix = options?.prefix ?? '';
    for (const [k, v] of this.map.entries()) {
      if (k.startsWith(prefix)) {
        result.set(k, structuredClone(v) as T);
      }
    }
    return result;
  }
}

class MockWebSocket {
  sent: string[] = [];
  closed = false;
  closeCode?: number;
  attachment: unknown = null;

  send(data: string | ArrayBuffer): void {
    const str =
      typeof data === 'string'
        ? data
        : new TextDecoder().decode(new Uint8Array(data));
    this.sent.push(str);
  }

  close(code?: number): void {
    this.closed = true;
    this.closeCode = code;
  }

  serializeAttachment(val: unknown): void {
    this.attachment = val;
  }

  deserializeAttachment(): unknown {
    return this.attachment;
  }
}

class MockDurableObjectState {
  storage = new InMemoryStorage();
  private sockets = new Map<MockWebSocket, string[]>();

  acceptWebSocket(ws: unknown, tags: string[] = []): void {
    this.sockets.set(ws as MockWebSocket, tags);
  }

  getWebSockets(tag?: string): WebSocket[] {
    const list: WebSocket[] = [];
    for (const [ws, tags] of this.sockets.entries()) {
      if (ws.closed) continue;
      if (!tag || tags.includes(tag)) {
        list.push(ws as unknown as WebSocket);
      }
    }
    return list;
  }

  getTags(ws: WebSocket): string[] {
    return this.sockets.get(ws as unknown as MockWebSocket) ?? [];
  }
}

function makePayload(overrides: Partial<SyncPayload> = {}): SyncPayload {
  return {
    sync_id: `sync_${Math.random().toString(36).slice(2)}`,
    source_device_id: 'poco-x4-gt',
    source_device_name: 'POCO X4 GT',
    package_name: 'com.zing.zalo',
    app_name: 'Zalo',
    title_encrypted: 'ENC_TITLE_BASE64',
    body_encrypted: 'ENC_BODY_BASE64',
    timestamp: Date.now(),
    ...overrides,
  };
}

describe('backend-worker SyncRoomDO & FCM HTTP v1', () => {
  let mockServer: http.Server;
  let mockBaseUrl = '';
  let capturedOAuthCalls: string[] = [];
  let capturedFcmRequests: Array<{ auth: string; body: Record<string, unknown> }> = [];
  let rsaPrivateKeyPem = '';

  beforeAll(async () => {
    const { privateKey } = crypto.generateKeyPairSync('rsa', {
      modulusLength: 2048,
      privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
      publicKeyEncoding: { type: 'spki', format: 'pem' },
    });
    rsaPrivateKeyPem = privateKey;

    mockServer = http.createServer((req, res) => {
      const chunks: Buffer[] = [];
      req.on('data', (c) => chunks.push(c));
      req.on('end', () => {
        const rawBody = Buffer.concat(chunks).toString('utf8');
        if (req.url === '/oauth/token') {
          capturedOAuthCalls.push(rawBody);
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              access_token: 'mock-google-oauth-token-123',
              expires_in: 3600,
              token_type: 'Bearer',
            }),
          );
          return;
        }
        if (req.url === '/fcm/send') {
          const parsed = JSON.parse(rawBody) as { message?: { token?: string } };
          if (parsed.message?.token === 'fcm-token-unregistered') {
            res.writeHead(404, { 'Content-Type': 'application/json' });
            res.end(
              JSON.stringify({
                error: {
                  code: 404,
                  message: 'Requested entity was not found.',
                  status: 'NOT_FOUND',
                  details: [{ errorCode: 'UNREGISTERED' }],
                },
              }),
            );
            return;
          }
          capturedFcmRequests.push({
            auth: req.headers.authorization ?? '',
            body: parsed as Record<string, unknown>,
          });
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ name: 'projects/test/messages/1' }));
          return;
        }
        res.writeHead(404);
        res.end();
      });
    });

    await new Promise<void>((resolve) => {
      mockServer.listen(0, '127.0.0.1', () => {
        const addr = mockServer.address();
        if (addr && typeof addr === 'object') {
          mockBaseUrl = `http://127.0.0.1:${addr.port}`;
        }
        resolve();
      });
    });
  });

  afterAll(async () => {
    await new Promise<void>((resolve) => mockServer.close(() => resolve()));
  });

  function createEnv(overrides: Partial<Env> = {}): Env {
    return {
      SYNC_ROOM: {} as DurableObjectNamespace,
      FCM_PROJECT_ID: 'noti-sync-test',
      FCM_CLIENT_EMAIL: 'fcm-sender@noti-sync-test.iam.gserviceaccount.com',
      FCM_PRIVATE_KEY: rsaPrivateKeyPem,
      FCM_OAUTH_ENDPOINT_OVERRIDE: `${mockBaseUrl}/oauth/token`,
      FCM_ENDPOINT_OVERRIDE: `${mockBaseUrl}/fcm/send`,
      ...overrides,
    };
  }

  it('responds to /health and rejects unknown routes', async () => {
    const env = createEnv();
    const healthResp = await worker.fetch(new Request('https://worker.local/health'), env);
    expect(healthResp.status).toBe(200);
    const healthJson = (await healthResp.json()) as { status: string };
    expect(healthJson.status).toBe('ok');

    const notFoundResp = await worker.fetch(new Request('https://worker.local/unknown'), env);
    expect(notFoundResp.status).toBe(404);
  });

  it('enforces zero-knowledge room authentication (401 on missing or wrong token)', async () => {
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(state as unknown as DurableObjectState, createEnv());

    // Cannot sync before room initialized
    const uninitResp = await room.fetch(
      new Request('https://do.local/status', {
        headers: { 'X-Room-Auth': 'valid-room-token-123' },
      }),
    );
    expect(uninitResp.status).toBe(401);

    // Register POCO X4 GT initializes room auth hash
    const regResp = await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-Room-Auth': 'valid-room-token-123',
        },
        body: JSON.stringify({
          device_id: 'poco-x4-gt',
          device_name: 'POCO X4 GT',
          device_model: '22041216G',
          is_china_rom: false,
          fcm_token: 'fcm-poco-token',
        }),
      }),
    );
    expect(regResp.status).toBe(200);

    // Wrong token is rejected with 401
    const badTokenResp = await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-Room-Auth': 'wrong-room-token-999',
        },
        body: JSON.stringify({
          device_id: 'mi-15-pro-cn',
          device_name: 'Xiaomi 15 Pro CN',
        }),
      }),
    );
    expect(badTokenResp.status).toBe(401);

    // Register Mi 15 Pro CN with valid token succeeds
    const regPeerResp = await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-Room-Auth': 'valid-room-token-123',
        },
        body: JSON.stringify({
          device_id: 'mi-15-pro-cn',
          device_name: 'Xiaomi 15 Pro (CN)',
          device_model: '24101PNB7C',
          is_china_rom: true,
        }),
      }),
    );
    expect(regPeerResp.status).toBe(200);
    const regPeerData = (await regPeerResp.json()) as {
      peers: Array<{ device_id: string }>;
    };
    expect(regPeerData.peers.map((p) => p.device_id)).toEqual(['poco-x4-gt']);
  });

  it('relays notifications bidirectionally over WebSocket without echoing to sender and sends high-priority data-only FCM', async () => {
    clearFcmTokenCache();
    capturedOAuthCalls = [];
    capturedFcmRequests = [];

    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(state as unknown as DurableObjectState, createEnv());
    const auth = 'room-secret-auth-token-abc';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({
          device_id: 'poco-x4-gt',
          device_name: 'POCO X4 GT',
          is_china_rom: false,
          fcm_token: 'fcm-token-poco',
        }),
      }),
    );
    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({
          device_id: 'mi-15-pro-cn',
          device_name: 'Xiaomi 15 Pro CN',
          is_china_rom: true,
        }),
      }),
    );

    const pocoWs = new MockWebSocket();
    const miWs = new MockWebSocket();
    state.acceptWebSocket(pocoWs, ['poco-x4-gt']);
    state.acceptWebSocket(miWs, ['mi-15-pro-cn']);

    // POCO -> Mi 15 Pro CN
    const payloadAtoB = makePayload({
      sync_id: 'sync_a_to_b_1',
      source_device_id: 'poco-x4-gt',
      source_device_name: 'POCO X4 GT',
    });
    const syncResp1 = await room.fetch(
      new Request('https://do.local/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify(payloadAtoB),
      }),
    );
    expect(syncResp1.status).toBe(200);
    const json1 = (await syncResp1.json()) as {
      delivered_ws: number;
      delivered_fcm: number;
    };
    expect(json1.delivered_ws).toBe(1);
    expect(json1.delivered_fcm).toBe(0); // Mi 15 Pro CN has no FCM token
    expect(miWs.sent).toHaveLength(1);
    expect(pocoWs.sent).toHaveLength(0); // Never echo back to sender

    // Mi 15 Pro CN -> POCO (both WS and FCM HTTP v1 HIGH priority data-only)
    const payloadBtoA = makePayload({
      sync_id: 'sync_b_to_a_1',
      source_device_id: 'mi-15-pro-cn',
      source_device_name: 'Xiaomi 15 Pro CN',
      package_name: 'com.VCB',
      app_name: 'VCB Digibank',
    });
    const syncResp2 = await room.fetch(
      new Request('https://do.local/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify(payloadBtoA),
      }),
    );
    expect(syncResp2.status).toBe(200);
    const json2 = (await syncResp2.json()) as {
      delivered_ws: number;
      delivered_fcm: number;
    };
    expect(json2.delivered_ws).toBe(1);
    expect(json2.delivered_fcm).toBe(1);
    expect(pocoWs.sent).toHaveLength(1);
    expect(miWs.sent).toHaveLength(1);

    expect(capturedOAuthCalls).toHaveLength(1);
    expect(capturedFcmRequests).toHaveLength(1);
    const fcmMessage = capturedFcmRequests[0].body.message as {
      token: string;
      notification?: unknown;
      android: { priority: string };
      data: Record<string, string>;
    };
    expect(capturedFcmRequests[0].auth).toBe('Bearer mock-google-oauth-token-123');
    expect(fcmMessage.token).toBe('fcm-token-poco');
    expect(fcmMessage.notification).toBeUndefined(); // MUST be data-only
    expect(fcmMessage.android.priority).toBe('HIGH');
    expect(fcmMessage.data.sync_id).toBe('sync_b_to_a_1');
    expect(fcmMessage.data.title_encrypted).toBe('ENC_TITLE_BASE64');

    // WebSocket ping/pong & ack frames
    await room.webSocketMessage(
      pocoWs as unknown as WebSocket,
      JSON.stringify({ type: 'ping' }),
    );
    expect(JSON.parse(pocoWs.sent[1]).type).toBe('pong');

    await room.webSocketMessage(
      pocoWs as unknown as WebSocket,
      JSON.stringify({ type: 'ack', sync_ids: ['sync_b_to_a_1'] }),
    );
    const pendingPoco = await room.fetch(
      new Request('https://do.local/pending?deviceId=poco-x4-gt', {
        headers: { 'X-Room-Auth': auth },
      }),
    );
    const pendingPocoJson = (await pendingPoco.json()) as { items: SyncPayload[] };
    expect(pendingPocoJson.items).toHaveLength(0);
  });

  it('queues offline notifications in order and clears after ACK (TC05)', async () => {
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(state as unknown as DurableObjectState, createEnv());
    const auth = 'offline-queue-auth-token';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({
          device_id: 'poco-x4-gt',
          device_name: 'POCO X4 GT',
        }),
      }),
    );
    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({
          device_id: 'mi-15-pro-cn',
          device_name: 'Xiaomi 15 Pro CN',
          is_china_rom: true,
        }),
      }),
    );

    const baseTs = Date.now();
    for (let i = 1; i <= 5; i++) {
      await room.fetch(
        new Request('https://do.local/sync', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
          body: JSON.stringify(
            makePayload({
              sync_id: `offline_sync_${i}`,
              source_device_id: 'poco-x4-gt',
              timestamp: baseTs + i * 1000,
            }),
          ),
        }),
      );
    }

    // Duplicate sync_id should be ignored idempotently
    const dupResp = await room.fetch(
      new Request('https://do.local/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify(
          makePayload({
            sync_id: 'offline_sync_3',
            source_device_id: 'poco-x4-gt',
            timestamp: baseTs + 3000,
          }),
        ),
      }),
    );
    expect(((await dupResp.json()) as { duplicate?: boolean }).duplicate).toBe(true);

    // Mi 15 Pro comes back online and polls /pending
    const pendingResp = await room.fetch(
      new Request('https://do.local/pending?deviceId=mi-15-pro-cn&since=0', {
        headers: { 'X-Room-Auth': auth },
      }),
    );
    const pendingData = (await pendingResp.json()) as { items: SyncPayload[] };
    expect(pendingData.items.map((x) => x.sync_id)).toEqual([
      'offline_sync_1',
      'offline_sync_2',
      'offline_sync_3',
      'offline_sync_4',
      'offline_sync_5',
    ]);

    // ACK all 5 items
    const ackResp = await room.fetch(
      new Request('https://do.local/ack', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({
          device_id: 'mi-15-pro-cn',
          sync_ids: pendingData.items.map((x) => x.sync_id),
        }),
      }),
    );
    expect(((await ackResp.json()) as { acked: number }).acked).toBe(5);

    // Queue is now empty
    const pendingAfter = await room.fetch(
      new Request('https://do.local/pending?deviceId=mi-15-pro-cn&since=0', {
        headers: { 'X-Room-Auth': auth },
      }),
    );
    expect(((await pendingAfter.json()) as { items: SyncPayload[] }).items).toHaveLength(0);
  });

  it('expires queued notifications past TTL', async () => {
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(
      state as unknown as DurableObjectState,
      createEnv({ QUEUE_TTL_MS: '50' }),
    );
    const auth = 'ttl-auth-token-123';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'poco', device_name: 'POCO' }),
      }),
    );
    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'mi15', device_name: 'Mi 15 Pro' }),
      }),
    );

    await room.fetch(
      new Request('https://do.local/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify(
          makePayload({ sync_id: 'ttl_expire_1', source_device_id: 'poco' }),
        ),
      }),
    );

    await new Promise((r) => setTimeout(r, 80));

    const pendingResp = await room.fetch(
      new Request('https://do.local/pending?deviceId=mi15', {
        headers: { 'X-Room-Auth': auth },
      }),
    );
    const pendingJson = (await pendingResp.json()) as { items: SyncPayload[] };
    expect(pendingJson.items).toHaveLength(0);
  });

  it('skips FCM cleanly when not configured', async () => {
    const res = await sendFcmHighPriority(
      { SYNC_ROOM: {} as DurableObjectNamespace },
      'some-token',
      makePayload(),
    );
    expect(res.ok).toBe(false);
    expect(res.skipped).toBe(true);
  });

  it('rejects ?auth= query param on HTTP endpoints (only allowed on /ws)', async () => {
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(state as unknown as DurableObjectState, createEnv());
    const auth = 'query-auth-secret-token';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'poco', device_name: 'POCO' }),
      }),
    );

    const statusQueryResp = await room.fetch(
      new Request(`https://do.local/status?auth=${encodeURIComponent(auth)}`),
    );
    expect(statusQueryResp.status).toBe(401);

    const statusHeaderResp = await room.fetch(
      new Request('https://do.local/status', {
        headers: { 'X-Room-Auth': auth },
      }),
    );
    expect(statusHeaderResp.status).toBe(200);
  });

  it('rejects oversized or invalid SyncPayload with 400', async () => {
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(state as unknown as DurableObjectState, createEnv());
    const auth = 'oversize-payload-auth';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'poco', device_name: 'POCO' }),
      }),
    );

    const badResp = await room.fetch(
      new Request('https://do.local/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify(
          makePayload({
            body_encrypted: 'A'.repeat(20_000),
          }),
        ),
      }),
    );
    expect(badResp.status).toBe(400);
  });

  it('clears stale fcm_token when FCM returns 404 UNREGISTERED', async () => {
    clearFcmTokenCache();
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(state as unknown as DurableObjectState, createEnv());
    const auth = 'fcm-unreg-token-auth';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({
          device_id: 'poco',
          device_name: 'POCO',
          fcm_token: 'fcm-token-unregistered',
        }),
      }),
    );
    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'mi15', device_name: 'Mi 15 Pro' }),
      }),
    );

    await room.fetch(
      new Request('https://do.local/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify(makePayload({ source_device_id: 'mi15' })),
      }),
    );

    const statusResp = await room.fetch(
      new Request('https://do.local/status', { headers: { 'X-Room-Auth': auth } }),
    );
    const statusJson = (await statusResp.json()) as {
      devices: Array<{ device_id: string; fcm_token?: string }>;
    };
    const poco = statusJson.devices.find((d) => d.device_id === 'poco');
    expect(poco?.fcm_token).toBeUndefined();
  });

  it('unregisters device via POST /unregister and closes its WebSocket', async () => {
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(state as unknown as DurableObjectState, createEnv());
    const auth = 'unregister-device-auth';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'poco', device_name: 'POCO' }),
      }),
    );
    const pocoWs = new MockWebSocket();
    state.acceptWebSocket(pocoWs, ['poco']);

    const unregResp = await room.fetch(
      new Request('https://do.local/unregister', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'poco' }),
      }),
    );
    expect(unregResp.status).toBe(200);
    expect(((await unregResp.json()) as { removed: boolean }).removed).toBe(true);
    expect(pocoWs.closed).toBe(true);

    const statusResp = await room.fetch(
      new Request('https://do.local/status', { headers: { 'X-Room-Auth': auth } }),
    );
    const statusJson = (await statusResp.json()) as { devices: unknown[] };
    expect(statusJson.devices).toHaveLength(0);
  });

  it('alarm() prunes expired queue items and seen_ids', async () => {
    const state = new MockDurableObjectState();
    const room = new SyncRoomDO(
      state as unknown as DurableObjectState,
      createEnv({ QUEUE_TTL_MS: '40' }),
    );
    const auth = 'alarm-cleanup-auth-token';

    await room.fetch(
      new Request('https://do.local/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify({ device_id: 'poco', device_name: 'POCO' }),
      }),
    );
    await room.fetch(
      new Request('https://do.local/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Room-Auth': auth },
        body: JSON.stringify(makePayload({ sync_id: 'alarm_expire_1', source_device_id: 'poco' })),
      }),
    );
    expect(await state.storage.getAlarm()).not.toBeNull();

    await new Promise((r) => setTimeout(r, 70));
    await room.alarm();

    const rawItem = await state.storage.get('q:alarm_expire_1');
    const seenIds = await state.storage.get<Record<string, number>>('seen_ids');
    expect(rawItem).toBeUndefined();
    expect(seenIds?.['alarm_expire_1']).toBeUndefined();
  });
});
