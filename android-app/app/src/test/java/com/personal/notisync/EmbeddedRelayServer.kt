package com.personal.notisync

import com.personal.notisync.model.AckRequest
import com.personal.notisync.model.AckResponse
import com.personal.notisync.model.DeviceRegistrationRequest
import com.personal.notisync.model.DeviceUnregisterRequest
import com.personal.notisync.model.DeviceStatusDto
import com.personal.notisync.model.PendingResponse
import com.personal.notisync.model.RoomStatusResponse
import com.personal.notisync.model.SyncPayload
import com.personal.notisync.model.SyncResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-process Ktor CIO HTTP + WebSocket relay server mirroring SyncRoomDO behavior
 * for standalone Robolectric dual-phone simulation tests.
 */
class EmbeddedRelayServer(
    private val onFcmDispatch: (targetToken: String, payload: SyncPayload) -> Boolean = { _, _ -> false },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private data class RoomState(
        var authHash: String? = null,
        val devices: MutableMap<String, DeviceRegistrationRequest> = ConcurrentHashMap(),
        val sockets: MutableMap<String, CopyOnWriteArrayList<DefaultWebSocketServerSession>> = ConcurrentHashMap(),
        val queue: MutableList<QueuedItem> = mutableListOf(),
    )

    private data class QueuedItem(
        val payload: SyncPayload,
        val ackedBy: MutableSet<String> = mutableSetOf(),
    )

    private val rooms = ConcurrentHashMap<String, RoomState>()
    private var server: ApplicationEngine? = null
    var port: Int = 0
        private set

    val baseUrl: String
        get() = "http://127.0.0.1:$port"

    val storedCipherPayloads: List<SyncPayload>
        get() = rooms.values.flatMap { r -> synchronized(r.queue) { r.queue.map { it.payload } } }

    fun start() {
        val engine = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                get("/health") {
                    call.respondText(
                        """{"status":"ok","service":"embedded-relay"}""",
                        ContentType.Application.Json,
                    )
                }

                post("/api/rooms/{roomId}/register") {
                    val roomId = call.parameters["roomId"] ?: return@post call.respondText(
                        "missing roomId", status = HttpStatusCode.BadRequest,
                    )
                    val room = rooms.computeIfAbsent(roomId) { RoomState() }
                    val auth = call.request.header("X-Room-Auth") ?: ""
                    if (!verifyAuth(room, auth, allowInit = true)) {
                        return@post call.respondText(
                            """{"error":"unauthorized"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.Unauthorized,
                        )
                    }
                    val req = json.decodeFromString<DeviceRegistrationRequest>(call.receiveText())
                    room.devices[req.deviceId] = req
                    call.respondText("""{"ok":true}""", ContentType.Application.Json)
                }

                post("/api/rooms/{roomId}/unregister") {
                    val roomId = call.parameters["roomId"] ?: ""
                    val room = rooms[roomId]
                    val auth = call.request.header("X-Room-Auth") ?: ""
                    if (room == null || !verifyAuth(room, auth, allowInit = false)) {
                        return@post call.respondText(
                            """{"error":"unauthorized"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.Unauthorized,
                        )
                    }
                    val req = json.decodeFromString<DeviceUnregisterRequest>(call.receiveText())
                    val removed = room.devices.remove(req.deviceId) != null
                    call.respondText("""{"ok":true,"removed":$removed}""", ContentType.Application.Json)
                }

                get("/api/rooms/{roomId}/status") {
                    val roomId = call.parameters["roomId"] ?: ""
                    val room = rooms[roomId]
                    val auth = call.request.header("X-Room-Auth") ?: ""
                    if (room == null || !verifyAuth(room, auth, allowInit = false)) {
                        return@get call.respondText(
                            """{"error":"unauthorized"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.Unauthorized,
                        )
                    }
                    val statuses = room.devices.values.map { d ->
                        DeviceStatusDto(
                            deviceId = d.deviceId,
                            deviceName = d.deviceName,
                            deviceModel = d.deviceModel,
                            isChinaRom = d.isChinaRom,
                            wsOnline = room.sockets[d.deviceId]?.isNotEmpty() == true,
                        )
                    }
                    val queuedCount = synchronized(room.queue) { room.queue.size }
                    call.respondText(
                        json.encodeToString(RoomStatusResponse(true, statuses, queuedCount)),
                        ContentType.Application.Json,
                    )
                }

                post("/api/rooms/{roomId}/sync") {
                    val roomId = call.parameters["roomId"] ?: ""
                    val room = rooms[roomId]
                    val auth = call.request.header("X-Room-Auth") ?: ""
                    if (room == null || !verifyAuth(room, auth, allowInit = false)) {
                        return@post call.respondText(
                            """{"error":"unauthorized"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.Unauthorized,
                        )
                    }
                    val payload = json.decodeFromString<SyncPayload>(call.receiveText())
                    synchronized(room.queue) {
                        if (room.queue.none { it.payload.syncId == payload.syncId }) {
                            room.queue.add(QueuedItem(payload, mutableSetOf(payload.sourceDeviceId)))
                        }
                    }

                    val frameText = """{"type":"sync","payload":${json.encodeToString(payload)}}"""
                    var wsDelivered = 0
                    for ((devId, list) in room.sockets.entries) {
                        if (devId == payload.sourceDeviceId) continue
                        var sentToDev = false
                        for (session in list) {
                            runCatching {
                                session.send(Frame.Text(frameText))
                                sentToDev = true
                            }
                        }
                        if (sentToDev) wsDelivered++
                    }

                    var fcmDelivered = 0
                    for (dev in room.devices.values) {
                        if (dev.deviceId != payload.sourceDeviceId && !dev.fcmToken.isNullOrBlank()) {
                            if (onFcmDispatch(dev.fcmToken!!, payload)) {
                                fcmDelivered++
                            }
                        }
                    }

                    call.respondText(
                        json.encodeToString(
                            SyncResponse(
                                ok = true,
                                syncId = payload.syncId,
                                deliveredWs = wsDelivered,
                                deliveredFcm = fcmDelivered,
                            ),
                        ),
                        ContentType.Application.Json,
                    )
                }

                get("/api/rooms/{roomId}/pending") {
                    val roomId = call.parameters["roomId"] ?: ""
                    val room = rooms[roomId]
                    val auth = call.request.header("X-Room-Auth") ?: ""
                    if (room == null || !verifyAuth(room, auth, allowInit = false)) {
                        return@get call.respondText(
                            """{"error":"unauthorized"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.Unauthorized,
                        )
                    }
                    val deviceId = call.request.queryParameters["deviceId"] ?: ""
                    val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
                    val items = synchronized(room.queue) {
                        room.queue
                            .filter {
                                it.payload.sourceDeviceId != deviceId &&
                                    deviceId !in it.ackedBy &&
                                    it.payload.timestamp > since
                            }
                            .sortedBy { it.payload.timestamp }
                            .map { it.payload }
                    }
                    call.respondText(
                        json.encodeToString(PendingResponse(true, items)),
                        ContentType.Application.Json,
                    )
                }

                post("/api/rooms/{roomId}/ack") {
                    val roomId = call.parameters["roomId"] ?: ""
                    val room = rooms[roomId]
                    val auth = call.request.header("X-Room-Auth") ?: ""
                    if (room == null || !verifyAuth(room, auth, allowInit = false)) {
                        return@post call.respondText(
                            """{"error":"unauthorized"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.Unauthorized,
                        )
                    }
                    val ack = json.decodeFromString<AckRequest>(call.receiveText())
                    var acked = 0
                    synchronized(room.queue) {
                        val iter = room.queue.iterator()
                        while (iter.hasNext()) {
                            val item = iter.next()
                            if (item.payload.syncId in ack.syncIds) {
                                item.ackedBy.add(ack.deviceId)
                                acked++
                                val peerCount = room.devices.keys.count { it != item.payload.sourceDeviceId }
                                val peerAcked = item.ackedBy.count { it != item.payload.sourceDeviceId }
                                if (peerCount > 0 && peerAcked >= peerCount) {
                                    iter.remove()
                                }
                            }
                        }
                    }
                    call.respondText(
                        json.encodeToString(AckResponse(true, acked)),
                        ContentType.Application.Json,
                    )
                }

                webSocket("/api/rooms/{roomId}/ws") {
                    val roomId = call.parameters["roomId"] ?: return@webSocket
                    val room = rooms[roomId] ?: return@webSocket
                    val auth = call.request.header("X-Room-Auth")
                        ?: call.request.queryParameters["auth"] ?: ""
                    if (!verifyAuth(room, auth, allowInit = false)) return@webSocket
                    val deviceId = call.request.queryParameters["deviceId"] ?: return@webSocket
                    val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L

                    val list = room.sockets.computeIfAbsent(deviceId) { CopyOnWriteArrayList() }
                    list.add(this)
                    try {
                        val pending = synchronized(room.queue) {
                            room.queue.filter {
                                it.payload.sourceDeviceId != deviceId &&
                                    deviceId !in it.ackedBy &&
                                    it.payload.timestamp > since
                            }.sortedBy { it.payload.timestamp }.map { it.payload }
                        }
                        for (item in pending) {
                            send(Frame.Text("""{"type":"sync","payload":${json.encodeToString(item)}}"""))
                        }

                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                val text = frame.readText()
                                if (text.contains("\"ping\"")) {
                                    send(Frame.Text("""{"type":"pong","ts":${System.currentTimeMillis()}}"""))
                                }
                            }
                        }
                    } finally {
                        list.remove(this)
                    }
                }
            }
        }
        engine.start(wait = false)
        server = engine
        port = runBlocking { engine.resolvedConnectors().first().port }
    }

    fun stop() {
        server?.stop(100, 300)
        server = null
    }

    private fun verifyAuth(room: RoomState, token: String, allowInit: Boolean): Boolean {
        if (token.length < 8) return false
        val hash = sha256(token)
        if (room.authHash == null) {
            if (!allowInit) return false
            room.authHash = hash
            return true
        }
        return room.authHash == hash
    }

    private fun sha256(input: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
