package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.CoreError
import spider.chat.domain.DomainResult
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.OutboxDrainer
import spider.chat.domain.OutboxEntry
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.SfBlobRecord
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreEvent
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// Host-тесты платформенной обвязки SF-потока (линия Ф6): дренаж outbox при
// реконнекте запечатывает конверт в блоб и пушит держателям, а после убийства
// процесса ОС / перезагрузки и отправка, и приём блобов возобновляются без потерь.
class SfClientCoordinatorTest {

    private val recipient = ByteArray(32) { 0x77 }
    private val recipientHex = RoomOpsCodec.bytesToHex(recipient)
    private val holderHex = "aa".repeat(32)
    // B1: X25519-адрес адресата, регистрируемый в SfAddressBook (seal идёт на него, не на author key).
    private val recipientX25519 = ByteArray(32) { 0x99.toByte() }
    private val recipientX25519Hex = RoomOpsCodec.bytesToHex(recipientX25519)

    private fun coordinator(gateway: FakeCoreGateway): SfClientCoordinator =
        SfClientCoordinator(gateway).apply { registerRecipient(recipientHex, recipientX25519Hex) }
    private val sender = ByteArray(32) { 0x55 }
    private val senderHex = RoomOpsCodec.bytesToHex(sender)

    // Валидный блоб v1 для SfBlobReceiver: difficulty=0 — антиспам проходит всегда.
    private fun blob(createdAtMs: Long = 1000, ttlMs: Long = 60_000, payloadLen: Int = 8): ByteArray {
        val header = ByteArray(StoreForwardPolicy.HEADER_LEN)
        header[0] = StoreForwardPolicy.SF_BLOB_VERSION.toByte()
        recipient.copyInto(header, 1)
        fun put64(at: Int, v: Long) = (0..7).forEach { header[at + it] = (v shr (8 * it)).toByte() }
        fun put16(at: Int, v: Int) {
            header[at] = (v and 0xFF).toByte()
            header[at + 1] = ((v shr 8) and 0xFF).toByte()
        }
        put64(33, createdAtMs)
        put64(41, ttlMs)
        put64(49, 1) // dm_seq
        put16(57, 0) // difficulty
        put64(59, 42) // nonce
        header[67] = (payloadLen and 0xFF).toByte()
        header[68] = ((payloadLen shr 8) and 0xFF).toByte()
        header[69] = ((payloadLen shr 16) and 0xFF).toByte()
        header[70] = ((payloadLen shr 24) and 0xFF).toByte()
        return header + ByteArray(payloadLen) { 0x01 }
    }

    private fun entry(id: Long, createdAtMs: Long = 1000) = OutboxEntry(
        id = id,
        roomIdHex = "11".repeat(32),
        envelopeRaw = ByteArray(182) { 0x05 },
        state = OutboxState.PENDING,
        attempts = 0,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs
    )

    // Дренаж на реконнекте: пир-держатель в сети, запись ушла в STORE_FORWARD —
    // конверт запечатан для адресата и запушен держателю; повторный дренаж той же
    // записи блоб не дублирует (дедуп по outbox id внутри SfClientFlow).
    @Test
    fun drainOnReconnectSealsAndPushesBlobOncePerEntry() {
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val coordinator = coordinator(gateway)
        coordinator.onPeerConnected(holderHex)
        assertEquals(listOf(holderHex), gateway.requestCalls.map { RoomOpsCodec.bytesToHex(it) },
            "реконнект пира — запрос своих блобов у持ателя")

        val pushed = coordinator.onStoreForward(entry(1), listOf(recipientHex), nowMs = 2000)
        assertEquals(1, pushed)
        assertEquals(1, gateway.sealCalls.size)
        assertArrayEquals(recipientX25519, gateway.sealCalls.single().first,
            "seal вызван с X25519-адресом адресата из реестра (B1), не с author key")
        assertEquals(1, gateway.pushCalls.size)
        assertEquals(holderHex, RoomOpsCodec.bytesToHex(gateway.pushCalls.single().first))

        // Повторный дренаж (тик цикла) той же записи: блоб не уходит повторно.
        assertEquals(0, coordinator.onStoreForward(entry(1), listOf(recipientHex), nowMs = 3000))
        assertEquals(1, gateway.sealCalls.size)
        assertEquals(1, gateway.pushCalls.size)
    }

