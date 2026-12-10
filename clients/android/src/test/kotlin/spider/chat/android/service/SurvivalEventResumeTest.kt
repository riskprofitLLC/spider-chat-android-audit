package spider.chat.android.service

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreEvent
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeCodec
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.OutboxBackoff
import spider.chat.domain.OutboxDrainer
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.TransportRepository
import java.io.File

// Host-тесты линии F-17/F6: для каждого события выживания (убийство процесса,
// перезагрузка, возврат соединения) план восстановления обязан вернуть связь через
// FGS/ядро, а возобновление outbox — вернуть неотправленные конверты без потерь
// и без дублей доставки.
class SurvivalEventResumeTest {

    // Убийство процесса ОС: START_STICKY поднимает FGS, его план стартует ядро;
    // журнал возвращает pending/sending записи, sent не возвращается (дубля нет),
    // recoverInterrupted снимает SENDING в PENDING (потери нет).
    @Test
    fun processKillRestoresOutboxWithoutLossOrDuplication() {
        val file = journalFile()
        val before = DurableOutboxStorage(freshRepo(), file)
        val rawPending = envelopeRaw(seq = 1)
        val rawSending = envelopeRaw(seq = 2)
        val rawSent = envelopeRaw(seq = 3)
        before.enqueueOutbox(ROOM, rawPending, 1000L)
        val sendingId = before.enqueueOutbox(ROOM, rawSending, 1000L)
        before.updateOutboxState(sendingId, OutboxState.SENDING, 1100L)
        val sentId = before.enqueueOutbox(ROOM, rawSent, 1000L)
        before.updateOutboxState(sentId, OutboxState.SENT, 1200L)

        val plan = recoveryPlan(SurvivalEvent.PROCESS_KILL)
        assertTrue(RecoveryStep.START_CORE in plan)
        assertTrue(RecoveryStep.RECOVER_INTERRUPTED_OUTBOX in plan)
        assertTrue(RecoveryStep.DRAIN_PENDING_OUTBOX in plan)

        // «Смерть процесса»: новое хранилище над тем же файлом journals.
        val restored = DurableOutboxStorage(freshRepo(), file)
        assertEquals(
            1,
            restored.outboxByState(OutboxState.PENDING).size,
            "pending обязан вернуться из журнала (потеря запрещена)"
        )
        assertEquals(
            1,
            restored.outboxByState(OutboxState.SENDING).size,
            "sending обязан вернуться из журнала (потеря запрещена)"
        )
        assertTrue(
            restored.outboxByState(OutboxState.SENT).isEmpty(),
            "sent терминальный: из журнала не возвращается, повторной отправки нет (дубль запрещён)"
        )

        val drainer = OutboxDrainer(restored, CountingTransport())
        assertEquals(1, drainer.recoverInterrupted(2000L), "sending -> pending на рестарте")
        assertTrue(restored.outboxByState(OutboxState.SENDING).isEmpty())
        assertEquals(2, restored.outboxByState(OutboxState.PENDING).size)
    }

