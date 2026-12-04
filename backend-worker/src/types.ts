export interface SyncPayload {
  sync_id: string;
  source_device_id: string;
  source_device_name?: string;
  package_name: string;
  app_name: string;
  title_encrypted: string;
  body_encrypted: string;
  timestamp: number;
}

export interface DeviceRegistration {
  device_id: string;
  device_name: string;
  device_model?: string;
  is_china_rom?: boolean;
  fcm_token?: string;
}

export interface StoredDevice extends DeviceRegistration {
  last_seen_at: number;
}

export interface QueuedSyncItem {
  payload: SyncPayload;
  received_at: number;
  expires_at: number;
  acked_by: string[];
}

export interface AckRequest {
  device_id: string;
  sync_ids: string[];
}

export interface Env {
  SYNC_ROOM: DurableObjectNamespace;
  FCM_PROJECT_ID?: string;
  FCM_CLIENT_EMAIL?: string;
  FCM_PRIVATE_KEY?: string;
  FCM_ENDPOINT_OVERRIDE?: string;
  FCM_OAUTH_ENDPOINT_OVERRIDE?: string;
  QUEUE_TTL_MS?: string;
}
