import { sendFcmHighPriority } from './fcm';
import type {
  AckRequest,
  DeviceRegistration,
  Env,
  QueuedSyncItem,
  StoredDevice,
  SyncPayload,
} from './types';

const DEFAULT_QUEUE_TTL_MS = 24 * 60 * 60 * 1000;
const MAX_QUEUED_ITEMS = 200;
const MAX_SEEN_IDS = 500;

const KEY_AUTH_HASH = 'auth_hash';
const KEY_DEVICES = 'devices';
const KEY_SEEN_IDS = 'seen_ids';
const QUEUE_PREFIX = 'q:';

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
    },
  });
}

export async function sha256Hex(input: string): Promise<string> {
  const digest = await crypto.subtle.digest(
    'SHA-256',
    new TextEncoder().encode(input),
  );
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

export function constantTimeEqual(a: string, b: string): boolean {
  const encoder = new TextEncoder();
  const aBytes = encoder.encode(a);
  const bBytes = encoder.encode(b);
  const len = Math.max(aBytes.length, bBytes.length);
  let diff = aBytes.length ^ bBytes.length;
  for (let i = 0; i < len; i++) {
    diff |= (aBytes[i] ?? 0) ^ (bBytes[i] ?? 0);
  }
  return diff === 0;
}

export function isValidSyncPayload(obj: unknown): obj is SyncPayload {
  if (!obj || typeof obj !== 'object') return false;
  const p = obj as Record<string, unknown>;
  return (
    typeof p.sync_id === 'string' &&
    p.sync_id.length > 0 &&
    p.sync_id.length <= 128 &&
    typeof p.source_device_id === 'string' &&
    p.source_device_id.length > 0 &&
    p.source_device_id.length <= 128 &&
    (p.source_device_name === undefined ||
      (typeof p.source_device_name === 'string' && p.source_device_name.length <= 128)) &&
    typeof p.package_name === 'string' &&
    p.package_name.length > 0 &&
    p.package_name.length <= 256 &&
    typeof p.app_name === 'string' &&
    p.app_name.length <= 128 &&
    typeof p.title_encrypted === 'string' &&
    p.title_encrypted.length <= 8192 &&
    typeof p.body_encrypted === 'string' &&
    p.body_encrypted.length <= 16384 &&
    typeof p.timestamp === 'number' &&
    Number.isFinite(p.timestamp)
  );
}

export class SyncRoomDO {
  constructor(
    private readonly ctx: DurableObjectState,
    private readonly env: Env,
  ) {
    if (
      typeof WebSocketRequestResponsePair !== 'undefined' &&
      typeof this.ctx.setWebSocketAutoResponse === 'function'
    ) {
      this.ctx.setWebSocketAutoResponse(
        new WebSocketRequestResponsePair('{"type":"ping"}', '{"type":"pong"}'),
      );
    }
  }

  private getQueueTtlMs(): number {
    const parsed = Number(this.env.QUEUE_TTL_MS);
    return Number.isFinite(parsed) && parsed > 0 ? parsed : DEFAULT_QUEUE_TTL_MS;
  }

  private async verifyAuth(
    request: Request,
    url: URL,
    allowInitialize: boolean,
    allowQueryAuth: boolean,
  ): Promise<{ ok: true } | { ok: false; response: Response }> {
    const headerToken = request.headers.get('X-Room-Auth');
    const queryToken = allowQueryAuth ? url.searchParams.get('auth') : null;
    const rawToken = headerToken ?? queryToken;
    if (!rawToken || rawToken.trim().length < 8) {
      return {
        ok: false,
        response: jsonResponse({ error: 'Missing or invalid X-Room-Auth' }, 401),
      };
    }

    const incomingHash = await sha256Hex(rawToken.trim());
    const storedHash = await this.ctx.storage.get<string>(KEY_AUTH_HASH);

    if (!storedHash) {
      if (!allowInitialize) {
        return {
          ok: false,
          response: jsonResponse({ error: 'Room not initialized' }, 401),
        };
      }
      await this.ctx.storage.put(KEY_AUTH_HASH, incomingHash);
      return { ok: true };
    }

    if (!constantTimeEqual(storedHash, incomingHash)) {
      return {
        ok: false,
        response: jsonResponse({ error: 'Unauthorized room token' }, 401),
      };
    }

    return { ok: true };
  }

  private async getDevices(): Promise<Record<string, StoredDevice>> {
    return (await this.ctx.storage.get<Record<string, StoredDevice>>(KEY_DEVICES)) ?? {};
  }

  private async saveDevices(devices: Record<string, StoredDevice>): Promise<void> {
    await this.ctx.storage.put(KEY_DEVICES, devices);
  }

  private async getSeenIds(): Promise<Record<string, number>> {
    return (await this.ctx.storage.get<Record<string, number>>(KEY_SEEN_IDS)) ?? {};
  }

  private async saveSeenIds(seen: Record<string, number>, now = Date.now()): Promise<void> {
    const entries = Object.entries(seen)
      .filter(([, expiresAt]) => expiresAt > now)
      .sort((a, b) => a[1] - b[1]);
    const trimmed =
      entries.length > MAX_SEEN_IDS
        ? Object.fromEntries(entries.slice(entries.length - MAX_SEEN_IDS))
        : Object.fromEntries(entries);
    await this.ctx.storage.put(KEY_SEEN_IDS, trimmed);
  }

  private async listQueueItems(now = Date.now()): Promise<QueuedSyncItem[]> {
    const map = await this.ctx.storage.list<QueuedSyncItem>({ prefix: QUEUE_PREFIX });
    const expiredKeys: string[] = [];
    const active: QueuedSyncItem[] = [];

    for (const [key, item] of map.entries()) {
      if (item.expires_at <= now) {
        expiredKeys.push(key);
      } else {
        active.push(item);
      }
    }

    if (expiredKeys.length > 0) {
      await Promise.all(expiredKeys.map((k) => this.ctx.storage.delete(k)));
    }

    active.sort((a, b) => a.payload.timestamp - b.payload.timestamp);
    return active;
  }

  private getSocketDeviceId(ws: WebSocket): string | null {
    try {
      const tags = this.ctx.getTags(ws);
      if (tags && tags.length > 0 && tags[0]) {
        return tags[0];
      }
    } catch {
      // Fallback to attachment if getTags unavailable
    }
    try {
      const att = (
        ws as unknown as { deserializeAttachment?: () => { deviceId?: string } | null }
      ).deserializeAttachment?.();
      return att?.deviceId ?? null;
    } catch {
      return null;
    }
  }

  private async handleSyncPayload(payload: SyncPayload): Promise<{
    ok: true;
    sync_id: string;
    duplicate?: boolean;
    delivered_ws: number;
    delivered_fcm: number;
    queued_for: string[];
  }> {
    const now = Date.now();
    const ttlMs = this.getQueueTtlMs();
    const seen = await this.getSeenIds();

    if (seen[payload.sync_id] && seen[payload.sync_id] > now) {
      return {
        ok: true,
        sync_id: payload.sync_id,
        duplicate: true,
        delivered_ws: 0,
        delivered_fcm: 0,
        queued_for: [],
      };
    }

    const existingItem = await this.ctx.storage.get<QueuedSyncItem>(
      `${QUEUE_PREFIX}${payload.sync_id}`,
    );
    if (existingItem && existingItem.expires_at > now) {
      return {
        ok: true,
        sync_id: payload.sync_id,
        duplicate: true,
        delivered_ws: 0,
        delivered_fcm: 0,
        queued_for: [],
      };
    }

    // Prune expired and enforce max queue capacity
    const currentItems = await this.listQueueItems(now);
    if (currentItems.length >= MAX_QUEUED_ITEMS) {
      const overflow = currentItems.length - MAX_QUEUED_ITEMS + 1;
      await Promise.all(
        currentItems
          .slice(0, overflow)
          .map((item) => this.ctx.storage.delete(`${QUEUE_PREFIX}${item.payload.sync_id}`)),
      );
    }

    const queuedItem: QueuedSyncItem = {
      payload,
      received_at: now,
      expires_at: now + ttlMs,
      acked_by: [payload.source_device_id],
    };
    await this.ctx.storage.put(`${QUEUE_PREFIX}${payload.sync_id}`, queuedItem);
    seen[payload.sync_id] = now + ttlMs;
    await this.saveSeenIds(seen, now);

    const desiredAlarm = now + ttlMs + 5000;
    const existingAlarm = await this.ctx.storage.getAlarm?.();
    if (!existingAlarm || existingAlarm > desiredAlarm) {
      await this.ctx.storage.setAlarm?.(desiredAlarm);
    }

    const devices = await this.getDevices();
    const peerDevices = Object.values(devices).filter(
      (d) => d.device_id !== payload.source_device_id,
    );

    // 1. Real-time WebSocket push to all connected peer sockets
    const frame = JSON.stringify({ type: 'sync', payload });
    let deliveredWs = 0;
    const deliveredWsDevices = new Set<string>();
    const sockets = this.ctx.getWebSockets();
    for (const ws of sockets) {
      const targetDeviceId = this.getSocketDeviceId(ws);
      if (!targetDeviceId || targetDeviceId === payload.source_device_id) {
        continue;
      }
      try {
        ws.send(frame);
        if (!deliveredWsDevices.has(targetDeviceId)) {
          deliveredWsDevices.add(targetDeviceId);
          deliveredWs++;
        }
      } catch {
        // Socket may be closing; offline queue preserves delivery
      }
    }

    // 2. Parallel FCM HTTP v1 High-Priority data-only push to registered peer tokens
    let deliveredFcm = 0;
    const fcmTargets = peerDevices.filter((d) => Boolean(d.fcm_token));
    if (fcmTargets.length > 0) {
      const results = await Promise.allSettled(
        fcmTargets.map((d) => sendFcmHighPriority(this.env, d.fcm_token!, payload)),
      );
      let devicesModified = false;
      results.forEach((r, idx) => {
        if (r.status === 'fulfilled') {
          if (r.value.ok) {
            deliveredFcm++;
          } else if (r.value.invalidToken) {
            const targetId = fcmTargets[idx].device_id;
            if (devices[targetId]?.fcm_token) {
              devices[targetId] = {
                ...devices[targetId],
                fcm_token: undefined,
              };
              devicesModified = true;
            }
          }
        }
      });
      if (devicesModified) {
        await this.saveDevices(devices);
      }
    }

    return {
      ok: true,
      sync_id: payload.sync_id,
      delivered_ws: deliveredWs,
      delivered_fcm: deliveredFcm,
      queued_for: peerDevices.map((d) => d.device_id),
    };
  }

  private async handleAck(deviceId: string, syncIds: string[]): Promise<number> {
    if (!deviceId || syncIds.length === 0) return 0;
    const devices = await this.getDevices();
    const totalDevices = Object.keys(devices).length;
    let ackedCount = 0;

    for (const syncId of syncIds) {
      const key = `${QUEUE_PREFIX}${syncId}`;
      const item = await this.ctx.storage.get<QueuedSyncItem>(key);
      if (!item) continue;

      if (!item.acked_by.includes(deviceId)) {
        item.acked_by.push(deviceId);
      }
      ackedCount++;

      const expectedPeerCount = Object.values(devices).filter(
        (d) => d.device_id !== item.payload.source_device_id,
      ).length;
      const peerAckCount = item.acked_by.filter(
        (id) => id !== item.payload.source_device_id,
      ).length;

      if (totalDevices > 0 && expectedPeerCount > 0 && peerAckCount >= expectedPeerCount) {
        await this.ctx.storage.delete(key);
      } else {
        await this.ctx.storage.put(key, item);
      }
    }
    return ackedCount;
  }

  async alarm(): Promise<void> {
    const now = Date.now();
    await this.listQueueItems(now);
    const seen = await this.getSeenIds();
    await this.saveSeenIds(seen, now);
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;
    const allowInit = path === '/register';

    const authResult = await this.verifyAuth(request, url, allowInit, path === '/ws');
    if (!authResult.ok) {
      return authResult.response;
    }

    if (request.method === 'POST' && path === '/unregister') {
      const body = (await request.json().catch(() => null)) as { device_id?: string } | null;
      const deviceId = body?.device_id?.trim();
      if (!deviceId) {
        return jsonResponse({ error: 'device_id is required' }, 400);
      }
      const devices = await this.getDevices();
      const removed = Boolean(devices[deviceId]);
      if (removed) {
        delete devices[deviceId];
        await this.saveDevices(devices);
      }
      const sockets = this.ctx.getWebSockets(deviceId);
      for (const ws of sockets) {
        try {
          ws.close(1000, 'unregistered');
        } catch {
          // Ignore already-closed sockets
        }
      }
      return jsonResponse({ ok: true, removed });
    }

    if (request.method === 'POST' && path === '/register') {
      const body = (await request.json().catch(() => null)) as DeviceRegistration | null;
      if (!body || !body.device_id || !body.device_name) {
        return jsonResponse({ error: 'device_id and device_name are required' }, 400);
      }
      const devices = await this.getDevices();
      const prev = devices[body.device_id];
      devices[body.device_id] = {
        device_id: body.device_id,
        device_name: body.device_name,
        device_model: body.device_model ?? prev?.device_model,
        is_china_rom: body.is_china_rom ?? prev?.is_china_rom ?? false,
        fcm_token:
          body.fcm_token !== undefined ? body.fcm_token : prev?.fcm_token,
        last_seen_at: Date.now(),
      };
      await this.saveDevices(devices);
      return jsonResponse({
        ok: true,
        device: devices[body.device_id],
        peers: Object.values(devices).filter((d) => d.device_id !== body.device_id),
      });
    }

    if (request.method === 'GET' && path === '/status') {
      const devices = await this.getDevices();
      const queue = await this.listQueueItems();
      const deviceStatuses = Object.values(devices).map((d) => ({
        ...d,
        ws_online: this.ctx.getWebSockets(d.device_id).length > 0,
      }));
      return jsonResponse({
        ok: true,
        devices: deviceStatuses,
        queued_count: queue.length,
      });
    }

    if (request.method === 'GET' && path === '/ws') {
      const upgradeHeader = request.headers.get('Upgrade');
      if (!upgradeHeader || upgradeHeader.toLowerCase() !== 'websocket') {
        return jsonResponse({ error: 'Expected Upgrade: websocket' }, 426);
      }
      const deviceId = url.searchParams.get('deviceId')?.trim();
      if (!deviceId) {
        return jsonResponse({ error: 'Missing deviceId query parameter' }, 400);
      }
      const sinceParam = Number(url.searchParams.get('since') ?? '0');
      const since = Number.isFinite(sinceParam) ? sinceParam : 0;

      const pair = new WebSocketPair();
      const client = pair[0];
      const server = pair[1];
      this.ctx.acceptWebSocket(server, [deviceId]);
      try {
        (
          server as unknown as { serializeAttachment?: (v: unknown) => void }
        ).serializeAttachment?.({ deviceId });
      } catch {
        // Optional in non-hibernation mocks
      }

      const devices = await this.getDevices();
      if (devices[deviceId]) {
        devices[deviceId].last_seen_at = Date.now();
        await this.saveDevices(devices);
      }

      // Immediately flush pending notifications for this device
      const queue = await this.listQueueItems();
      const pending = queue.filter(
        (item) =>
          item.payload.source_device_id !== deviceId &&
          !item.acked_by.includes(deviceId) &&
          item.payload.timestamp > since,
      );
      for (const item of pending) {
        try {
          server.send(JSON.stringify({ type: 'sync', payload: item.payload }));
        } catch {
          break;
        }
      }

      return new Response(null, { status: 101, webSocket: client });
    }

    if (request.method === 'POST' && path === '/sync') {
      const body = await request.json().catch(() => null);
      if (!isValidSyncPayload(body)) {
        return jsonResponse({ error: 'Invalid SyncPayload' }, 400);
      }
      const result = await this.handleSyncPayload(body);
      return jsonResponse(result);
    }

    if (request.method === 'GET' && path === '/pending') {
      const deviceId = url.searchParams.get('deviceId')?.trim();
      if (!deviceId) {
        return jsonResponse({ error: 'Missing deviceId query parameter' }, 400);
      }
      const sinceParam = Number(url.searchParams.get('since') ?? '0');
      const since = Number.isFinite(sinceParam) ? sinceParam : 0;
      const queue = await this.listQueueItems();
      const pending = queue
        .filter(
          (item) =>
            item.payload.source_device_id !== deviceId &&
            !item.acked_by.includes(deviceId) &&
            item.payload.timestamp > since,
        )
        .map((item) => item.payload);

      return jsonResponse({ ok: true, items: pending });
    }

    if (request.method === 'POST' && path === '/ack') {
      const body = (await request.json().catch(() => null)) as AckRequest | null;
      if (!body || !body.device_id || !Array.isArray(body.sync_ids)) {
        return jsonResponse({ error: 'device_id and sync_ids array required' }, 400);
      }
      const acked = await this.handleAck(body.device_id, body.sync_ids);
      return jsonResponse({ ok: true, acked });
    }

    return jsonResponse({ error: 'Not found' }, 404);
  }

  async webSocketMessage(ws: WebSocket, message: string | ArrayBuffer): Promise<void> {
    const raw =
      typeof message === 'string'
        ? message
        : new TextDecoder().decode(new Uint8Array(message));

    let parsed: Record<string, unknown>;
    try {
      parsed = JSON.parse(raw) as Record<string, unknown>;
    } catch {
      ws.send(JSON.stringify({ type: 'error', error: 'Invalid JSON frame' }));
      return;
    }

    const msgType = parsed.type;
    if (msgType === 'ping') {
      ws.send(JSON.stringify({ type: 'pong', ts: Date.now() }));
      return;
    }

    const deviceId = this.getSocketDeviceId(ws);
    if (msgType === 'ack' && Array.isArray(parsed.sync_ids) && deviceId) {
      const syncIds = parsed.sync_ids.filter((id): id is string => typeof id === 'string');
      await this.handleAck(deviceId, syncIds);
      ws.send(JSON.stringify({ type: 'ack_ok', count: syncIds.length }));
      return;
    }

    if (msgType === 'sync' && isValidSyncPayload(parsed.payload)) {
      const res = await this.handleSyncPayload(parsed.payload);
      ws.send(JSON.stringify({ type: 'sync_ok', ...res }));
      return;
    }

    ws.send(JSON.stringify({ type: 'error', error: 'Unsupported frame type' }));
  }

  async webSocketClose(
    ws: WebSocket,
    code: number,
    _reason: string,
    _wasClean: boolean,
  ): Promise<void> {
    try {
      ws.close(code, 'closed');
    } catch {
      // Ignore already-closed sockets
    }
  }

  async webSocketError(ws: WebSocket, _error: unknown): Promise<void> {
    try {
      ws.close(1011, 'socket error');
    } catch {
      // Ignore
    }
  }
}