    // B1: адресат без X25519-адреса — sealEntry честно рапортует отказ: seal в ядро
    // не уходит, refusedRecipients содержит адресата, refusal = CryptoIdentityMismatch.
    @Test
    fun sealEntryReportsLoudRefusalForUnregisteredRecipient() {
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val coordinator = SfClientCoordinator(gateway) // адресат НЕ зарегистрирован
        coordinator.onPeerConnected(holderHex)

        val report = coordinator.sealEntry(entry(1), listOf(recipientHex), nowMs = 2000)
        assertEquals(0, report.pushed)
        assertEquals(listOf(recipientHex), report.refusedRecipients)
        assertTrue(report.refusal is CoreError.Crypto.IdentityMismatch, "причина отказа: ${report.refusal}")
        assertTrue(gateway.sealCalls.isEmpty(), "seal не вызван — ed25519 author key не подставляется (B1)")
        assertTrue(coordinator.lastSealRefusal is CoreError.Crypto.IdentityMismatch)
        assertTrue(!coordinator.isRecipientRegistered(recipientHex))

        // Регистрация снимает отказ: тот же entry запечатывается X25519-адресом.
        coordinator.registerRecipient(recipientHex, recipientX25519Hex)
        val ok = coordinator.sealEntry(entry(1), listOf(recipientHex), nowMs = 3000)
        assertEquals(1, ok.pushed)
        assertTrue(ok.refusedRecipients.isEmpty())
        assertEquals(1, gateway.sealCalls.size)
        assertArrayEquals(recipientX25519, gateway.sealCalls.single().first)
    }

    // Гейт Ф6 «SF-блоб возобновляется после убийства процесса ОС», приёмная часть:
    // блоб пришёл в очередь ядра, процесс убит ДО открытия — после рестарта у пира
    // на связи блоб запрашивается снова и открывается, конверт не теряется.
    @Test
    fun sfBlobReceiveResumesAfterProcessKill() {
        val gateway = FakeCoreGateway()
        val rawEnvelope = byteArrayOf(9, 8, 7)
        gateway.sfOpenResult = DomainResult.Success(rawEnvelope)
        gateway.nextBlobResult = SfBlobRecord(sender, blob())

        val before = coordinator(gateway)
        before.onPeerConnected(holderHex)
        val first = before.nextBlob(100)
        assertNotNull(first, "блоб принят из очереди ядра")
        // «Убийство процесса» до открытия: first отброшен, состояние в памяти потеряно.

        val after = coordinator(gateway)
        after.resumeAfterProcessDeath(listOf(holderHex))
        assertEquals(2, gateway.requestCalls.size,
            "после рестарта у持ателя снова запрошены свои блобы")

        val second = after.nextBlob(100)
        assertNotNull(second)
        assertEquals(senderHex, second!!.first)
        val opened = after.onBlobReceived(second.first, second.second, nowMs = 2000)
        assertArrayEquals(rawEnvelope, opened, "блоб открыт после рестарта, конверт применим")
        assertEquals(1, gateway.openCalls.size)
        assertArrayEquals(sender, gateway.openCalls.single().first)
    }

