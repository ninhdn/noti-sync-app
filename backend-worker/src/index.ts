import { SyncRoomDO } from './room-do';
import type { Env } from './types';

export { SyncRoomDO };

function corsHeaders(): Record<string, string> {
  return {
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, X-Room-Auth',
  };
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    const url = new URL(request.url);
    if (request.method === 'GET' && url.pathname === '/health') {
      return new Response(
        JSON.stringify({
          status: 'ok',
          service: 'noti-sync-worker',
          timestamp: Date.now(),
        }),
        {
          status: 200,
          headers: {
            'Content-Type': 'application/json; charset=utf-8',
            ...corsHeaders(),
          },
        },
      );
    }

    const match = url.pathname.match(
      /^\/api\/rooms\/([A-Za-z0-9_-]{4,128})\/(register|unregister|status|ws|sync|pending|ack)$/,
    );
    if (!match) {
      return new Response(JSON.stringify({ error: 'Route not found' }), {
        status: 404,
        headers: {
          'Content-Type': 'application/json; charset=utf-8',
          ...corsHeaders(),
        },
      });
    }

    const roomId = match[1];
    const action = match[2];

    try {
      const id = env.SYNC_ROOM.idFromName(roomId);
      const stub = env.SYNC_ROOM.get(id);

      const forwardUrl = new URL(request.url);
      forwardUrl.pathname = `/${action}`;
      const forwardedRequest = new Request(forwardUrl.toString(), request);
      const resp = await stub.fetch(forwardedRequest);

      if (resp.status === 101) {
        return resp;
      }

      const headers = new Headers(resp.headers);
      for (const [k, v] of Object.entries(corsHeaders())) {
        headers.set(k, v);
      }
      return new Response(resp.body, {
        status: resp.status,
        statusText: resp.statusText,
        headers,
      });
    } catch (err) {
      console.error(
        JSON.stringify({
          event: 'worker_error',
          roomId,
          action,
          error: err instanceof Error ? err.message : String(err),
        }),
      );
      return new Response(JSON.stringify({ error: 'Internal worker error' }), {
        status: 500,
        headers: {
          'Content-Type': 'application/json; charset=utf-8',
          ...corsHeaders(),
        },
      });
    }
  },
} satisfies ExportedHandler<Env>;
