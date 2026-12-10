package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEvent
import spider.chat.domain.CoreGateway
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.OutboxDrainer
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.SfBlobRecord
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// Гейты Ф6 «Android survives OS pressure»: SF-передача возобновляется после
// убийства процесса ОС на середине (частичное состояние — durable-журнал
// обработанных блобов — переживает смерть; после рестарта у держателя
// перезапрашиваются блобы и применяются только недостающие) и после перезагрузки
// устройства; запись outbox переживает оба события и не дублируется после resume.
class SfResumeAfterKillTest {

    private val holderHex = "aa".repeat(32)
    private val sender = ByteArray(32) { 0x55 }
    private val senderHex = RoomOpsCodec.bytesToHex(sender)
    private val room = "11".repeat(32)

    // Валидный блоб v1 (difficulty=0 — антиспам проходит всегда); payload разный,
    // чтобы блобы различались по хешу.
    private fun blob(marker: Byte, payloadLen: Int = 8): ByteArray {
        val header = ByteArray(StoreForwardPolicy.HEADER_LEN)
        header[0] = StoreForwardPolicy.SF_BLOB_VERSION.toByte()
        ByteArray(32) { 0x77 }.copyInto(header, 1)
        fun put64(at: Int, v: Long) = (0..7).forEach { header[at + it] = (v shr (8 * it)).toByte() }
        fun put16(at: Int, v: Int) {
            header[at] = (v and 0xFF).toByte()
            header[at + 1] = ((v shr 8) and 0xFF).toByte()
        }
        put64(33, 1000)
        put64(41, 60_000)
        put64(49, 1)
        put16(57, 0)
        put64(59, 42)
        header[67] = (payloadLen and 0xFF).toByte()
        header[68] = ((payloadLen shr 8) and 0xFF).toByte()
        header[69] = ((payloadLen shr 16) and 0xFF).toByte()
        header[70] = ((payloadLen shr 24) and 0xFF).toByte()
        return header + ByteArray(payloadLen) { marker }
    }

    // Шлюз с очередью блобов: next_sf_blob отдаёт следующий блоб из очереди
    // (держатель держит все и шлёт их снова после повторного запроса).
    private class QueueGateway(delegate: FakeCoreGateway) : CoreGateway by delegate {
        val fake = delegate
        val queue = ArrayDeque<SfBlobRecord>()
        val openedBlobs = mutableListOf<ByteArray>()

        override fun sfNextBlob(timeoutMs: Int): SfBlobRecord? = queue.removeFirstOrNull()

        override fun sfOpenBlob(senderKey: ByteArray, blob: ByteArray): DomainResult<ByteArray> {
            openedBlobs.add(blob)
            return DomainResult.Success(blob)
        }

        fun requestCalls(): List<String> =
            fake.requestCalls.map { RoomOpsCodec.bytesToHex(it) }
    }

    private fun tempFile(prefix: String): File =
        File.createTempFile(prefix, ".txt").also { it.deleteOnExit() }

    private fun freshRepo(): InMemoryStorageRepository =
        InMemoryStorageRepository().also { it.open() }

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

    // Гейт Ф6: процесс убит на середине SF-передачи (2 из 3 блобов уже открыты и
    // применены). После рестарта у持ателя перезапрошены блобы; держатель шлёт все
    // три, но применяется только недостающий — по durable-журналу обработанные до
    // смерти блобы отклоняются до открытия. Передача завершается без дублей.
    @Test
    fun sfTransferResumesAfterProcessKillMidTransfer() {
        val gateway = QueueGateway(FakeCoreGateway())
        val journalFile = tempFile("sf-seen-kill")

        val b1 = blob(0x01)
        val b2 = blob(0x02)
        val b3 = blob(0x03)

        // До смерти процесса: приняты и открыты 2 блоба из 3 (третий ещё у держателя).
        val before = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(journalFile))
            .apply { registerRecipient("77".repeat(32), "99".repeat(32)) }
        before.onPeerConnected(holderHex)
        gateway.queue += SfBlobRecord(sender, b1)
        gateway.queue += SfBlobRecord(sender, b2)
        assertNotNull(before.nextBlob(100))
        assertNotNull(before.onBlobReceived(senderHex, b1, 2000L))
        assertNotNull(before.onBlobReceived(senderHex, b2, 2000L))
        assertEquals(2, gateway.openedBlobs.size)
        assertEquals(2, DurableSfBlobJournal(journalFile).seenCount(),
            "частичное состояние (2 обработанных блоба) записано в журнал до смерти")

