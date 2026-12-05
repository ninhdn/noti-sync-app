import type { Env, SyncPayload } from './types';

interface TokenCacheEntry {
  token: string;
  expiresAtMs: number;
}

const tokenCache = new Map<string, TokenCacheEntry>();

export function clearFcmTokenCache(): void {
  tokenCache.clear();
}

export function base64UrlEncodeBytes(bytes: Uint8Array): string {
  let binary = '';
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function base64UrlEncodeString(input: string): string {
  return base64UrlEncodeBytes(new TextEncoder().encode(input));
}

function pemToPkcs8Buffer(pem: string): ArrayBuffer {
  const normalized = pem.replace(/\\n/g, '\n');
  const base64Body = normalized
    .replace(/-----BEGIN PRIVATE KEY-----/g, '')
    .replace(/-----END PRIVATE KEY-----/g, '')
    .replace(/\s+/g, '');
  if (!base64Body) {
    throw new Error('Empty FCM private key PEM');
  }
  const binary = atob(base64Body);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

export async function createServiceAccountJwt(
  clientEmail: string,
  privateKeyPem: string,
  audience = 'https://oauth2.googleapis.com/token',
  nowSeconds = Math.floor(Date.now() / 1000),
): Promise<string> {
  const header = base64UrlEncodeString(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  const payload = base64UrlEncodeString(
    JSON.stringify({
      iss: clientEmail,
      scope: 'https://www.googleapis.com/auth/firebase.messaging',
      aud: audience,
      iat: nowSeconds,
      exp: nowSeconds + 3600,
    }),
  );
  const signingInput = `${header}.${payload}`;
  const key = await crypto.subtle.importKey(
    'pkcs8',
    pemToPkcs8Buffer(privateKeyPem),
    {
      name: 'RSASSA-PKCS1-v1_5',
      hash: 'SHA-256',
    },
    false,
    ['sign'],
  );
  const signature = await crypto.subtle.sign(
    'RSASSA-PKCS1-v1_5',
    key,
    new TextEncoder().encode(signingInput),
  );
  return `${signingInput}.${base64UrlEncodeBytes(new Uint8Array(signature))}`;
}

export async function getFcmAccessToken(env: Env): Promise<string | null> {
  if (env.FCM_ENDPOINT_OVERRIDE && env.FCM_PRIVATE_KEY === 'TEST_BYPASS') {
    return 'test-bypass-token';
  }
  if (!env.FCM_CLIENT_EMAIL || !env.FCM_PRIVATE_KEY) {
    return null;
  }

  const oauthEndpoint =
    env.FCM_OAUTH_ENDPOINT_OVERRIDE ?? 'https://oauth2.googleapis.com/token';
  const cacheKey = `${env.FCM_CLIENT_EMAIL}::${oauthEndpoint}`;
  const cached = tokenCache.get(cacheKey);
  if (cached && cached.expiresAtMs > Date.now() + 60_000) {
    return cached.token;
  }

  const assertion = await createServiceAccountJwt(
    env.FCM_CLIENT_EMAIL,
    env.FCM_PRIVATE_KEY,
    oauthEndpoint,
  );
  const body = new URLSearchParams({
    grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
    assertion,
  });

  const resp = await fetch(oauthEndpoint, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: body.toString(),
    signal: AbortSignal.timeout(5000),
  });
  if (!resp.ok) {
    const errText = await resp.text().catch(() => '');
    throw new Error(`FCM OAuth failed (${resp.status}): ${errText}`);
  }
  const data = (await resp.json()) as { access_token?: string; expires_in?: number };
  if (!data.access_token) {
    throw new Error('FCM OAuth response missing access_token');
  }
  const expiresInMs = Math.min((data.expires_in ?? 3600) * 1000, 55 * 60 * 1000);
  tokenCache.set(cacheKey, {
    token: data.access_token,
    expiresAtMs: Date.now() + expiresInMs,
  });
  return data.access_token;
}

export interface FcmSendResult {
  ok: boolean;
  skipped?: boolean;
  status?: number;
  error?: string;
  invalidToken?: boolean;
}

export async function sendFcmHighPriority(
  env: Env,
  targetToken: string,
  payload: SyncPayload,
): Promise<FcmSendResult> {
  if (!targetToken) {
    return { ok: false, skipped: true, error: 'Missing target token' };
  }
  if (!env.FCM_ENDPOINT_OVERRIDE && !env.FCM_PROJECT_ID) {
    return { ok: false, skipped: true, error: 'FCM not configured' };
  }

  const accessToken = await getFcmAccessToken(env);
  if (!accessToken) {
    return { ok: false, skipped: true, error: 'FCM credentials not configured' };
  }

  const fcmUrl =
    env.FCM_ENDPOINT_OVERRIDE ??
    `https://fcm.googleapis.com/v1/projects/${env.FCM_PROJECT_ID}/messages:send`;

  const fcmBody = {
    message: {
      token: targetToken,
      android: {
        priority: 'HIGH',
        ttl: '86400s',
      },
      data: {
        sync_id: payload.sync_id,
        source_device_id: payload.source_device_id,
        source_device_name: payload.source_device_name ?? '',
        package_name: payload.package_name,
        app_name: payload.app_name,
        title_encrypted: payload.title_encrypted,
        body_encrypted: payload.body_encrypted,
        timestamp: String(payload.timestamp),
      },
    },
  };

  try {
    const resp = await fetch(fcmUrl, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${accessToken}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify(fcmBody),
      signal: AbortSignal.timeout(5000),
    });
    if (!resp.ok) {
      const errText = await resp.text().catch(() => '');
      if (resp.status === 401 && env.FCM_CLIENT_EMAIL) {
        const oauthEndpoint =
          env.FCM_OAUTH_ENDPOINT_OVERRIDE ?? 'https://oauth2.googleapis.com/token';
        tokenCache.delete(`${env.FCM_CLIENT_EMAIL}::${oauthEndpoint}`);
      }
      const upperErr = errText.toUpperCase();
      const invalidToken =
        resp.status === 404 ||
        (resp.status === 400 &&
          (upperErr.includes('UNREGISTERED') ||
            upperErr.includes('INVALID_ARGUMENT') ||
            upperErr.includes('NOT A VALID FCM REGISTRATION TOKEN')));
      return { ok: false, status: resp.status, error: errText, invalidToken };
    }
    return { ok: true, status: resp.status };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : String(err),
    };
  }
}
