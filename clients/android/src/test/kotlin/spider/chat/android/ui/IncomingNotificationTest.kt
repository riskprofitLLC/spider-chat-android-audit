package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoreForwardPolicy
import java.io.File

// Аудит Ф3: уведомления о входящих сообщениях при работающем FGS — входящий
// MESSAGE от другого автора (в т.ч. из SF-блоба) вызывает notifier, своё эхо — нет.
class IncomingNotificationTest {

    private val room = "11".repeat(32)
    private val peerAuthor = ByteArray(32) { 0x33 }
    private val peerAuthorHex = RoomOpsCodec.bytesToHex(peerAuthor)

    private fun blob(createdAtMs: Long): ByteArray {
        val header = ByteArray(StoreForwardPolicy.HEADER_LEN)
        header[0] = StoreForwardPolicy.SF_BLOB_VERSION.toByte()
        ByteArray(32) { 0x77 }.copyInto(header, 1)
        fun put64(at: Int, v: Long) = (0..7).forEach { header[at + it] = (v shr (8 * it)).toByte() }
        fun put16(at: Int, v: Int) {
            header[at] = (v and 0xFF).toByte()
            header[at + 1] = ((v shr 8) and 0xFF).toByte()
        }
        put64(33, createdAtMs)
        put64(41, StoreForwardPolicy.DEFAULT_SF_TTL_MS)
        put64(49, 1)
        put16(57, 0)
        put64(59, 42)
        header[67] = 8
        return header + ByteArray(8) { 0x01 }
    }

    private fun incomingMessageRaw(text: String, seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = EnvelopeType.MESSAGE.code,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = peerAuthor,
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 2000L,
            payload = text.toByteArray(),
            signature = ByteArray(64)
        )
    )

    @Test
    fun incomingMessageFromPeerTriggersNotifier() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, File.createTempFile("notify-outbox", ".tsv").also { it.deleteOnExit() })
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        gateway.sfOpenResult = DomainResult.Success(incomingMessageRaw("привет из офлайна", seq = 3))
        val notifications = mutableListOf<Triple<String, String, String>>()
        val controller = RoomController(
            storage,
            spider.chat.domain.FakeTransportRepository(),
            gateway,
            { _, _ -> },
            incomingNotifier = { r, a, t -> notifications.add(Triple(r, a, t)) }
        )

        // Конверт пришёл через SF-блоб (офлайн-доставка) — тот же приёмный путь.
        assertTrue(controller.handleSfBlob(peerAuthorHex, blob(nowMs), nowMs))
        assertEquals(1, notifications.size, "входящее сообщение уведомило")
        assertEquals(room, notifications.single().first)
        assertEquals(peerAuthorHex, notifications.single().second)
        assertEquals("привет из офлайна", notifications.single().third)
        // И конверт записан в лог комнаты.
        assertTrue(repo.envelope(peerAuthorHex, 3) != null)
    }

    @Test
    fun ownEchoDoesNotTriggerNotifier() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, File.createTempFile("notify-outbox2", ".tsv").also { it.deleteOnExit() })
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        val notifications = mutableListOf<String>()
        val controller = RoomController(
            storage,
            spider.chat.domain.FakeTransportRepository(),
            gateway,
            { _, _ -> },
            incomingNotifier = { _, _, t -> notifications.add(t) }
        )
        // Своё сообщение уже в логе — входящее «эхо» того же автора/seq не уведомляет.
        controller.send(room, "своё сообщение")
        val own = repo.envelopesOfRoom(room).single()
        gateway.sfOpenResult = DomainResult.Success(own.rawBytes)
        controller.handleSfBlob(RoomOpsCodec.bytesToHex(ByteArray(32) { 0x22 }), blob(nowMs), nowMs)
        assertTrue(notifications.isEmpty(), "своё эхо не порождает уведомление")
    }
}
