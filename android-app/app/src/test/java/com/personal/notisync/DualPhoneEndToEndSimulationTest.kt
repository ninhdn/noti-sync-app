package com.personal.notisync

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.personal.notisync.core.InboundOutcome
import com.personal.notisync.core.NotificationCandidate
import com.personal.notisync.core.OutboundOutcome
import com.personal.notisync.core.SyncCoordinator
import com.personal.notisync.core.SyncedNotificationDisplayer
import com.personal.notisync.crypto.AesCipher
import com.personal.notisync.data.AppDatabase
import com.personal.notisync.data.PrefsManager
import com.personal.notisync.model.DevicePreset
import com.personal.notisync.model.PairingPayload
import com.personal.notisync.model.SyncPayload
import com.personal.notisync.network.SyncApiClient
import com.personal.notisync.network.SyncWebSocketClient
import com.personal.notisync.network.WsConnectionState
import com.personal.notisync.service.FcmReceiverService
import io.ktor.http.ContentType
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

data class ShownNotificationRecord(
    val id: Int,
    val syncId: String,
    val peerDeviceName: String,
    val appName: String,
    val formattedTitle: String,
    val body: String,
    val wakeScreen: Boolean,
    val shownAtMs: Long,
)

class RecordingNotificationDisplayer : SyncedNotificationDisplayer {
    private val seq = AtomicInteger(5000)
    val shown = CopyOnWriteArrayList<ShownNotificationRecord>()
    val canceledIds = CopyOnWriteArrayList<Int>()

    override fun showSyncedNotification(
        syncId: String,
        peerDeviceName: String,
        appName: String,
        title: String,
        body: String,
        wakeScreen: Boolean,
    ): Int {
        val id = seq.incrementAndGet()
        val formattedTitle = if (title.isNotBlank()) {
            "[Từ $peerDeviceName - $appName] $title"
        } else {
            "[Từ $peerDeviceName - $appName]"
        }
        shown.add(
            ShownNotificationRecord(
                id = id,
                syncId = syncId,
                peerDeviceName = peerDeviceName,
                appName = appName,
                formattedTitle = formattedTitle,
                body = body,
                wakeScreen = wakeScreen,
                shownAtMs = System.currentTimeMillis(),
            ),
        )
        return id
    }

    override fun cancelNotification(notificationId: Int) {
        canceledIds.add(notificationId)
    }
}