        // «Смерть процесса»: новый координатор, журнал перечитан из того же файла.
        val after = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(journalFile))
            .apply { registerRecipient("77".repeat(32), "99".repeat(32)) }
        after.resumeAfterProcessDeath(listOf(holderHex))
        assertEquals(listOf(holderHex, holderHex), gateway.requestCalls(),
            "после рестарта у持ателя снова запрошены свои блобы")

        // Держатель шлёт все три блоба повторно; принимаем все три.
        gateway.queue += SfBlobRecord(sender, b1)
        gateway.queue += SfBlobRecord(sender, b2)
        gateway.queue += SfBlobRecord(sender, b3)
        assertNull(after.onBlobReceived(senderHex, b1, 3000L), "уже обработанный блоб отклонён до открытия")
        assertNull(after.onBlobReceived(senderHex, b2, 3000L), "уже обработанный блоб отклонён до открытия")
        assertNotNull(after.onBlobReceived(senderHex, b3, 3000L), "недостающий блоб применён — передача завершена")

        assertEquals(3, gateway.openedBlobs.size, "open вызван ровно по числу различных блобов — без дублей")
        assertEquals(3, DurableSfBlobJournal(journalFile).seenCount())
    }

    // Гейт Ф6: перезагрузка устройства на середине SF-передачи. И outbox-журнал, и
    // журнал блобов перечитываются из файлов: недостающий блоб применяется,
    // запись outbox восстанавливается и уходит в блоб ровно один раз после рестарта.
    @Test
    fun sfTransferAndOutboxResumeAfterDeviceReboot() {
        val gateway = QueueGateway(FakeCoreGateway())
        gateway.fake.sealResult = DomainResult.Success(byteArrayOf(7, 7, 7))
        val seenFile = tempFile("sf-seen-reboot")
        val outboxFile = tempFile("outbox-reboot")

        val b1 = blob(0x11)
        val b2 = blob(0x22)

        // До ребута: 1 блоб обработан, одна запись outbox ушла в STORE_FORWARD.
        val storageBefore = DurableOutboxStorage(freshRepo(), outboxFile)
        val outboxId = storageBefore.enqueueOutbox(room, envelopeRaw(seq = 1), 1000L)
        val coordinatorBefore =
            SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
            .apply { registerRecipient("77".repeat(32), "99".repeat(32)) }
        coordinatorBefore.onPeerConnected(holderHex)
        gateway.queue += SfBlobRecord(sender, b1)
        assertNotNull(coordinatorBefore.onBlobReceived(senderHex, b1, 2000L))
        val drainerBefore = OutboxDrainer(storageBefore, NoRouteTransport()) { e ->
            coordinatorBefore.onStoreForward(e, listOf("77".repeat(32)), 2000L)
        }
        assertEquals(listOf(outboxId), drainerBefore.drainOnce(2000L).storeForward)
        assertEquals(1, gateway.fake.sealCalls.size)

        // «Перезагрузка»: новые хранилища над теми же файлами.
        val storageAfter = DurableOutboxStorage(freshRepo(), outboxFile)
        assertEquals(1, storageAfter.outboxByState(OutboxState.PENDING).size,
            "запись outbox вернулась из журнала после ребута")
        val coordinatorAfter =
            SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
            .apply { registerRecipient("77".repeat(32), "99".repeat(32)) }
        coordinatorAfter.resumeAfterProcessDeath(listOf(holderHex))
        assertEquals(2, gateway.requestCalls().size)

        // Держатель шлёт оба блоба; применяется только недостающий.
        gateway.queue += SfBlobRecord(sender, b1)
        gateway.queue += SfBlobRecord(sender, b2)
        assertNull(coordinatorAfter.onBlobReceived(senderHex, b1, 3000L))
        assertNotNull(coordinatorAfter.onBlobReceived(senderHex, b2, 3000L))
        assertEquals(2, gateway.openedBlobs.size, "после ребута открыт только недостающий блоб")

        // Outbox после ребута снова уходит в SF-блоб (дедуп в памяти сброшен —
        // это ожидаемо: новый блоб с новым nonce, запись при этом не дублируется в логе).
        val drainerAfter = OutboxDrainer(storageAfter, NoRouteTransport()) { e ->
            coordinatorAfter.onStoreForward(e, listOf("77".repeat(32)), 3000L)
        }
        assertEquals(1, drainerAfter.drainOnce(3000L).storeForward.size)
        assertEquals(2, gateway.fake.sealCalls.size)
        assertEquals(OutboxState.PENDING, storageAfter.outboxEntry(
            storageAfter.outboxByState(OutboxState.PENDING).single().id
        )?.state, "запись остаётся «ждёт», без потери и без дубля в логе")
    }

    // Гейт Ф6: запись outbox переживает и убийство процесса, и ребут, и после
    // resume доставляется ровно один раз (ack -> sent терминальный, из журнала
    // sent не возвращается — дубля отправки нет).
    @Test
    fun outboxEntrySurvivesKillAndRebootWithoutDuplication() {
        val outboxFile = tempFile("outbox-kill-reboot")
        val transport = CountingTransport()

        // Процесс 1: запись отправлена, ack получен — sent.
        val first = DurableOutboxStorage(freshRepo(), outboxFile)
        val sentId = first.enqueueOutbox(room, envelopeRaw(seq = 1), 1000L)
        val drainer1 = OutboxDrainer(first, transport)
        assertEquals(listOf(sentId), drainer1.drainOnce(2000L).awaitingAck)
        assertEquals(sentId, drainer1.onDeliveryAck(room, 1, 2100L))
        assertEquals(OutboxState.SENT, first.outboxEntry(sentId)?.state)

        // Процесс 2 (после kill): pending-запись восстановлена, sent — нет.
        val pendingId = first.enqueueOutbox(room, envelopeRaw(seq = 2), 1000L)
        val second = DurableOutboxStorage(freshRepo(), outboxFile)
        assertTrue(second.outboxByState(OutboxState.SENT).isEmpty(), "sent из журнала не возвращается")
        assertEquals(1, second.outboxByState(OutboxState.PENDING).size, "pending вернулась после kill")
        val drainer2 = OutboxDrainer(second, transport)
        val restoredId = second.outboxByState(OutboxState.PENDING).single().id
        assertEquals(listOf(restoredId), drainer2.drainOnce(3000L).awaitingAck)
        assertEquals(2, transport.sentCount, "каждая запись ушла в транспорт ровно один раз")
        assertEquals(restoredId, drainer2.onDeliveryAck(room, 2, 3100L))

        // Ребут: обе записи sent, из журнала ничего не возвращается — дубля нет.
        val third = DurableOutboxStorage(freshRepo(), outboxFile)
        assertTrue(third.outboxByState(OutboxState.PENDING).isEmpty())
        assertTrue(third.outboxByState(OutboxState.SENDING).isEmpty())
        assertTrue(third.outboxByState(OutboxState.SENT).isEmpty())
        OutboxDrainer(third, transport).drainOnce(4000L)
        assertEquals(2, transport.sentCount, "после ребута повторной отправки нет (дубль запрещён)")
    }

    private class NoRouteTransport : TransportRepository {
        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_noroute"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> =
            DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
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
