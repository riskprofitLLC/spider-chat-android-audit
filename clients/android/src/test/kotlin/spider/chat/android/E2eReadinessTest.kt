package spider.chat.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.ui.RoomController
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.FakeTransportRepository
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.MuteOp
import spider.chat.domain.DomainResult
import java.io.File

// Host dry-run готовности device-gated сценариев (tests/e2e/dialog-apps,
// tests/e2e/room-moderation): всё, что сценарию нужно от клиента, кроме самого
// устройства — debug-extras, logcat-маркеры, манифест — проверяется здесь.
class E2eReadinessTest {

    private val room = "11".repeat(32)

    // 1. Intent-extras, которые run.sh передаёт через am start, совпадают с
    //    константами клиента (иначе am start молча не применит стенд).
    @Test
    fun standbyExtrasMatchScenarioContracts() {
        assertEquals("spider.chat.android.extra.BOOTSTRAP_ADDR", EXTRA_BOOTSTRAP_ADDR)
        assertEquals("spider.chat.android.extra.DESKTOP_PEER_KEY", EXTRA_DESKTOP_PEER_KEY)
        assertEquals("spider.chat.android.extra.AUTO_SEND_TEXT", EXTRA_AUTO_SEND_TEXT)
        assertEquals("spider.chat.android.extra.ROOM_ID_HEX", EXTRA_ROOM_ID_HEX)
        assertEquals("spider.chat.android.extra.MODERATION_ACTION", EXTRA_MODERATION_ACTION)
        assertEquals("spider.chat.android.extra.OPEN_ROOM_ID", EXTRA_OPEN_ROOM_ID)
    }

    // 2. Манифест даёт сценарию: launchable MainActivity, permissions FGS/сеть/boot,
    //    приёмники (boot/watchdog/standby/stop), ACTION_SEND.
    @Test
    fun manifestProvidesScenarioSurface() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains(".MainActivity"), "launchable activity")
        assertTrue(manifest.contains("android.intent.action.MAIN"))
        for (perm in listOf(
            "android.permission.INTERNET",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.POST_NOTIFICATIONS"
        )) {
            assertTrue(manifest.contains(perm), "permission $perm")
        }
        for (receiver in listOf(
            "SwarmBootReceiver", "SwarmWatchdogReceiver", "StandbyReceiver", "SwarmStopReceiver"
        )) {
            assertTrue(manifest.contains(receiver), "receiver $receiver")
        }
        assertTrue(manifest.contains("android.intent.action.SEND"), "share-intent ACTION_SEND")
        assertTrue(manifest.contains("foregroundServiceType"), "FGS type в манифесте")
    }

    // 3. Синхронные logcat-маркеры сценариев fires из контроллера (захват logDebug):
    //    deliver/outbox, room joined, moderation sent/applied.
    @Test
    fun controllerEmitsScenarioMarkers() {
        val logs = mutableListOf<String>()
        val repo = InMemoryStorageRepository().also { it.open() }
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo, FakeTransportRepository(), gateway,
            logDebug = { _, msg -> logs.add(msg) }
        )

        // room-moderation: вход в комнату (до send, иначе канал уже открыт и маркер не пишется).
        assertTrue(controller.joinRoom(room))
        assertTrue(logs.any { it.contains("room joined $room") }, "маркер room joined")

        // dialog-apps: сообщение ушло из приложения в транспорт.
        controller.send(room, "e2e dry run")
        assertTrue(logs.any { it.contains("deliver: room=") && it.contains("outbox=") },
            "маркер deliver/outbox: ${logs.filter { it.contains("deliver") }}")

        val peer = "33".repeat(32)
        controller.moderate(room, spider.chat.domain.ModerationAction.Mute(60_000L), peer)
        assertTrue(logs.any { it.contains("moderation sent type=0x") && it.contains("target=$peer") },
            "маркер moderation sent")

        // moderation applied: mute-конверт от пира через приёмный путь (SF-блоб).
        val nowMs = System.currentTimeMillis()
        gateway.sfOpenResult = DomainResult.Success(
            Envelope.encode(
                Envelope(
                    version = Envelope.VERSION, type = EnvelopeType.MUTE.code,
                    roomId = RoomOpsCodec.hexToBytes(room),
                    authorKey = RoomOpsCodec.hexToBytes(peer), seq = 1,
                    prevHash = ByteArray(32), timestampMs = nowMs,
                    payload = RoomOpsCodec.encodeMute(MuteOp(peer, 60_000L, null)),
                    signature = ByteArray(64)
                )
            )
        )
        val header = ByteArray(spider.chat.domain.StoreForwardPolicy.HEADER_LEN).also {
            it[0] = spider.chat.domain.StoreForwardPolicy.SF_BLOB_VERSION.toByte()
            ByteArray(32) { 0x77 }.copyInto(it, 1)
            fun put64(at: Int, v: Long) = (0..7).forEach { i -> it[at + i] = (v shr (8 * i)).toByte() }
            put64(33, nowMs); put64(41, spider.chat.domain.StoreForwardPolicy.DEFAULT_SF_TTL_MS)
            put64(49, 1); put64(59, 42); it[57] = 0; it[58] = 0; it[67] = 8
        } + ByteArray(8) { 1 }
        assertTrue(controller.handleSfBlob(peer, header, nowMs))
        assertTrue(logs.any { it.contains("moderation applied type=0x") && it.contains("target=$peer") },
            "маркер moderation applied")
    }

    // 4. Асинхронные маркеры (event-циклы) присутствуют в исходнике контроллера —
    //    dry-run без устройства: peer connected / announce ok / peer lookup desktop.
    @Test
    fun asyncMarkersPresentInControllerSource() {
        val src = File("src/main/kotlin/spider/chat/android/ui/RoomController.kt").readText()
        for (marker in listOf(
            "peer connected: ", "announce ok", "peer lookup desktop: "
        )) {
            assertTrue(src.contains(marker), "маркер '$marker' в RoomController")
        }
    }
}