class SimulatedPhone(
    context: Context,
    prefsName: String,
    deviceId: String,
    preset: DevicePreset,
    fcmToken: String,
) {
    val db: AppDatabase = AppDatabase.createInMemory(context)
    val dao = db.syncDao()
    val prefs = PrefsManager(context, prefsName).apply {
        this.deviceId = deviceId
        applyDevicePreset(preset)
        this.fcmToken = fcmToken
        this.syncEnabled = true
        this.wakeScreenOnReceive = true
        this.autoDismissOnNative = true
    }
    val apiClient = SyncApiClient()
    val displayer = RecordingNotificationDisplayer()
    val coordinator = SyncCoordinator(
        prefs = prefs,
        dao = dao,
        apiClient = apiClient,
        displayer = displayer,
        ownPackageName = context.packageName,
    )
    val wsClient = SyncWebSocketClient(
        pingIntervalSeconds = if (prefs.isChinaRomMode) 20L else 25L,
        onPayloadReceived = { payload ->
            coordinator.onRemotePayloadReceived(payload, SyncCoordinator.CHANNEL_WS)
        },
        onConnected = {
            coordinator.flushOutbox()
            delay(350L)
            coordinator.pullPendingAndAck()
        },
    )

    fun startWebSocket() {
        val auth = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        wsClient.start(
            serverUrl = prefs.serverUrl,
            roomId = prefs.roomId,
            authToken = auth,
            deviceId = prefs.deviceId,
            sinceProvider = { 0L },
        )
    }

    suspend fun awaitWsConnected() {
        withTimeout(8_000L) {
            while (wsClient.state.value != WsConnectionState.CONNECTED) {
                delay(25L)
            }
        }
    }

    fun close() {
        wsClient.stop()
        db.close()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DualPhoneEndToEndSimulationTest {

    companion object {
        private val classJson = Json { ignoreUnknownKeys = true }
        private var sharedMockFcmServer: ApplicationEngine? = null

        @Volatile
        private var activeTest: DualPhoneEndToEndSimulationTest? = null

        @BeforeClass
        @JvmStatic
        fun startSharedMockFcmIfLive() {
            val liveUrl = System.getProperty("notisync.liveServerUrl")?.trim().orEmpty()
            if (liveUrl.isBlank()) return

            val mockFcmPort = System.getProperty("notisync.mockFcmPort")?.toIntOrNull() ?: 8788
            val engine = embeddedServer(CIO, port = mockFcmPort, host = "127.0.0.1") {
                routing {
                    post("/fcm/send") {
                        val raw = call.receiveText()
                        val root = classJson.decodeFromString<JsonObject>(raw)
                        val msg = root["message"]!!.jsonObject
                        val targetToken = msg["token"]!!.jsonPrimitive.content
                        val hasNotificationBlock = msg.containsKey("notification")
                        val priority =
                            msg["android"]?.jsonObject?.get("priority")?.jsonPrimitive?.content.orEmpty()
                        val dataMap = msg["data"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }

                        activeTest?.dispatchCapturedFcm(
                            targetToken = targetToken,
                            priority = priority,
                            hasNotificationBlock = hasNotificationBlock,
                            dataMap = dataMap,
                        )
                        call.respondText(
                            """{"name":"projects/sim/messages/ok"}""",
                            ContentType.Application.Json,
                        )
                    }
                }
            }
            engine.start(wait = false)
            sharedMockFcmServer = engine
        }

        @AfterClass
        @JvmStatic
        fun stopSharedMockFcm() {
            activeTest = null
            sharedMockFcmServer?.stop(100, 500)
            sharedMockFcmServer = null
        }
    }

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val fcmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var embeddedServer: EmbeddedRelayServer? = null

    private lateinit var poco: SimulatedPhone
    private lateinit var mi15: SimulatedPhone

    private val capturedFcmPayloads = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

    @Volatile
    private var deliverFcmToPoco = true

    @Volatile
    private var deliverFcmToMi15 = false

    private lateinit var activeServerUrl: String

    @Before
    fun setUp() {
        capturedFcmPayloads.clear()
        deliverFcmToPoco = true
        deliverFcmToMi15 = false

        poco = SimulatedPhone(
            context = context,
            prefsName = "sim_poco_x4_gt_${System.nanoTime()}",
            deviceId = "poco-x4-gt-sim",
            preset = DevicePreset.POCO_X4_GT,
            fcmToken = "fcm-token-poco-x4-gt",
        )
        mi15 = SimulatedPhone(
            context = context,
            prefsName = "sim_mi_15_pro_cn_${System.nanoTime()}",
            deviceId = "mi-15-pro-cn-sim",
            preset = DevicePreset.XIAOMI_15_PRO_CN,
            fcmToken = "",
        )

        activeTest = this

        val liveUrl = System.getProperty("notisync.liveServerUrl")?.trim().orEmpty()
        if (liveUrl.isNotBlank()) {
            activeServerUrl = liveUrl.trimEnd('/')
        } else {
            val server = EmbeddedRelayServer(
                onFcmDispatch = { targetToken, payload ->
                    val dataMap = mapOf(
                        "sync_id" to payload.syncId,
                        "source_device_id" to payload.sourceDeviceId,
                        "source_device_name" to payload.sourceDeviceName,
                        "package_name" to payload.packageName,
                        "app_name" to payload.appName,
                        "title_encrypted" to payload.titleEncrypted,
                        "body_encrypted" to payload.bodyEncrypted,
                        "timestamp" to payload.timestamp.toString(),
                    )
                    dispatchCapturedFcm(
                        targetToken = targetToken,
                        priority = "HIGH",
                        hasNotificationBlock = false,
                        dataMap = dataMap,
                    )
                },
            )
            server.start()
            embeddedServer = server
            activeServerUrl = server.baseUrl
        }
    }

    @After
    fun tearDown() {
        activeTest = null
        poco.close()
        mi15.close()
        embeddedServer?.stop()
    }

    internal fun dispatchCapturedFcm(
        targetToken: String,
        priority: String,
        hasNotificationBlock: Boolean,
        dataMap: Map<String, String>,
    ): Boolean {
        assertEquals("HIGH", priority)
        assertFalse("FCM must be Data-Only without notification block", hasNotificationBlock)
        capturedFcmPayloads.add(targetToken to dataMap)

        val parsed = FcmReceiverService.parseDataMap(dataMap) ?: return false
        if (targetToken == poco.prefs.fcmToken && deliverFcmToPoco) {
            fcmScope.launch {
                poco.coordinator.onRemotePayloadReceived(parsed, SyncCoordinator.CHANNEL_FCM)
            }
            return true
        }
        if (targetToken == mi15.prefs.fcmToken && deliverFcmToMi15) {
            fcmScope.launch {
                mi15.coordinator.onRemotePayloadReceived(parsed, SyncCoordinator.CHANNEL_FCM)
            }
            return true
        }
        return false
    }

    private suspend fun pairAndConnectBoth(connectSockets: Boolean = true) {
        val roomId = AesCipher.generateRoomId() + "_${System.nanoTime().toString().takeLast(6)}"
        val aesKey = AesCipher.generateAesKeyBase64()

        val qrUri = PairingPayload(
            roomId = roomId,
            aesKeyBase64 = aesKey,
            serverUrl = activeServerUrl,
            creatorName = poco.prefs.deviceName,
        ).toPairingUri()
        val scanned = PairingPayload.fromPairingUri(qrUri)

        poco.prefs.savePairing(roomId, aesKey, activeServerUrl)
        mi15.prefs.savePairing(scanned.roomId, scanned.aesKeyBase64, scanned.serverUrl)

        assertTrue(poco.coordinator.registerSelfWithServer().isSuccess)
        assertTrue(mi15.coordinator.registerSelfWithServer().isSuccess)

        if (connectSockets) {
            poco.startWebSocket()
            mi15.startWebSocket()
            poco.awaitWsConnected()
            mi15.awaitWsConnected()
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(20L)
            }
        }
    }

    @Test
    fun tc00_to_tc02_qrPairingE2EEAndBidirectionalRealtimeSyncUnder2Seconds() = runBlocking {
        pairAndConnectBoth()

        // TC01: POCO X4 GT -> Xiaomi 15 Pro CN (< 2000ms)
        val t0 = System.currentTimeMillis()
        val otpBody = "Mã OTP Zalo của bạn là 849201. Không chia sẻ cho ai!"
        val outA = poco.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.zing.zalo",
                appName = "Zalo",
                title = "Zalo Security",
                body = otpBody,
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = t0,
            ),
        )
        assertTrue(outA is OutboundOutcome.Sent)

        embeddedServer?.storedCipherPayloads?.forEach { stored ->
            assertFalse(stored.titleEncrypted.contains("Zalo Security"))
            assertFalse(stored.bodyEncrypted.contains("849201"))
        }

        waitUntil(2_000L) { mi15.displayer.shown.size == 1 }
        val recvOnMi15 = mi15.displayer.shown.first()
        val latencyAtoB = recvOnMi15.shownAtMs - t0
        assertTrue("TC01 latency ${latencyAtoB}ms must be < 2000ms", latencyAtoB < 2_000L)
        assertEquals("[Từ POCO X4 GT - Zalo] Zalo Security", recvOnMi15.formattedTitle)
        assertEquals(otpBody, recvOnMi15.body)

        // TC02: Xiaomi 15 Pro CN -> POCO X4 GT (< 2000ms)
        val t1 = System.currentTimeMillis()
        val bankBody = "SD TK 001100xxxx +25.000.000 VND lúc 14:32. ND: THANH TOAN HOP DONG 🎉"
        val outB = mi15.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.VCB",
                appName = "VCB Digibank",
                title = "Biến động số dư",
                body = bankBody,
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = t1,
            ),
        )
        assertTrue(outB is OutboundOutcome.Sent)

        waitUntil(2_000L) { poco.displayer.shown.size == 1 }
        val recvOnPoco = poco.displayer.shown.first()
        val latencyBtoA = recvOnPoco.shownAtMs - t1
        assertTrue("TC02 latency ${latencyBtoA}ms must be < 2000ms", latencyBtoA < 2_000L)
        assertEquals("[Từ Xiaomi 15 Pro (CN) - VCB Digibank] Biến động số dư", recvOnPoco.formattedTitle)
        assertEquals(bankBody, recvOnPoco.body)

        assertEquals(2, poco.dao.getRecentLogs(50).size)
        assertEquals(2, mi15.dao.getRecentLogs(50).size)
    }

    @Test
    fun tc03_antiLoopDualChannelDeduplicationReverseDedupAndNoiseFilter() = runBlocking {
        pairAndConnectBoth()

        // TC03a: Re-inject synced notification back into Mi 15 Pro listener -> MUST NOT loop
        val syncedEchoAttempt = NotificationCandidate(
            packageName = context.packageName,
            appName = "NotiSync Dual",
            title = "[Từ POCO X4 GT - Zalo] Minh",
            body = "Đừng lặp lại",
            flags = 0,
            isOngoing = false,
            isSyncedExtra = true,
            timestamp = System.currentTimeMillis(),
        )
        val echoResult = mi15.coordinator.onLocalNotificationCaptured(syncedEchoAttempt)
        assertTrue(echoResult is OutboundOutcome.Skipped)
        assertEquals(0, poco.displayer.shown.size)

        // TC03b: Dual delivery (WS + FCM) of identical payload to POCO -> display ONLY ONCE
        val now = System.currentTimeMillis()
        val payload = SyncPayload(
            syncId = "dual_channel_sync_${System.nanoTime()}",
            sourceDeviceId = mi15.prefs.deviceId,
            sourceDeviceName = mi15.prefs.deviceName,
            packageName = "com.zing.zalo",
            appName = "Zalo",
            titleEncrypted = AesCipher.encrypt("Trần B", poco.prefs.aesKeyBase64),
            bodyEncrypted = AesCipher.encrypt("Alo bạn ơi", poco.prefs.aesKeyBase64),
            timestamp = now,
        )
        val results = listOf(
            async { poco.coordinator.onRemotePayloadReceived(payload, SyncCoordinator.CHANNEL_WS) },
            async { poco.coordinator.onRemotePayloadReceived(payload, SyncCoordinator.CHANNEL_FCM) },
        ).awaitAll()

        assertEquals(1, results.count { it is InboundOutcome.Displayed })
        assertEquals(1, results.count { it is InboundOutcome.DuplicateSyncId })
        assertEquals(1, poco.displayer.shown.size)

        // TC03c-forward: Mi 15 Pro receives native Zalo FIRST (ORIGIN_LOCAL), then synced copy from POCO arrives -> DuplicateContent skipped!
        val forwardTitle = "Trưởng Nhóm"
        val forwardBody = "Đã gửi file thiết kế mới"
        val nativeFirst = mi15.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.zing.zalo",
                appName = "Zalo",
                title = forwardTitle,
                body = forwardBody,
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = now + 500L,
            ),
        )
        assertTrue(nativeFirst is OutboundOutcome.Sent)
        waitUntil(2_000L) { poco.displayer.shown.size == 2 }

        val delayedDuplicateFromPoco = SyncPayload(
            syncId = "poco_dup_content_${System.nanoTime()}",
            sourceDeviceId = poco.prefs.deviceId,
            sourceDeviceName = poco.prefs.deviceName,
            packageName = "com.zing.zalo",
            appName = "Zalo",
            titleEncrypted = AesCipher.encrypt(forwardTitle, mi15.prefs.aesKeyBase64),
            bodyEncrypted = AesCipher.encrypt(forwardBody, mi15.prefs.aesKeyBase64),
            timestamp = now + 1000L,
        )
        val dupInbound = mi15.coordinator.onRemotePayloadReceived(
            delayedDuplicateFromPoco,
            SyncCoordinator.CHANNEL_WS,
        )
        assertTrue(dupInbound is InboundOutcome.DuplicateContent)
        assertEquals(0, mi15.displayer.shown.size)

        // TC03d: Reverse Dedup + Auto-Dismiss when POCO syncs first, then native Zalo arrives late on Mi 15 Pro
        val sharedTitle = "Nhóm Công Ty"
        val sharedBody = "Họp gấp lúc 15h nhé mọi người"
        val tShared = System.currentTimeMillis()
        poco.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.zing.zalo",
                appName = "Zalo",
                title = sharedTitle,
                body = sharedBody,
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = tShared,
            ),
        )
        waitUntil(2_000L) { mi15.displayer.shown.size == 1 }
        val syncedNotifIdOnMi15 = mi15.displayer.shown.first().id

        val lateNativeOnMi15 = mi15.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.zing.zalo",
                appName = "Zalo",
                title = sharedTitle,
                body = sharedBody,
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = tShared + 2000L,
            ),
        )
        assertTrue(lateNativeOnMi15 is OutboundOutcome.DedupSkipped)
        assertTrue(
            "Synced notification should be auto-dismissed when native arrives",
            syncedNotifIdOnMi15 in mi15.displayer.canceledIds,
        )
        delay(200L)
        assertEquals(2, poco.displayer.shown.size)

        // TC03e: Noise filter blocks ongoing, group summary, and non-whitelisted app
        assertTrue(
            poco.coordinator.onLocalNotificationCaptured(
                NotificationCandidate("com.zing.zalo", "Zalo", "Đang gọi", "01:23", Notification.FLAG_ONGOING_EVENT, true, false, now),
            ) is OutboundOutcome.Skipped,
        )
        assertTrue(
            poco.coordinator.onLocalNotificationCaptured(
                NotificationCandidate("com.zing.zalo", "Zalo", "3 tin mới", "", Notification.FLAG_GROUP_SUMMARY, false, false, now),
            ) is OutboundOutcome.Skipped,
        )
        assertTrue(
            poco.coordinator.onLocalNotificationCaptured(
                NotificationCandidate("com.zhiliaoapp.musically", "TikTok", "Video mới", "Xem ngay", 0, false, false, now),
            ) is OutboundOutcome.Skipped,
        )
    }

    @Test
    fun tc04_deepSleepDozeRecoveryViaFcmOnPocoAndKeepAliveWsOnMi15ChinaRom() = runBlocking {
        pairAndConnectBoth()

        // TC04a: POCO X4 GT in Doze (WS sleeping/closed) -> Mi 15 Pro sends SMS -> FCM High Priority wakes POCO
        poco.wsClient.stop()
        delay(150L)

        val t0 = System.currentTimeMillis()
        val smsOtp = "Vietcombank: OTP 551902 cho GD 2.000.000 VND"
        val out = mi15.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.android.mms",
                appName = "SMS",
                title = "Vietcombank",
                body = smsOtp,
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = t0,
            ),
        )
        assertTrue(out is OutboundOutcome.Sent)

        waitUntil(3_000L) { poco.displayer.shown.size == 1 }
        val wokenOnPoco = poco.displayer.shown.first()
        assertEquals(smsOtp, wokenOnPoco.body)
        assertTrue("Wake screen must be triggered in Doze", wokenOnPoco.wakeScreen)
        assertTrue("FCM payload must have been dispatched", capturedFcmPayloads.isNotEmpty())

        // TC04b: Mi 15 Pro China ROM has NO FCM (GMS blocked) -> POCO sends Gmail -> WebSocket Keep-Alive delivers instantly
        val t1 = System.currentTimeMillis()
        val mailBody = "Hợp đồng đã được duyệt. Vui lòng kiểm tra file đính kèm."
        poco.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.google.android.gm",
                appName = "Gmail",
                title = "Phòng Nhân Sự",
                body = mailBody,
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = t1,
            ),
        )

        waitUntil(2_000L) { mi15.displayer.shown.size == 1 }
        val recvOnMi15 = mi15.displayer.shown.first()
        assertEquals(mailBody, recvOnMi15.body)
        assertTrue(recvOnMi15.wakeScreen)
    }

    @Test
    fun tc05_offlineQueueRecoveryOnAirplaneModeBothDirections() = runBlocking {
        // TC05a: Mi 15 Pro goes into Airplane Mode (WS offline, no FCM)
        pairAndConnectBoth(connectSockets = false)
        poco.startWebSocket()
        poco.awaitWsConnected()

        val baseTs = System.currentTimeMillis()
        val expectedMessages = listOf(
            "Zalo" to "Tin nhắn 1 khi Mi 15 mất mạng",
            "SMS" to "OTP 112233",
            "VCB Digibank" to "+5.000.000 VND",
            "Gmail" to "Báo cáo tháng 12",
            "Cuộc gọi nhỡ" to "Cuộc gọi nhỡ từ Sếp",
        )

        expectedMessages.forEachIndexed { idx, (appName, body) ->
            val pkg = when (appName) {
                "Zalo" -> "com.zing.zalo"
                "SMS" -> "com.android.mms"
                "VCB Digibank" -> "com.VCB"
                "Gmail" -> "com.google.android.gm"
                else -> "com.google.android.dialer"
            }
            val out = poco.coordinator.onLocalNotificationCaptured(
                NotificationCandidate(
                    packageName = pkg,
                    appName = appName,
                    title = "Thông báo #${idx + 1}",
                    body = body,
                    flags = 0,
                    isOngoing = false,
                    isSyncedExtra = false,
                    timestamp = baseTs + (idx + 1) * 1000L,
                ),
            )
            assertTrue(out is OutboundOutcome.Sent)
        }

        // Turn Airplane Mode OFF on Mi 15 Pro -> WebSocket reconnects and pulls all 5 in exact order
        mi15.startWebSocket()
        mi15.awaitWsConnected()

        waitUntil(5_000L) { mi15.displayer.shown.size == 5 }
        assertEquals(expectedMessages.map { it.second }, mi15.displayer.shown.map { it.body })

        delay(250L)
        val auth = AesCipher.deriveRoomAuthToken(mi15.prefs.roomId, mi15.prefs.aesKeyBase64)
        val remaining = mi15.apiClient.getPending(
            mi15.prefs.serverUrl,
            mi15.prefs.roomId,
            auth,
            mi15.prefs.deviceId,
            since = 0L,
        ).getOrThrow()
        assertEquals(0, remaining.size)

        // TC05b: Sender POCO X4 GT goes into Airplane Mode while capturing 3 notifications
        val realUrl = poco.prefs.serverUrl
        poco.wsClient.stop()
        poco.prefs.serverUrl = "http://127.0.0.1:1"

        for (i in 1..3) {
            val out = poco.coordinator.onLocalNotificationCaptured(
                NotificationCandidate(
                    packageName = "com.zing.zalo",
                    appName = "Zalo",
                    title = "Offline Sender #$i",
                    body = "Outbox tin $i",
                    flags = 0,
                    isOngoing = false,
                    isSyncedExtra = false,
                    timestamp = baseTs + 10_000L + i * 1000L,
                ),
            )
            assertTrue(out is OutboundOutcome.QueuedOffline)
        }
        assertEquals(3, poco.dao.getOutboxCount())

        poco.prefs.serverUrl = realUrl
        val flushed = poco.coordinator.flushOutbox()
        assertEquals(3, flushed)
        assertEquals(0, poco.dao.getOutboxCount())

        waitUntil(5_000L) { mi15.displayer.shown.size == 8 }
        assertEquals(
            listOf("Outbox tin 1", "Outbox tin 2", "Outbox tin 3"),
            mi15.displayer.shown.takeLast(3).map { it.body },
        )
    }

    @Test
    fun tc06_securityWrongKeyTamperUnauthorizedRoomAnd50LogCap() = runBlocking {
        pairAndConnectBoth(connectSockets = false)

        val wrongAuthRes = poco.apiClient.getStatus(
            poco.prefs.serverUrl,
            poco.prefs.roomId,
            "invalid-auth-token-000000",
        )
        assertTrue(wrongAuthRes.isFailure)

        val badKey = AesCipher.generateAesKeyBase64()
        val badPayload = SyncPayload(
            syncId = "bad_key_${System.nanoTime()}",
            sourceDeviceId = poco.prefs.deviceId,
            sourceDeviceName = poco.prefs.deviceName,
            packageName = "com.zing.zalo",
            appName = "Zalo",
            titleEncrypted = AesCipher.encrypt("Hack", badKey),
            bodyEncrypted = AesCipher.encrypt("Invalid", badKey),
            timestamp = System.currentTimeMillis(),
        )
        val decryptRes = mi15.coordinator.onRemotePayloadReceived(badPayload, SyncCoordinator.CHANNEL_WS)
        assertTrue(decryptRes is InboundOutcome.DecryptionFailed)
        assertEquals(0, mi15.displayer.shown.size)

        val baseTs = System.currentTimeMillis()
        for (i in 1..60) {
            val payload = SyncPayload(
                syncId = "cap_test_${i}_${System.nanoTime()}",
                sourceDeviceId = poco.prefs.deviceId,
                sourceDeviceName = poco.prefs.deviceName,
                packageName = "com.zing.zalo",
                appName = "Zalo",
                titleEncrypted = AesCipher.encrypt("Tiêu đề $i", mi15.prefs.aesKeyBase64),
                bodyEncrypted = AesCipher.encrypt("Nội dung $i", mi15.prefs.aesKeyBase64),
                timestamp = baseTs + i,
            )
            val res = mi15.coordinator.onRemotePayloadReceived(payload, SyncCoordinator.CHANNEL_WS)
            assertTrue(res is InboundOutcome.Displayed)
        }
        val logs = mi15.dao.getRecentLogs(100)
        assertEquals(50, logs.size)
        assertEquals("Tiêu đề 60", logs.first().title)
    }

    @Test
    fun tc07_emptyTitleOrBodySyncAndTestNotificationBypassWhitelist() = runBlocking {
        pairAndConnectBoth()

        // Empty title / empty body must decrypt cleanly (GCM tag-only ciphertext for "")
        val emptyBodyCandidate = NotificationCandidate(
            packageName = "com.zing.zalo",
            appName = "Zalo",
            title = "Chỉ có tiêu đề",
            body = "",
            flags = 0,
            isOngoing = false,
            isSyncedExtra = false,
            timestamp = System.currentTimeMillis(),
        )
        val out = poco.coordinator.onLocalNotificationCaptured(emptyBodyCandidate)
        assertTrue(out is OutboundOutcome.Sent)
        waitUntil(2_000L) { mi15.displayer.shown.size == 1 }
        assertEquals("[Từ POCO X4 GT - Zalo] Chỉ có tiêu đề", mi15.displayer.shown.first().formattedTitle)
        assertEquals("", mi15.displayer.shown.first().body)

        // sendTestNotification() must succeed even if whitelist is empty
        poco.prefs.selectedPackages = emptySet()
        val testOut = poco.coordinator.sendTestNotification()
        assertTrue(testOut is OutboundOutcome.Sent)
        waitUntil(2_000L) { mi15.displayer.shown.size == 2 }
        assertTrue(mi15.displayer.shown[1].formattedTitle.contains("Zalo (Test)"))
    }

    @Test
    fun tc08_outOfOrderDelayedOutboxStillDeliveredWhenSinceZero() = runBlocking {
        pairAndConnectBoth(connectSockets = false)

        val t0 = System.currentTimeMillis()
        // Queue an older offline notification on POCO (simulate offline)
        val realUrl = poco.prefs.serverUrl
        poco.prefs.serverUrl = "http://127.0.0.1:1"
        val offlineOld = poco.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.zing.zalo",
                appName = "Zalo",
                title = "Tin cũ khi offline",
                body = "Nội dung cũ t0",
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = t0,
            ),
        )
        assertTrue(offlineOld is OutboundOutcome.QueuedOffline)

        // Restore network on POCO, Mi 15 Pro connects and receives a newer message t0+5000 FIRST
        poco.prefs.serverUrl = realUrl
        mi15.startWebSocket()
        mi15.awaitWsConnected()

        val newer = poco.coordinator.onLocalNotificationCaptured(
            NotificationCandidate(
                packageName = "com.zing.zalo",
                appName = "Zalo",
                title = "Tin mới hơn",
                body = "Nội dung mới t0+5000",
                flags = 0,
                isOngoing = false,
                isSyncedExtra = false,
                timestamp = t0 + 5000L,
            ),
        )
        assertTrue(newer is OutboundOutcome.Sent)
        waitUntil(2_000L) { mi15.displayer.shown.size == 1 }

        // Now POCO flushes the older outbox item (timestamp t0 < lastReceivedTimestamp)
        val flushed = poco.coordinator.flushOutbox()
        assertEquals(1, flushed)
        waitUntil(2_000L) { mi15.displayer.shown.size == 2 }
        assertEquals("Nội dung cũ t0", mi15.displayer.shown[1].body)
    }
}
