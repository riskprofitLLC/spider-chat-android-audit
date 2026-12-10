package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreEvent
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.OutboxDrainer
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// F-26: доказательство, что возобновление outbox после смерти процесса/ребута
// работает при ЛЮБОЙ реализации StorageRepository — тесты гоняют те же сценарии
// выживания на фейковом durable-репозитории (персистит outbox сам, как будущая
// реализация A3 в shared), а не только на DurableOutboxStorage поверх in-memory.
class DurableRepositorySwitchTest {

    private val room = "11".repeat(32)

    private fun envelopeRaw(seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = 0x01,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = ByteArray(32) { 0x22 },
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 1000L,
            payload = "text".toByteArray(),
            signature = ByteArray(64)
        )
    )

    private fun tempFile(prefix: String): File =
        File.createTempFile(prefix, ".tsv").also { it.deleteOnExit() }

    // Убийство процесса при durable-репозитории (без wrapper'а): записи
    // восстановлены самим репозиторием, recoverInterrupted снимает SENDING,
    // дренаж доставляет ровно один раз, ack -> sent, после ребута дубля нет.
    @Test
    fun processKillResumeWorksOnDurableRepository() {
        val backing = tempFile("durable-outbox")
        val transport = CountingTransport()

        val first = FakeDurableStorageRepository(backing)
        first.enqueueOutbox(room, envelopeRaw(1), 1000L)
        val sendingId = first.enqueueOutbox(room, envelopeRaw(2), 1000L)
        first.updateOutboxState(sendingId, OutboxState.SENDING, 1100L)
        val sentId = first.enqueueOutbox(room, envelopeRaw(3), 1000L)
        first.updateOutboxState(sentId, OutboxState.SENT, 1200L)

        // «Смерть процесса»: новый экземпляр поверх того же файла.
        val second = FakeDurableStorageRepository(backing)
        assertEquals(1, second.outboxByState(OutboxState.PENDING).size, "pending восстановлен durable-репозиторием")
        assertEquals(1, second.outboxByState(OutboxState.SENDING).size, "sending восстановлен")
        assertTrue(second.outboxByState(OutboxState.SENT).isEmpty(), "sent терминальный — не возвращается")

        val drainer = OutboxDrainer(second, transport)
        assertEquals(1, drainer.recoverInterrupted(2000L), "sending -> pending на рестарте")
        val report = drainer.drainOnce(2000L)
        assertEquals(2, report.awaitingAck.size)
        assertEquals(2, transport.sentCount, "каждая запись ушла ровно один раз")
        drainer.onDeliveryAck(room, 1, 2100L)
        drainer.onDeliveryAck(room, 2, 2100L)

        // «Ребут»: sent не возвращается, дубля отправки нет.
        val third = FakeDurableStorageRepository(backing)
        assertTrue(third.outboxByState(OutboxState.PENDING).isEmpty())
        assertTrue(third.outboxByState(OutboxState.SENDING).isEmpty())
        OutboxDrainer(third, transport).drainOnce(3000L)
        assertEquals(2, transport.sentCount, "после ребута повторной отправки нет")
    }

    // Hazard-доказательство для DURABLE-STORAGE.md: DurableOutboxStorage поверх
    // durable-делегата дублирует записи при рестарте (делегат восстановил сам +
    // journal replay добавил копию). Поэтому при переходе на durable StorageRepository
    // wrapper снимается — этот тест фиксирует, почему.
    @Test
    fun wrapperOverDurableDelegateDuplicatesOnRestart() {
        val backing = tempFile("durable-backing")
        val journal = tempFile("wrapper-journal")

        val first = DurableOutboxStorage(FakeDurableStorageRepository(backing), journal)
        first.enqueueOutbox(room, envelopeRaw(1), 1000L)

        // Рестарт: durable-делегат восстановил запись сам, wrapper replay — поверх.
        val second = DurableOutboxStorage(FakeDurableStorageRepository(backing), journal)
        val pending = second.outboxByState(OutboxState.PENDING)
        assertEquals(2, pending.size, "hazard: delegate-restored + journal-replay = дубль записи")
        assertTrue(
            pending.map { RoomOpsCodec.bytesToHex(it.envelopeRaw) }.distinct().size == 1,
            "обе записи — один и тот же конверт"
        )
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
