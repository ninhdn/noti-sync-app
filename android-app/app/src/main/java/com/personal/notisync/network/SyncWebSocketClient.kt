package com.personal.notisync.network

import com.personal.notisync.model.SyncPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class WsConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}

@Serializable
private data class WsSyncEnvelope(
    val type: String = "",
    val payload: SyncPayload? = null,
)

@Serializable
private data class WsAckFrame(
    val type: String = "ack",
    @SerialName("sync_ids") val syncIds: List<String>,
)

class SyncWebSocketClient(
    private val pingIntervalSeconds: Long = 20L,
    private val onPayloadReceived: suspend (SyncPayload) -> Unit,
    private val onConnected: suspend () -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val inboundChannel = Channel<String>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (frame in inboundChannel) {
                runCatching { handleTextFrame(frame) }
            }
        }
    }

    @Volatile
    private var currentPingIntervalSeconds: Long = pingIntervalSeconds

    @Volatile
    private var okHttpClient: OkHttpClient = buildClient(pingIntervalSeconds)

    private fun buildClient(intervalSeconds: Long): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(intervalSeconds, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val _state = MutableStateFlow(WsConnectionState.DISCONNECTED)
    val state: StateFlow<WsConnectionState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private val reconnectAttempt = AtomicInteger(0)

    @Volatile
    private var activeSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    @Volatile
    private var currentConfig: ConnectionConfig? = null

    data class ConnectionConfig(
        val serverUrl: String,
        val roomId: String,
        val authToken: String,
        val deviceId: String,
        val pingIntervalSeconds: Long,
        val sinceProvider: () -> Long,
    ) {
        fun sameEndpoint(other: ConnectionConfig?): Boolean {
            if (other == null) return false
            return serverUrl == other.serverUrl &&
                roomId == other.roomId &&
                authToken == other.authToken &&
                deviceId == other.deviceId &&
                pingIntervalSeconds == other.pingIntervalSeconds
        }
    }

    fun start(
        serverUrl: String,
        roomId: String,
        authToken: String,
        deviceId: String,
        sinceProvider: () -> Long = { 0L },
        pingIntervalSeconds: Long = currentPingIntervalSeconds,
    ) {
        val newConfig = ConnectionConfig(
            serverUrl = serverUrl,
            roomId = roomId,
            authToken = authToken,
            deviceId = deviceId,
            pingIntervalSeconds = pingIntervalSeconds,
            sinceProvider = sinceProvider,
        )
        if (running.get() &&
            (_state.value == WsConnectionState.CONNECTED || _state.value == WsConnectionState.CONNECTING) &&
            newConfig.sameEndpoint(currentConfig)
        ) {
            currentConfig = newConfig
            return
        }
        if (pingIntervalSeconds != currentPingIntervalSeconds) {
            currentPingIntervalSeconds = pingIntervalSeconds
            okHttpClient = buildClient(pingIntervalSeconds)
        }
        currentConfig = newConfig
        running.set(true)
        reconnectAttempt.set(0)
        connectInternal()
    }

    fun reconnectNow() {
        if (!running.get() || currentConfig == null) return
        reconnectJob?.cancel()
        reconnectAttempt.set(0)
        closeActiveSocketOnly()
        connectInternal()
    }

    fun stop() {
        running.set(false)
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        closeActiveSocketOnly()
        _state.value = WsConnectionState.DISCONNECTED
    }

    fun sendAck(syncIds: List<String>) {
        if (syncIds.isEmpty()) return
        val frame = json.encodeToString(WsAckFrame(syncIds = syncIds))
        activeSocket?.send(frame)
    }

    private fun closeActiveSocketOnly() {
        heartbeatJob?.cancel()
        val ws = activeSocket
        activeSocket = null
        runCatching { ws?.close(1000, "client reset") }
    }

    private fun connectInternal() {
        val cfg = currentConfig ?: return
        if (!running.get()) return

        closeActiveSocketOnly()
        _state.value = WsConnectionState.CONNECTING

        val wsBase = toWsBaseUrl(cfg.serverUrl)
        val encDevice = URLEncoder.encode(cfg.deviceId, StandardCharsets.UTF_8.name())
        val encAuth = URLEncoder.encode(cfg.authToken, StandardCharsets.UTF_8.name())
        val since = cfg.sinceProvider()
        val url = "$wsBase/api/rooms/${cfg.roomId}/ws?deviceId=$encDevice&auth=$encAuth&since=$since"

        val request = Request.Builder()
            .url(url)
            .header("X-Room-Auth", cfg.authToken)
            .build()

        activeSocket = okHttpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (webSocket !== activeSocket) return
                    reconnectAttempt.set(0)
                    _state.value = WsConnectionState.CONNECTED
                    startHeartbeatLoop(webSocket)
                    scope.launch {
                        runCatching { onConnected() }
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    inboundChannel.trySend(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (webSocket !== activeSocket) return
                    _state.value = WsConnectionState.DISCONNECTED
                    heartbeatJob?.cancel()
                    scheduleReconnect()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== activeSocket) return
                    _state.value = WsConnectionState.DISCONNECTED
                    heartbeatJob?.cancel()
                    scheduleReconnect()
                }
            },
        )
    }

    private fun startHeartbeatLoop(ws: WebSocket) {
        val intervalMs = currentPingIntervalSeconds * 1000L
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && running.get() && activeSocket === ws) {
                delay(intervalMs)
                if (activeSocket === ws) {
                    val ok = runCatching { ws.send("{\"type\":\"ping\"}") }.getOrDefault(false)
                    if (!ok) {
                        scheduleReconnect()
                        break
                    }
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (!running.get()) return
        if (reconnectJob?.isActive == true) return
        val attempt = reconnectAttempt.getAndIncrement()
        val backoffMs = (1000L shl attempt.coerceAtMost(5)).coerceAtMost(30_000L)
        reconnectJob = scope.launch {
            delay(backoffMs)
            if (running.get() && _state.value == WsConnectionState.DISCONNECTED) {
                connectInternal()
            }
        }
    }

    private suspend fun handleTextFrame(text: String) {
        val obj = runCatching { json.decodeFromString<JsonObject>(text) }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.content ?: return
        if (type == "sync") {
            val env = runCatching { json.decodeFromString<WsSyncEnvelope>(text) }.getOrNull()
            val payload = env?.payload ?: return
            onPayloadReceived(payload)
        }
    }

    companion object {
        fun toWsBaseUrl(serverUrl: String): String {
            val trimmed = serverUrl.trim().trimEnd('/')
            return when {
                trimmed.startsWith("https://", ignoreCase = true) ->
                    "wss://" + trimmed.removePrefix("https://")
                trimmed.startsWith("http://", ignoreCase = true) ->
                    "ws://" + trimmed.removePrefix("http://")
                else -> "wss://$trimmed"
            }
        }
    }
}