    // Перезагрузка устройства: boot-receiver поднимает FGS и watchdog напрямую и
    // стартует ядро; outbox восстанавливается из того же журнала без потерь/дублей.
    @Test
    fun deviceRebootRestoresOutboxWithoutLossOrDuplication() {
        val file = journalFile()
        val before = DurableOutboxStorage(freshRepo(), file)
        before.enqueueOutbox(ROOM, envelopeRaw(seq = 7), 1000L)
        val sendingId = before.enqueueOutbox(ROOM, envelopeRaw(seq = 8), 1000L)
        before.updateOutboxState(sendingId, OutboxState.SENDING, 1100L)
        val sentId = before.enqueueOutbox(ROOM, envelopeRaw(seq = 9), 1000L)
        before.updateOutboxState(sentId, OutboxState.SENT, 1200L)

        val plan = recoveryPlan(SurvivalEvent.DEVICE_REBOOT)
        assertTrue(RecoveryStep.START_FOREGROUND_SERVICE in plan)
        assertTrue(RecoveryStep.SCHEDULE_WATCHDOG in plan)
        assertTrue(RecoveryStep.START_CORE in plan)
        assertTrue(RecoveryStep.RECOVER_INTERRUPTED_OUTBOX in plan)
        assertTrue(RecoveryStep.DRAIN_PENDING_OUTBOX in plan)

        val restored = DurableOutboxStorage(freshRepo(), file)
        assertEquals(1, restored.outboxByState(OutboxState.PENDING).size)
        assertEquals(1, restored.outboxByState(OutboxState.SENDING).size)
        assertTrue(restored.outboxByState(OutboxState.SENT).isEmpty())

        val drainer = OutboxDrainer(restored, CountingTransport())
        assertEquals(1, drainer.recoverInterrupted(2000L))
        assertEquals(2, restored.outboxByState(OutboxState.PENDING).size)
    }

    // Возврат соединения без смерти процесса: failed по потолку попыток явно
    // возвращается в очередь (F-z101), дренаж доставляет один раз — после ack запись
    // sent и повторно не уходит (дубля нет, потеря исключена requeue'ом).
    @Test
    fun connectionReturnRequeuesFailedAndDrainsOnceWithoutDuplication() {
        val plan = recoveryPlan(SurvivalEvent.CONNECTION_RETURN)
        assertEquals(
            listOf(RecoveryStep.REQUEUE_FAILED_OUTBOX, RecoveryStep.DRAIN_PENDING_OUTBOX),
            plan
        )

        val storage = DurableOutboxStorage(freshRepo(), journalFile())
        val raw = envelopeRaw(seq = 11)
        val id = storage.enqueueOutbox(ROOM, raw, 1000L)
        repeat(OutboxBackoff.MAX_ATTEMPTS) { storage.bumpOutboxAttempts(id, 1100L) }
        storage.updateOutboxState(id, OutboxState.FAILED, 1200L)

        val transport = CountingTransport()
        val drainer = OutboxDrainer(storage, transport)
        assertEquals(listOf(id), drainer.requeueFailed(2000L), "failed -> очередь по факту возврата связи")
        assertEquals(OutboxState.PENDING, storage.outboxEntry(id)?.state)

        val report = drainer.drainOnce(2000L)
        assertEquals(listOf(id), report.awaitingAck, "запись ушла в транспорт ровно один раз")
        assertEquals(1, transport.sentCount)
        assertEquals(OutboxState.SENDING, storage.outboxEntry(id)?.state)

        // Ack доставки переводит запись в терминальный sent...
        assertEquals(id, drainer.onDeliveryAck(ROOM, 11, 2100L))
        assertEquals(OutboxState.SENT, storage.outboxEntry(id)?.state)
        // ...и повторный дренаж её не трогает: дубля отправки нет.
        drainer.drainOnce(3000L)
        assertEquals(1, transport.sentCount, "sent терминальный — повторной отправки нет")
    }

    private fun freshRepo(): InMemoryStorageRepository =
        InMemoryStorageRepository().also { it.open() }

    private fun journalFile(): File =
        File.createTempFile("outbox-journal", ".tsv").also { it.deleteOnExit() }

    // Валидный конверт: структурно разбирается, значит у записи стабильная
    // личность (author_key, seq) и повтор после рестарта безопасен (без дубля на приёме).
    private fun envelopeRaw(seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = 0x01,
            roomId = RoomOpsCodec.hexToBytes(ROOM),
            authorKey = ByteArray(32) { 0x22 },
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 1000L,
            payload = "text".toByteArray(),
            signature = ByteArray(64)
        )
    )

    // Транспорт-заглушка со счётчиком отправок: дубль доставки виден по счётчику.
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

    companion object {
        private val ROOM = "11".repeat(32)
    }
}
