package com.personal.notisync.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64

@Serializable
data class SyncPayload(
    @SerialName("sync_id") val syncId: String,
    @SerialName("source_device_id") val sourceDeviceId: String,
    @SerialName("source_device_name") val sourceDeviceName: String = "",
    @SerialName("package_name") val packageName: String,
    @SerialName("app_name") val appName: String,
    @SerialName("title_encrypted") val titleEncrypted: String,
    @SerialName("body_encrypted") val bodyEncrypted: String,
    @SerialName("timestamp") val timestamp: Long,
)

@Serializable
data class PairingPayload(
    @SerialName("v") val version: Int = 1,
    @SerialName("room_id") val roomId: String,
    @SerialName("aes_key") val aesKeyBase64: String,
    @SerialName("server_url") val serverUrl: String,
    @SerialName("creator_name") val creatorName: String = "",
) {
    fun toPairingUri(): String {
        val raw = Json.encodeToString(this)
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(raw.toByteArray(StandardCharsets.UTF_8))
        return "notisync://pair?d=$encoded"
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromPairingUri(rawInput: String): PairingPayload {
            val trimmed = rawInput.trim()
            val encodedData = when {
                trimmed.startsWith("notisync://", ignoreCase = true) -> {
                    val uri = URI(trimmed)
                    val query = uri.rawQuery ?: ""
                    query.split("&")
                        .mapNotNull { part ->
                            val idx = part.indexOf('=')
                            if (idx <= 0) null
                            else part.substring(0, idx) to part.substring(idx + 1)
                        }
                        .firstOrNull { it.first == "d" }
                        ?.second
                        ?: throw IllegalArgumentException("QR URI thiếu tham số d=")
                }
                trimmed.startsWith("{") -> {
                    return json.decodeFromString(trimmed)
                }
                else -> trimmed
            }
            val decodedBytes = Base64.getUrlDecoder().decode(encodedData)
            val decodedJson = String(decodedBytes, StandardCharsets.UTF_8)
            return json.decodeFromString(decodedJson)
        }
    }
}

@Serializable
data class DeviceRegistrationRequest(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_model") val deviceModel: String = "",
    @SerialName("is_china_rom") val isChinaRom: Boolean = false,
    @SerialName("fcm_token") val fcmToken: String? = null,
)

@Serializable
data class DeviceUnregisterRequest(
    @SerialName("device_id") val deviceId: String,
)

@Serializable
data class SyncResponse(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("sync_id") val syncId: String = "",
    @SerialName("duplicate") val duplicate: Boolean = false,
    @SerialName("delivered_ws") val deliveredWs: Int = 0,
    @SerialName("delivered_fcm") val deliveredFcm: Int = 0,
    @SerialName("queued_for") val queuedFor: List<String> = emptyList(),
)

@Serializable
data class PendingResponse(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("items") val items: List<SyncPayload> = emptyList(),
)

@Serializable
data class AckRequest(
    @SerialName("device_id") val deviceId: String,
    @SerialName("sync_ids") val syncIds: List<String>,
)

@Serializable
data class AckResponse(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("acked") val acked: Int = 0,
)

@Serializable
data class DeviceStatusDto(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_model") val deviceModel: String? = null,
    @SerialName("is_china_rom") val isChinaRom: Boolean = false,
    @SerialName("ws_online") val wsOnline: Boolean = false,
    @SerialName("last_seen_at") val lastSeenAt: Long = 0L,
)

@Serializable
data class RoomStatusResponse(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("devices") val devices: List<DeviceStatusDto> = emptyList(),
    @SerialName("queued_count") val queuedCount: Int = 0,
)

enum class DevicePreset(
    val displayName: String,
    val modelHint: String,
    val isChinaRom: Boolean,
) {
    POCO_X4_GT("POCO X4 GT (Global)", "22041216G / xaga", false),
    XIAOMI_15_PRO_CN("Xiaomi 15 Pro (Nội địa CN)", "24101PNB7C / haotian", true),
    CUSTOM("Thiết bị Android khác", "Android", false),
}
