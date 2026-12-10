package spider.chat.android.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.android.data.DurableSfBlobJournal
import spider.chat.android.ui.RoomController
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEvent
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.JoinOp
import spider.chat.domain.MessageDelivery
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// Доказательства гейта Ф6 «сообщение доходит после часа офлайна адресата» ВМЕСТЕ с
// экономией батареи: для КАЖДОГО режима ожидания (ACTIVE / REDUCED_POLL / IDLE)
// сообщение, отправленное в этом режиме, доходит после прихода адресата в сеть в
// пределах бюджета (TTL 24 ч); переходы режимов не роняют in-flight SF-блоб и не
// дублируют запись outbox; самый дешёвый допустимый режим выбирается по условиям.
class StandbyDeliveryProofTest {

    private val room = "11".repeat(32)
    private val holderHex = "aa".repeat(32)
    private val peerAuthor = ByteArray(32) { 0x33 }
    private val peerAuthorHex = RoomOpsCodec.bytesToHex(peerAuthor)

    // Валидный блоб v1 (difficulty=0 — антиспам проходит всегда).
    private fun blob(marker: Byte = 0x01, createdAtMs: Long = 1000, payloadLen: Int = 8): ByteArray {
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
        header[67] = (payloadLen and 0xFF).toByte()
        header[68] = ((payloadLen shr 8) and 0xFF).toByte()
        header[69] = ((payloadLen shr 16) and 0xFF).toByte()
        header[70] = ((payloadLen shr 24) and 0xFF).toByte()
        return header + ByteArray(payloadLen) { marker }
    }

