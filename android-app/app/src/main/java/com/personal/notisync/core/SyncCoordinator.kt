package com.personal.notisync.core

import com.personal.notisync.crypto.AesCipher
import com.personal.notisync.data.DedupEntryEntity
import com.personal.notisync.data.OutboxEntity
import com.personal.notisync.data.PrefsManager
import com.personal.notisync.data.SyncDao
import com.personal.notisync.data.SyncLogEntity
import com.personal.notisync.model.DeviceRegistrationRequest
import com.personal.notisync.model.SyncPayload
import com.personal.notisync.network.SyncApiClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

sealed class OutboundOutcome {
    data class Sent(val payload: SyncPayload) : OutboundOutcome()
    data class QueuedOffline(val payload: SyncPayload, val reason: String) : OutboundOutcome()
    data class DedupSkipped(val reason: String) : OutboundOutcome()
    data class Skipped(val reason: String) : OutboundOutcome()
}

sealed class InboundOutcome {
    data class Displayed(
        val notificationId: Int,
        val title: String,
        val body: String,
        val latencyMs: Long,
    ) : InboundOutcome()

    data object IgnoredSelf : InboundOutcome()
    data object NotPaired : InboundOutcome()
    data object DuplicateSyncId : InboundOutcome()
    data object DuplicateContent : InboundOutcome()
    data class DecryptionFailed(val error: String) : InboundOutcome()
}

