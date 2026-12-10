package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreEvent
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeAppend
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.OutboxDrainer
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.SfBlobRecord
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// F-26: шов переключен на настоящий durable SqliteStorageRepository (A3, shared).
// Тесты доказывают на реальной реализации: outbox resume после kill/ребута без
// WAL-обёртки (обёртка поверх durable дублирует — DURABLE-STORAGE.md), семантика
// SF-журнала не изменилась, и НОВОЕ: история сообщений переживает смерть процесса
// и ребут (раньше невозможно — in-memory терял всё).
class StorageSeamTest {

    private val room = "11".repeat(32)
    private val holderHex = "aa".repeat(32)
    private val sender = ByteArray(32) { 0x55 }
    private val senderHex = RoomOpsCodec.bytesToHex(sender)
    private val author = ByteArray(32) { 0x22 }
    private val authorHex = RoomOpsCodec.bytesToHex(author)

    private fun envelopeRaw(seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = 0x01,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = author,
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 1000L,
            payload = "text".toByteArray(),
            signature = ByteArray(64)
        )
    )

    private fun storedEnvelope(seq: Long): StoredEnvelope = StoredEnvelope(
        authorKeyHex = authorHex,
        seq = seq,
        version = Envelope.VERSION,
        typeCode = 0x01,
        roomIdHex = room,
        prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
        timestampMs = 1000L,
        payloadBytes = "text".toByteArray(),
        signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
        rawBytes = envelopeRaw(seq)
    )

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

    private fun tempDb(): File =
        kotlin.io.path.createTempDirectory(prefix = "seam-db").toFile()
            .let { File(it, "spider-chat.db") }

    // Durable-шов поверх НАСТОЯЩЕГО SqliteStorageRepository: outbox resume после
    // «смерти процесса» и «ребута» без WAL-обёртки — записи на месте, доставка
    // ровно один раз, sent не возвращается (дубля нет).
    @Test
    fun durableSeamResumesOutboxAfterKillAndReboot() {
        val db = tempDb()
        val transport = CountingTransport()

        val first = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        first.enqueueOutbox(room, envelopeRaw(1), 1000L)
        val sendingId = first.enqueueOutbox(room, envelopeRaw(2), 1000L)
        first.updateOutboxState(sendingId, OutboxState.SENDING, 1100L)
        val sentId = first.enqueueOutbox(room, envelopeRaw(3), 1000L)
        first.updateOutboxState(sentId, OutboxState.SENT, 1200L)

        // «Смерть процесса»: новый экземпляр поверх того же файла БД.
        val second = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        assertEquals(1, second.outboxByState(OutboxState.PENDING).size, "pending восстановлен из SQLite")
        assertEquals(1, second.outboxByState(OutboxState.SENDING).size, "sending восстановлен")
        // SENT персистентен в durable-хранилище, но терминален: дренаж его не трогает.
        assertEquals(1, second.outboxByState(OutboxState.SENT).size)

        val drainer = OutboxDrainer(second, transport)
        assertEquals(1, drainer.recoverInterrupted(2000L), "sending -> pending")
        assertEquals(2, drainer.drainOnce(2000L).awaitingAck.size)
        assertEquals(2, transport.sentCount, "каждая запись ушла ровно один раз")
        drainer.onDeliveryAck(room, 1, 2100L)
        drainer.onDeliveryAck(room, 2, 2100L)

        // «Ребут»: pending/sending пусты (доставлены), sent терминальный — дубля отправки нет.
        val third = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        assertTrue(third.outboxByState(OutboxState.PENDING).isEmpty())
        assertTrue(third.outboxByState(OutboxState.SENDING).isEmpty())
        val reportAfterReboot = OutboxDrainer(third, transport).drainOnce(3000L)
        assertTrue(reportAfterReboot.awaitingAck.isEmpty(), "sent не уходит повторно после ребута")
        assertEquals(2, transport.sentCount, "после ребута дубля отправки нет")
    }

    // SF-журнал не зависит от реализации хранилища: на durable-шве семантика
    // «применяются только недостающие блобы» сохранена после «рестарта».
    @Test
    fun sfBlobJournalSemanticsUnchangedOnDurableSeam() {
        val db = tempDb()
        val seenFile = File(db.parentFile, "sf-seen.txt")
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        val sealedBlob = blob(nowMs)
        gateway.sealResult = DomainResult.Success(sealedBlob)
        gateway.sfOpenResult = DomainResult.Success(envelopeRaw(9))
        gateway.nextBlobResult = SfBlobRecord(sender, sealedBlob)

        // До «смерти»: блоб обработан, хеш в журнале; хранилище — durable-шов.
        StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val coordinatorBefore = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
        coordinatorBefore.onPeerConnected(holderHex)
        assertNotNull(coordinatorBefore.onBlobReceived(senderHex, sealedBlob, nowMs))
        assertEquals(1, gateway.openCalls.size)

        // «Рестарт» на durable-шве: новый репозиторий + тот же SF-журнал —
        // повторный блоб отклоняется, перезапрос у держателя уходит.
        StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val coordinatorAfter = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
        coordinatorAfter.resumeAfterProcessDeath(listOf(holderHex))
        assertEquals(2, gateway.requestCalls.size)
        assertNull(
            coordinatorAfter.onBlobReceived(senderHex, sealedBlob, nowMs + 1000),
            "обработанный до рестарта блоб не применяется повторно"
        )
        assertEquals(1, gateway.openCalls.size)
    }

    // НОВОЕ после переключения на durable: история сообщений переживает смерть
    // процесса и ребут (раньше in-memory терял лог целиком). Включая якоря цепочки:
    // lastSeqOf / lastCanonicalHashOf персистентны, следующий seq не коллизирует.
    @Test
    fun messageHistorySurvivesProcessDeathAndReboot() {
        val db = tempDb()
        val url = "jdbc:sqlite:${db.absolutePath}"

        val first = StorageFactory.durable(JdbcSqliteDriver(url))
        first.saveRoom(
            spider.chat.domain.RoomRecord(
                roomIdHex = room, createdAtMs = 1000L, metaJson = """{"name":"Тест"}"""
            )
        )
        assertTrue(first.appendEnvelope(storedEnvelope(0)) is EnvelopeAppend.Appended)
        assertTrue(first.appendEnvelope(storedEnvelope(1)) is EnvelopeAppend.Appended)
        // Дедуп по C1 на durable: повторная запись той же пары — Duplicate.
        assertTrue(first.appendEnvelope(storedEnvelope(1)) is EnvelopeAppend.Duplicate)

        // «Смерть процесса»: новый экземпляр поверх того же файла.
        val second = StorageFactory.durable(JdbcSqliteDriver(url))
        assertEquals(2, second.envelopesOfRoom(room).size, "лог пережил смерть процесса")
        assertNotNull(second.envelope(authorHex, 1))
        assertEquals(1L, second.lastSeqOf(authorHex), "высший seq персистентен")
        assertNotNull(second.lastCanonicalHashOf(authorHex), "якорь цепочки персистентен")
        assertEquals(1, second.rooms().size, "комната пережила смерть процесса")

        // Следующая запись автора получает seq=2 без коллизии по (author, seq).
        assertTrue(second.appendEnvelope(storedEnvelope(2)) is EnvelopeAppend.Appended)

        // «Ребут»: третий экземпляр видит всю историю.
        val third = StorageFactory.durable(JdbcSqliteDriver(url))
        assertEquals(3, third.envelopesOfRoom(room).size, "лог пережил ребут")
        assertEquals(2L, third.lastSeqOf(authorHex))
    }

    private class CountingTransport : TransportRepository {
        var sentCount = 0
            private set

        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_counting"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> {
            sentCount++
            return DomainResult.Success(Unit)
        }

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
    }
}