    // Гейт Ф6, отправная часть: запись, ушедшая в STORE_FORWARD и запечатанная до
    // смерти процесса, после рестарта дренажится снова — блоб перепечатывается и
    // пушится заново (дедуп в памяти процесса сброшен, журнал outbox это учитывает).
    @Test
    fun sfBlobSendResumesAfterProcessKill() {
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))

        val before = coordinator(gateway)
        before.onPeerConnected(holderHex)
        assertEquals(1, before.onStoreForward(entry(7), listOf(recipientHex), nowMs = 2000))
        assertEquals(1, gateway.sealCalls.size)

        // «Смерть процесса»: новый координатор (новый SfClientFlow) над тем же ядром.
        val after = coordinator(gateway)
        after.onPeerConnected(holderHex)
        assertEquals(1, after.onStoreForward(entry(7), listOf(recipientHex), nowMs = 3000),
            "после рестарта запись снова уходит держателям")
        assertEquals(2, gateway.sealCalls.size)
        assertEquals(2, gateway.pushCalls.size)
    }

    // Гейт Ф6 «запись outbox переживает перезагрузку» в SF-линии: pending-запись
    // восстановлена из журнала, дренаж после «ребута» снова уводит её в блоб.
    @Test
    fun outboxEntrySurvivesRebootAndReseals() {
        val file = File.createTempFile("sf-outbox-journal", ".tsv").also { it.deleteOnExit() }
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(4, 5, 6))
        val coordinator = coordinator(gateway)
        coordinator.onPeerConnected(holderHex)

        val before = DurableOutboxStorage(freshRepo(), file)
        val id = before.enqueueOutbox("11".repeat(32), entry(1).envelopeRaw, 1000L)
        val drainerBefore = OutboxDrainer(before, NoRouteTransport()) { e ->
            coordinator.onStoreForward(e, listOf(recipientHex), 2000L)
        }
        val reportBefore = drainerBefore.drainOnce(2000L)
        assertEquals(listOf(id), reportBefore.storeForward)
        assertEquals(OutboxState.PENDING, before.outboxEntry(id)?.state,
            "STORE_FORWARD в пределах срока — запись остаётся «ждёт»")
        assertEquals(1, gateway.sealCalls.size)

        // «Перезагрузка устройства»: новое хранилище над тем же файлом журнала.
        val after = DurableOutboxStorage(freshRepo(), file)
        val restored = after.outboxByState(OutboxState.PENDING)
        assertEquals(1, restored.size, "запись вернулась из журнала после ребута")
        assertTrue(after.outboxByState(OutboxState.SENT).isEmpty())

        val coordinatorAfter = coordinator(gateway)
        coordinatorAfter.onPeerConnected(holderHex)
        val drainerAfter = OutboxDrainer(after, NoRouteTransport()) { e ->
            coordinatorAfter.onStoreForward(e, listOf(recipientHex), 3000L)
        }
        val reportAfter = drainerAfter.drainOnce(3000L)
        assertEquals(1, reportAfter.storeForward.size, "после ребута запись снова в STORE_FORWARD")
        assertEquals(2, gateway.sealCalls.size, "блоб перепечатан после рестарта")
        assertEquals(2, gateway.pushCalls.size)
    }

    // Без шлюза ядра (среда без нативной библиотеки) проводка — no-op, не падает.
    @Test
    fun withoutGatewayAllCallsAreNoOp() {
        val coordinator = SfClientCoordinator(null)
        coordinator.onPeerConnected(holderHex)
        coordinator.onPeerDisconnected(holderHex)
        coordinator.resumeAfterProcessDeath(listOf(holderHex))
        assertEquals(0, coordinator.onStoreForward(entry(1), listOf(recipientHex), 2000L))
        assertNull(coordinator.onBlobReceived(senderHex, blob(), 2000L))
        assertNull(coordinator.nextBlob(100))
        assertEquals(0u, coordinator.heldLen())
    }

    private fun freshRepo(): InMemoryStorageRepository =
        InMemoryStorageRepository().also { it.open() }

    // Транспорт без маршрута: канал открывается, отправка падает NoRoute —
    // единая точка решения SfDelivery уводит запись в STORE_FORWARD.
    private class NoRouteTransport : TransportRepository {
        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_noroute"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> =
            DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
    }
}