class SyncCoordinator(
    private val prefs: PrefsManager,
    private val dao: SyncDao,
    private val apiClient: SyncApiClient,
    private val displayer: SyncedNotificationDisplayer,
    private val ownPackageName: String = "com.personal.notisync",
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val dedupMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun registerSelfWithServer(): Result<Unit> {
        if (!prefs.isPaired()) {
            return Result.failure(IllegalStateException("Thiết bị chưa ghép đôi"))
        }
        val authToken = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        val req = DeviceRegistrationRequest(
            deviceId = prefs.deviceId,
            deviceName = prefs.deviceName,
            deviceModel = android.os.Build.MODEL ?: "Android",
            isChinaRom = prefs.isChinaRomMode,
            fcmToken = prefs.fcmToken.takeIf { it.isNotBlank() },
        )
        return apiClient.registerDevice(prefs.serverUrl, prefs.roomId, authToken, req)
    }

    suspend fun unregisterSelfFromServer(): Result<Unit> {
        if (!prefs.isPaired()) {
            return Result.success(Unit)
        }
        val authToken = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        return apiClient.unregisterDevice(
            serverUrl = prefs.serverUrl,
            roomId = prefs.roomId,
            authToken = authToken,
            deviceId = prefs.deviceId,
        )
    }

    suspend fun onLocalNotificationCaptured(
        candidate: NotificationCandidate,
        bypassFilter: Boolean = false,
    ): OutboundOutcome {
        if (bypassFilter) {
            if (candidate.packageName == ownPackageName) {
                return OutboundOutcome.Skipped("self_package")
            }
            if (candidate.isSyncedExtra) {
                return OutboundOutcome.Skipped("synced_extra")
            }
            if (candidate.title.isBlank() && candidate.body.isBlank()) {
                return OutboundOutcome.Skipped("empty")
            }
        } else {
            val decision = NotificationFilter.shouldForward(
                candidate = candidate,
                ownPackageName = ownPackageName,
                filterMode = prefs.filterMode,
                selectedPackages = prefs.selectedPackages,
            )
            if (decision is FilterDecision.Skip) {
                return OutboundOutcome.Skipped(decision.reason)
            }
        }
        if (!prefs.syncEnabled) {
            return OutboundOutcome.Skipped("sync_disabled")
        }
        if (!prefs.isPaired()) {
            return OutboundOutcome.Skipped("not_paired")
        }

        val now = clockMs()
        val cHash = AesCipher.contentHash(candidate.packageName, candidate.title, candidate.body)

        val syncId = dedupMutex.withLock {
            dao.deleteExpiredDedup(now - DEDUP_WINDOW_MS)

            val recentRemote = dao.findRecentDedupByHashAndOrigin(
                contentHash = cHash,
                origin = ORIGIN_REMOTE,
                sinceTs = now - DEDUP_WINDOW_MS,
            ).firstOrNull()

            if (recentRemote != null) {
                // Reverse Dedup + Anti-Loop: peer already sent this exact notification to us.
                if (prefs.autoDismissOnNative && recentRemote.postedNotificationId != null) {
                    displayer.cancelNotification(recentRemote.postedNotificationId)
                    dao.clearPostedNotificationId(recentRemote.syncId)
                }
                dao.insertLog(
                    SyncLogEntity(
                        syncId = recentRemote.syncId,
                        direction = DIR_OUTBOUND,
                        status = STATUS_DEDUP_SKIPPED,
                        viaChannel = CHANNEL_LOCAL,
                        peerDeviceName = prefs.deviceName,
                        packageName = candidate.packageName,
                        appName = candidate.appName,
                        title = candidate.title,
                        body = candidate.body,
                        timestamp = now,
                    ),
                )
                dao.trimLogsKeepingLatest(MAX_LOG_ENTRIES)
                return OutboundOutcome.DedupSkipped("reverse_dedup_native_arrived")
            }

            val recentLocal = dao.findRecentDedupByHashAndOrigin(
                contentHash = cHash,
                origin = ORIGIN_LOCAL,
                sinceTs = now - LOCAL_DEBOUNCE_WINDOW_MS,
            ).firstOrNull()
            if (recentLocal != null) {
                return OutboundOutcome.DedupSkipped("local_duplicate_debounce")
            }

            val computedSyncId = AesCipher.computeSyncId(
                sourceDeviceId = prefs.deviceId,
                contentHash = cHash,
                timestampMs = candidate.timestamp,
            )
            dao.insertDedup(
                DedupEntryEntity(
                    syncId = computedSyncId,
                    contentHash = cHash,
                    origin = ORIGIN_LOCAL,
                    postedNotificationId = null,
                    timestamp = now,
                ),
            )
            computedSyncId
        }

        val payload = SyncPayload(
            syncId = syncId,
            sourceDeviceId = prefs.deviceId,
            sourceDeviceName = prefs.deviceName,
            packageName = candidate.packageName,
            appName = candidate.appName,
            titleEncrypted = AesCipher.encrypt(candidate.title, prefs.aesKeyBase64),
            bodyEncrypted = AesCipher.encrypt(candidate.body, prefs.aesKeyBase64),
            timestamp = candidate.timestamp,
        )

        // Persist to Outbox BEFORE network I/O so offline/airplane mode never loses notifications
        dao.insertOutbox(
            OutboxEntity(
                syncId = syncId,
                payloadJson = json.encodeToString(payload),
                createdAt = now,
                retryCount = 0,
            ),
        )

        val authToken = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        val sendResult = apiClient.postSync(prefs.serverUrl, prefs.roomId, authToken, payload)
        return if (sendResult.isSuccess) {
            dao.deleteOutboxBySyncId(syncId)
            dao.insertLog(
                SyncLogEntity(
                    syncId = syncId,
                    direction = DIR_OUTBOUND,
                    status = STATUS_SENT,
                    viaChannel = CHANNEL_LOCAL,
                    peerDeviceName = prefs.deviceName,
                    packageName = candidate.packageName,
                    appName = candidate.appName,
                    title = candidate.title,
                    body = candidate.body,
                    timestamp = now,
                ),
            )
            dao.trimLogsKeepingLatest(MAX_LOG_ENTRIES)
            OutboundOutcome.Sent(payload)
        } else {
            val errMsg = sendResult.exceptionOrNull()?.message ?: "network_error"
            dao.incrementOutboxRetry(syncId)
            dao.insertLog(
                SyncLogEntity(
                    syncId = syncId,
                    direction = DIR_OUTBOUND,
                    status = STATUS_QUEUED_OFFLINE,
                    viaChannel = CHANNEL_LOCAL,
                    peerDeviceName = prefs.deviceName,
                    packageName = candidate.packageName,
                    appName = candidate.appName,
                    title = candidate.title,
                    body = candidate.body,
                    timestamp = now,
                ),
            )
            dao.trimLogsKeepingLatest(MAX_LOG_ENTRIES)
            OutboundOutcome.QueuedOffline(payload, errMsg)
        }
    }

    suspend fun onRemotePayloadReceived(
        payload: SyncPayload,
        channel: String,
    ): InboundOutcome {
        if (payload.sourceDeviceId == prefs.deviceId) {
            return InboundOutcome.IgnoredSelf
        }
        if (!prefs.isPaired()) {
            return InboundOutcome.NotPaired
        }

        val decryptedTitle = runCatching {
            AesCipher.decrypt(payload.titleEncrypted, prefs.aesKeyBase64)
        }.getOrElse { err ->
            logDecryptionError(payload, channel)
            return InboundOutcome.DecryptionFailed(err.message ?: "title_decrypt_error")
        }

        val decryptedBody = runCatching {
            AesCipher.decrypt(payload.bodyEncrypted, prefs.aesKeyBase64)
        }.getOrElse { err ->
            logDecryptionError(payload, channel)
            return InboundOutcome.DecryptionFailed(err.message ?: "body_decrypt_error")
        }

        val now = clockMs()
        val cHash = AesCipher.contentHash(payload.packageName, decryptedTitle, decryptedBody)

        val outcome = dedupMutex.withLock {
            dao.deleteExpiredDedup(now - DEDUP_WINDOW_MS)

            val existingById = dao.findDedupBySyncId(payload.syncId)
            if (existingById != null) {
                return@withLock InboundOutcome.DuplicateSyncId
            }

            val existingByHash = dao.findRecentDedupByContentHash(cHash, now - DEDUP_WINDOW_MS)
            if (existingByHash != null) {
                dao.insertDedup(
                    DedupEntryEntity(
                        syncId = payload.syncId,
                        contentHash = cHash,
                        origin = ORIGIN_REMOTE,
                        postedNotificationId = null,
                        timestamp = now,
                    ),
                )
                dao.insertLog(
                    SyncLogEntity(
                        syncId = payload.syncId,
                        direction = DIR_INBOUND,
                        status = STATUS_DEDUP_SKIPPED,
                        viaChannel = channel,
                        peerDeviceName = payload.sourceDeviceName.ifBlank { payload.sourceDeviceId },
                        packageName = payload.packageName,
                        appName = payload.appName,
                        title = decryptedTitle,
                        body = decryptedBody,
                        timestamp = now,
                    ),
                )
                dao.trimLogsKeepingLatest(MAX_LOG_ENTRIES)
                return@withLock InboundOutcome.DuplicateContent
            }

            val notifId = displayer.showSyncedNotification(
                syncId = payload.syncId,
                peerDeviceName = payload.sourceDeviceName,
                appName = payload.appName,
                title = decryptedTitle,
                body = decryptedBody,
                wakeScreen = prefs.wakeScreenOnReceive,
            )

            dao.insertDedup(
                DedupEntryEntity(
                    syncId = payload.syncId,
                    contentHash = cHash,
                    origin = ORIGIN_REMOTE,
                    postedNotificationId = notifId,
                    timestamp = now,
                ),
            )
            val latencyMs = (now - payload.timestamp).coerceAtLeast(0L)
            InboundOutcome.Displayed(notifId, decryptedTitle, decryptedBody, latencyMs)
        }

        if (outcome is InboundOutcome.Displayed) {
            prefs.lastReceivedTimestamp = payload.timestamp
            dao.insertLog(
                SyncLogEntity(
                    syncId = payload.syncId,
                    direction = DIR_INBOUND,
                    status = STATUS_DELIVERED,
                    viaChannel = channel,
                    peerDeviceName = payload.sourceDeviceName.ifBlank { payload.sourceDeviceId },
                    packageName = payload.packageName,
                    appName = payload.appName,
                    title = decryptedTitle,
                    body = decryptedBody,
                    timestamp = now,
                    latencyMs = outcome.latencyMs,
                ),
            )
            dao.trimLogsKeepingLatest(MAX_LOG_ENTRIES)
            bestEffortAck(listOf(payload.syncId))
        } else if (outcome is InboundOutcome.DuplicateContent) {
            bestEffortAck(listOf(payload.syncId))
        }

        return outcome
    }

    suspend fun flushOutbox(): Int {
        if (!prefs.isPaired()) return 0
        val pending = dao.getAllOutbox()
        if (pending.isEmpty()) return 0

        val authToken = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        val now = clockMs()
        var flushed = 0
        for (item in pending) {
            if (now - item.createdAt > OUTBOX_TTL_MS) {
                dao.deleteOutboxBySyncId(item.syncId)
                continue
            }
            val payload = runCatching {
                json.decodeFromString<SyncPayload>(item.payloadJson)
            }.getOrNull()
            if (payload == null) {
                dao.deleteOutboxBySyncId(item.syncId)
                continue
            }
            val res = apiClient.postSync(prefs.serverUrl, prefs.roomId, authToken, payload)
            if (res.isSuccess) {
                dao.deleteOutboxBySyncId(item.syncId)
                dao.insertLog(
                    SyncLogEntity(
                        syncId = payload.syncId,
                        direction = DIR_OUTBOUND,
                        status = STATUS_SENT,
                        viaChannel = "OUTBOX_FLUSH",
                        peerDeviceName = prefs.deviceName,
                        packageName = payload.packageName,
                        appName = payload.appName,
                        title = runCatching {
                            AesCipher.decrypt(payload.titleEncrypted, prefs.aesKeyBase64)
                        }.getOrDefault(""),
                        body = runCatching {
                            AesCipher.decrypt(payload.bodyEncrypted, prefs.aesKeyBase64)
                        }.getOrDefault(""),
                        timestamp = clockMs(),
                    ),
                )
                dao.trimLogsKeepingLatest(MAX_LOG_ENTRIES)
                flushed++
            } else {
                dao.incrementOutboxRetry(item.syncId)
                break
            }
        }
        return flushed
    }

    suspend fun pullPendingAndAck(since: Long = 0L): Int {
        if (!prefs.isPaired()) return 0
        val authToken = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        val items = apiClient.getPending(
            serverUrl = prefs.serverUrl,
            roomId = prefs.roomId,
            authToken = authToken,
            deviceId = prefs.deviceId,
            since = since,
        ).getOrElse { return 0 }

        var processed = 0
        val ackIds = mutableListOf<String>()
        for (payload in items) {
            val res = onRemotePayloadReceived(payload, CHANNEL_POLL)
            if (res is InboundOutcome.Displayed ||
                res is InboundOutcome.DuplicateSyncId ||
                res is InboundOutcome.DuplicateContent
            ) {
                ackIds.add(payload.syncId)
                if (res is InboundOutcome.Displayed) {
                    processed++
                }
            }
        }
        if (ackIds.isNotEmpty()) {
            bestEffortAck(ackIds)
        }
        return processed
    }

    suspend fun sendTestNotification(): OutboundOutcome {
        val now = clockMs()
        val candidate = NotificationCandidate(
            packageName = "com.zing.zalo",
            appName = "Zalo (Test)",
            title = "Kiểm tra đồng bộ từ ${prefs.deviceName}",
            body = "Kết nối E2EE hoạt động tốt lúc ${now % 100000}",
            flags = 0,
            isOngoing = false,
            isSyncedExtra = false,
            timestamp = now,
        )
        return onLocalNotificationCaptured(candidate, bypassFilter = true)
    }

    private suspend fun bestEffortAck(syncIds: List<String>) {
        if (!prefs.isPaired() || syncIds.isEmpty()) return
        val authToken = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        apiClient.ackSyncIds(
            serverUrl = prefs.serverUrl,
            roomId = prefs.roomId,
            authToken = authToken,
            deviceId = prefs.deviceId,
            syncIds = syncIds,
        )
    }

    private suspend fun logDecryptionError(payload: SyncPayload, channel: String) {
        dao.insertLog(
            SyncLogEntity(
                syncId = payload.syncId,
                direction = DIR_INBOUND,
                status = STATUS_FAILED,
                viaChannel = channel,
                peerDeviceName = payload.sourceDeviceName.ifBlank { payload.sourceDeviceId },
                packageName = payload.packageName,
                appName = payload.appName,
                title = "Lỗi giải mã AES-256",
                body = "Khóa AES không khớp hoặc dữ liệu bị lỗi",
                timestamp = clockMs(),
            ),
        )
        dao.trimLogsKeepingLatest(MAX_LOG_ENTRIES)
    }

    companion object {
        const val DEDUP_WINDOW_MS = 3 * 60 * 1000L
        const val OUTBOX_TTL_MS = 24 * 60 * 60 * 1000L
        const val LOCAL_DEBOUNCE_WINDOW_MS = 1500L
        const val MAX_LOG_ENTRIES = 50

        const val ORIGIN_LOCAL = "LOCAL"
        const val ORIGIN_REMOTE = "REMOTE"

        const val DIR_OUTBOUND = "OUTBOUND"
        const val DIR_INBOUND = "INBOUND"

        const val STATUS_SENT = "SENT"
        const val STATUS_DELIVERED = "DELIVERED"
        const val STATUS_QUEUED_OFFLINE = "QUEUED_OFFLINE"
        const val STATUS_DEDUP_SKIPPED = "DEDUP_SKIPPED"
        const val STATUS_FAILED = "FAILED"

        const val CHANNEL_WS = "WS"
        const val CHANNEL_FCM = "FCM"
        const val CHANNEL_POLL = "POLL"
        const val CHANNEL_LOCAL = "LOCAL"
    }
}