    // Принудительно выставить режим политики наблюдаемыми условиями.
    private fun forceMode(policy: StandbyPolicy, mode: StandbyMode) {
        policy.noteTraffic(0)
        when (mode) {
            StandbyMode.ACTIVE -> policy.update(screenOn = true, isCharging = false, nowMs = 1_000)
            StandbyMode.REDUCED_POLL ->
                policy.update(screenOn = false, isCharging = false, nowMs = 10 * 60_000)
            StandbyMode.IDLE ->
                policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000)
        }
        assertEquals(mode, policy.mode)
    }

    private fun peerJoinRaw(): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = EnvelopeType.JOIN.code,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = peerAuthor,
            seq = 0,
            prevHash = ByteArray(32),
            timestampMs = 1000L,
            payload = RoomOpsCodec.encodeJoin(JoinOp(peerAuthorHex)),
            signature = ByteArray(64)
        )
    )

    private fun incomingEnvelopeRaw(seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = EnvelopeType.MESSAGE.code,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = peerAuthor,
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 2000L,
            payload = "ответ".toByteArray(),
            signature = ByteArray(64)
        )
    )

    private fun appendPeerJoin(repo: InMemoryStorageRepository) {
        repo.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = peerAuthorHex,
                seq = 0,
                version = Envelope.VERSION,
                typeCode = EnvelopeType.JOIN.code,
                roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
                timestampMs = 1000L,
                payloadBytes = RoomOpsCodec.encodeJoin(JoinOp(peerAuthorHex)),
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = peerJoinRaw()
            )
        )
    }

    private fun tempFile(prefix: String): File =
        File.createTempFile(prefix, ".txt").also { it.deleteOnExit() }

    // Для каждого режима: сообщение отправлено в этом режиме при офлайн-адресате,
    // через час адресат в сети — блоб у держателя доставлен и применён, конверт в логе.
    @Test
    fun messageArrivesAfterHourOfflineInEveryStandbyMode() {
        val hourMs = 60 * 60_000L
        for (mode in StandbyMode.entries) {
            val policy = StandbyPolicy()
            forceMode(policy, mode)

            val repo = InMemoryStorageRepository().also { it.open() }
            appendPeerJoin(repo)
            val storage = DurableOutboxStorage(repo, tempFile("proof-outbox-$mode"))
            val gateway = FakeCoreGateway()
            gateway.sealResult = DomainResult.Success(byteArrayOf(0)) // временно, заменится ниже
            gateway.sfOpenResult = DomainResult.Success(incomingEnvelopeRaw(seq = 5))
            val transport = SwitchableTransport()
            val controller = RoomController(
                storage, transport, gateway, { _, _ -> },
                sfBlobJournal = DurableSfBlobJournal(tempFile("proof-seen-$mode")),
                standbyPolicy = policy
            )
            controller.sfCoordinator.onPeerConnected(holderHex)
            controller.sfCoordinator.registerRecipient(peerAuthorHex, "99".repeat(32))

            // Адресат офлайн: сообщение уходит в SF-блоб держателю, пока app в режиме mode.
            controller.send(room, "сообщение в режиме $mode")
            val entry = storage.outboxByState(OutboxState.PENDING).single()
            val createdAtMs = entry.createdAtMs
            val sealedBlob = blob(marker = (mode.ordinal + 1).toByte(), createdAtMs = createdAtMs)
            gateway.sealResult = DomainResult.Success(sealedBlob)
            val report = controller.resendPendingOutbox(createdAtMs + hourMs)
            assertEquals(1, report.storeForward.size, "режим $mode: запись ушла в SF-блоб, не в failed")
            assertEquals(1, gateway.sealCalls.size, "режим $mode: конверт запечатан")
            assertEquals(1, gateway.pushCalls.size, "режим $mode: блоб у держателя")
            assertEquals(mode, policy.mode, "режим не сменился при отправке")
            val delivery = controller.messages(room).single { it.outgoing }.delivery
            assertTrue(delivery is MessageDelivery.Sent, "режим $mode: статус «ждёт»")

            // Адресат пришёл в сеть через час: у держателя запрошены блобы, блоб
            // применён, входящий конверт — в логе комнаты (доставка состоялась).
            assertTrue(
                !StoreForwardPolicy.isExpired(createdAtMs, StoreForwardPolicy.DEFAULT_SF_TTL_MS, createdAtMs + hourMs),
                "режим $mode: час офлайна в пределах бюджета TTL"
            )
            assertTrue(
                controller.handleSfBlob(holderHex, sealedBlob, createdAtMs + hourMs),
                "режим $mode: блоб от держателя открыт и применён"
            )
            assertNotNull(
                repo.envelope(peerAuthorHex, 5),
                "режим $mode: сообщение дошло после часа офлайна адресата"
            )
            assertEquals(1, gateway.openCalls.size)
        }
    }

    // Переход ACTIVE -> IDLE на середине: in-flight SF-блоб применяется один раз
    // (дедуп по журналу), запись outbox не дублируется в новый блоб и не теряется.
    @Test
    fun modeTransitionKeepsInflightBlobAndOutboxEntry() {
        val policy = StandbyPolicy()
        forceMode(policy, StandbyMode.ACTIVE)

        val repo = InMemoryStorageRepository().also { it.open() }
        appendPeerJoin(repo)
        val storage = DurableOutboxStorage(repo, tempFile("trans-outbox"))
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(0)) // временно, заменится ниже
        gateway.sfOpenResult = DomainResult.Success(incomingEnvelopeRaw(seq = 7))
        val controller = RoomController(
            storage, NoRouteTransport(), gateway, { _, _ -> },
            sfBlobJournal = DurableSfBlobJournal(tempFile("trans-seen")),
            standbyPolicy = policy
        )
        controller.sfCoordinator.onPeerConnected(holderHex)
            controller.sfCoordinator.registerRecipient(peerAuthorHex, "99".repeat(32))

        controller.send(room, "in-flight")
        val entry = storage.outboxByState(OutboxState.PENDING).single()
        val sealedBlob = blob(0x09, createdAtMs = entry.createdAtMs)
        gateway.sealResult = DomainResult.Success(sealedBlob)
        controller.resendPendingOutbox(entry.createdAtMs + 1_000)
        assertEquals(1, gateway.sealCalls.size, "блоб запечатан один раз в ACTIVE")

        // Переход в IDLE на середине доставки.
        policy.noteTraffic(0)
        policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000)
        assertEquals(StandbyMode.IDLE, policy.mode)

        // Повторный дренаж в IDLE: запись не дублируется новым блобом и не теряется.
        val report = controller.resendPendingOutbox(entry.createdAtMs + 61_000)
        assertEquals(1, report.storeForward.size)
        assertEquals(1, gateway.sealCalls.size, "дедуп по outbox id: блоб не перепечатывается при смене режима")
        assertEquals(OutboxState.PENDING, storage.outboxEntry(entry.id)?.state, "запись не потеряна")

        // In-flight блоб: применён в новом режиме; повторная доставка того же блоба
        // после перехода — дедуп, конверт в логе ровно один раз.
        assertTrue(controller.handleSfBlob(holderHex, sealedBlob, entry.createdAtMs + 62_000))
        assertTrue(!controller.handleSfBlob(holderHex, sealedBlob, entry.createdAtMs + 63_000))
        assertEquals(1, gateway.openCalls.size, "блоб открыт ровно один раз после перехода режима")
        assertNotNull(repo.envelope(peerAuthorHex, 7))
    }

    // Самый дешёвый допустимый режим выбирается по условиям — батарея не тратится
    // на ACTIVE, когда условия позволяют IDLE.
    @Test
    fun cheapestAllowedModeIsChosen() {
        val policy = StandbyPolicy()
        // Экран выключен, зарядки нет, трафика не было 2 часа — доступен IDLE.
        policy.noteTraffic(0)
        assertEquals(
            StandbyMode.IDLE,
            policy.update(screenOn = false, isCharging = false, nowMs = 2 * 60 * 60_000),
            "2 часа без трафика — самый дешёвый режим IDLE, не ACTIVE"
        )
        // Трафик 10 минут назад — можно только REDUCED_POLL, ACTIVE был бы расточительством.
        policy.noteTraffic(0)
        assertEquals(
            StandbyMode.REDUCED_POLL,
            policy.update(screenOn = false, isCharging = false, nowMs = 10 * 60_000),
            "трафик 10 минут назад — REDUCED_POLL, не ACTIVE"
        )
        // Трафик минуту назад — ACTIVE.
        policy.noteTraffic(0)
        assertEquals(
            StandbyMode.ACTIVE,
            policy.update(screenOn = false, isCharging = false, nowMs = 60_000),
            "свежий трафик — ACTIVE"
        )
        // Зарядка — ACTIVE даже с выключенным экраном и старым трафиком.
        policy.noteTraffic(0)
        assertEquals(
            StandbyMode.ACTIVE,
            policy.update(screenOn = false, isCharging = true, nowMs = 10_000_000)
        )
    }

    private class SwitchableTransport : TransportRepository {
        var routeAvailable = false
        var sentCount = 0
            private set

        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_switch"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> {
            if (!routeAvailable) return DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))
            sentCount++
            return DomainResult.Success(Unit)
        }

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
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
}
