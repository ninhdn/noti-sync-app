package com.personal.notisync.network

import com.personal.notisync.model.AckRequest
import com.personal.notisync.model.AckResponse
import com.personal.notisync.model.DeviceRegistrationRequest
import com.personal.notisync.model.DeviceUnregisterRequest
import com.personal.notisync.model.PendingResponse
import com.personal.notisync.model.RoomStatusResponse
import com.personal.notisync.model.SyncPayload
import com.personal.notisync.model.SyncResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

class SyncApiClient(
    val okHttpClient: OkHttpClient = defaultClient(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun checkHealth(serverUrl: String): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val base = serverUrl.trim().trimEnd('/')
            val req = Request.Builder().url("$base/health").get().build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}")
                }
                true
            }
        }
    }

    suspend fun registerDevice(
        serverUrl: String,
        roomId: String,
        authToken: String,
        body: DeviceRegistrationRequest,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = roomUrl(serverUrl, roomId, "register")
            val payloadStr = json.encodeToString(body)
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", authToken)
                .post(payloadStr.toRequestBody(jsonMediaType))
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("register HTTP ${resp.code}: ${resp.body?.string().orEmpty()}")
                }
            }
        }
    }

    suspend fun unregisterDevice(
        serverUrl: String,
        roomId: String,
        authToken: String,
        deviceId: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = roomUrl(serverUrl, roomId, "unregister")
            val payloadStr = json.encodeToString(DeviceUnregisterRequest(deviceId = deviceId))
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", authToken)
                .post(payloadStr.toRequestBody(jsonMediaType))
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("unregister HTTP ${resp.code}: ${resp.body?.string().orEmpty()}")
                }
            }
        }
    }

    suspend fun getStatus(
        serverUrl: String,
        roomId: String,
        authToken: String,
    ): Result<RoomStatusResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val url = roomUrl(serverUrl, roomId, "status")
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", authToken)
                .get()
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("status HTTP ${resp.code}: $raw")
                }
                json.decodeFromString<RoomStatusResponse>(raw)
            }
        }
    }

    suspend fun postSync(
        serverUrl: String,
        roomId: String,
        authToken: String,
        payload: SyncPayload,
    ): Result<SyncResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val url = roomUrl(serverUrl, roomId, "sync")
            val bodyStr = json.encodeToString(payload)
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", authToken)
                .post(bodyStr.toRequestBody(jsonMediaType))
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("sync HTTP ${resp.code}: $raw")
                }
                json.decodeFromString<SyncResponse>(raw)
            }
        }
    }

    suspend fun getPending(
        serverUrl: String,
        roomId: String,
        authToken: String,
        deviceId: String,
        since: Long = 0L,
    ): Result<List<SyncPayload>> = withContext(Dispatchers.IO) {
        runCatching {
            val encodedId = URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name())
            val url = "${roomUrl(serverUrl, roomId, "pending")}?deviceId=$encodedId&since=$since"
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", authToken)
                .get()
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("pending HTTP ${resp.code}: $raw")
                }
                json.decodeFromString<PendingResponse>(raw).items
            }
        }
    }

    suspend fun ackSyncIds(
        serverUrl: String,
        roomId: String,
        authToken: String,
        deviceId: String,
        syncIds: List<String>,
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (syncIds.isEmpty()) return@withContext Result.success(0)
        runCatching {
            val url = roomUrl(serverUrl, roomId, "ack")
            val bodyStr = json.encodeToString(AckRequest(deviceId = deviceId, syncIds = syncIds))
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", authToken)
                .post(bodyStr.toRequestBody(jsonMediaType))
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("ack HTTP ${resp.code}: $raw")
                }
                json.decodeFromString<AckResponse>(raw).acked
            }
        }
    }

    private fun roomUrl(serverUrl: String, roomId: String, action: String): String {
        val base = serverUrl.trim().trimEnd('/')
        return "$base/api/rooms/$roomId/$action"
    }

    companion object {
        fun defaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
