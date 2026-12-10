package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.android.data.DurableSfBlobJournal
import spider.chat.domain.CallSessionState
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.MuteOp
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.BanOp
import java.io.File

// Аудит путей уведомлений зоны A4: каждый путь fires по своему триггеру и НЕ fires
// по чужим событиям. Пути: входящее сообщение, входящий звонок, доставка после
// офлайн-периода (SF), модерация на себя.
class NotificationPathsTest {

    private val room = "11".repeat(32)
    private val peerAuthor = ByteArray(32) { 0x33 }
    private val peerAuthorHex = RoomOpsCodec.bytesToHex(peerAuthor)
    private val sessionId = ByteArray(32) { 0x42 }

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

    private fun envelopeRaw(type: Int, payload: ByteArray, author: ByteArray, seq: Long): ByteArray =
        Envelope.encode(
            Envelope(
                version = Envelope.VERSION,
                type = type,
                roomId = RoomOpsCodec.hexToBytes(room),
                authorKey = author,
                seq = seq,
                prevHash = ByteArray(32),
                timestampMs = 2000L,
                payload = payload,
                signature = ByteArray(64)
            )
        )

    private fun tempFile(prefix: String): File =
        File.createTempFile(prefix, ".tsv").also { it.deleteOnExit() }

    private fun controller(
        incoming: MutableList<String>,
        ui: MutableList<Pair<String, String>>,
        gateway: FakeCoreGateway = FakeCoreGateway()
    ): RoomController {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempFile("np-outbox"))
        return RoomController(
            storage,
            spider.chat.domain.FakeTransportRepository(),
            gateway,
            { _, _ -> },
            incomingNotifier = { _, _, t -> incoming.add(t) },
            uiNotifier = { title, text -> ui.add(title to text) }
        )
    }

    // Путь 1: входящее сообщение (в т.ч. доставленное SF-блобом после офлайна) fires,
    // чужие события (состояние звонка) — нет.
    @Test
    fun incomingMessagePathFiresOnlyForMessages() {
        val incoming = mutableListOf<String>()
        val ui = mutableListOf<Pair<String, String>>()
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        gateway.sfOpenResult = DomainResult.Success(
            envelopeRaw(EnvelopeType.MESSAGE.code, "офлайн-доставка".toByteArray(), peerAuthor, 5L)
        )
        val controller = controller(incoming, ui, gateway)

        assertTrue(controller.handleSfBlob(peerAuthorHex, blob(nowMs), nowMs))
        assertEquals(listOf("офлайн-доставка"), incoming, "SF-доставленное сообщение уведомило")

        // Событие звонка не порождает уведомления о сообщении.
        controller.onCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(sessionId, CallSessionState.ACTIVE.code, emptyList(), 1L)
        )
        assertEquals(1, incoming.size, "звонок не трогает уведомления о сообщениях")
    }

    // Путь 2: входящий звонок fires на RINGING и только на нём.
    @Test
    fun incomingCallPathFiresOnlyOnRinging() {
        assertEquals("Входящий звонок", callNotificationTitle(CallSessionState.RINGING))
        for (state in CallSessionState.entries) {
            if (state != CallSessionState.RINGING) assertNull(callNotificationTitle(state))
        }

        val incoming = mutableListOf<String>()
        val ui = mutableListOf<Pair<String, String>>()
        val controller = controller(incoming, ui)
        controller.onCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(sessionId, CallSessionState.RINGING.code, listOf(peerAuthorHex), 1L)
        )
        assertEquals(1, ui.size, "RINGING уведомил")
        assertEquals("Входящий звонок", ui.single().first)
        // ACTIVE/ENDED после — не дублируют уведомление.
        controller.onCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(sessionId, CallSessionState.ACTIVE.code, listOf(peerAuthorHex), 2L)
        )
        controller.onCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(sessionId, CallSessionState.ENDED.code, emptyList(), 3L)
        )
        assertEquals(1, ui.size, "остальные состояния звонка не уведомляют повторно")
        assertTrue(incoming.isEmpty())
    }

    // Путь 3: доставка после офлайн-периода — ack по записи, ушедшей SF-блобом.
    @Test
    fun sfDeliveryCompletedPathFiresOnAckOfStoreForwardEntry() {
        val incoming = mutableListOf<String>()
        val ui = mutableListOf<Pair<String, String>>()
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val repo = InMemoryStorageRepository().also { it.open() }
        // Участник комнаты — адресат блоба.
        repo.appendEnvelope(
            spider.chat.domain.StoredEnvelope(
                authorKeyHex = peerAuthorHex, seq = 0, version = Envelope.VERSION,
                typeCode = EnvelopeType.JOIN.code, roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)), timestampMs = 1000L,
                payloadBytes = RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(peerAuthorHex)),
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = envelopeRaw(EnvelopeType.JOIN.code, RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(peerAuthorHex)), peerAuthor, 0)
            )
        )
        val storage = DurableOutboxStorage(repo, tempFile("np-outbox2"))
        val controller = RoomController(
            storage,
            NoRouteTransport(),
            gateway,
            { _, _ -> },
            incomingNotifier = { _, _, t -> incoming.add(t) },
            uiNotifier = { title, text -> ui.add(title to text) }
        )
        controller.sfCoordinator.onPeerConnected("aa".repeat(32))
        // B1: X25519-адрес адресата зарегистрирован — seal проходит, запись уходит блобом.
        controller.sfCoordinator.registerRecipient(peerAuthorHex, "99".repeat(32))

        controller.send(room, "офлайн")
        val entry = storage.outboxByState(OutboxState.PENDING).single()
        val report = controller.resendPendingOutbox(entry.createdAtMs + 1000)
        assertEquals(1, report.storeForward.size)
        assertTrue(ui.isEmpty(), "до ack уведомления о доставке нет")

        // Ack по этой записи (она ушла в SENDING после повторного дренажа с маршрутом)
        // — но storeForward-запись уведомляет при ack, если она в sfAwaitingDelivery.
        // Имитируем: запись ушла напрямую после появления маршрута — ack уведомляет,
        // т.к. она проходила через storeForward.
        storage.updateOutboxState(entry.id, OutboxState.SENDING, entry.createdAtMs + 2000)
        controller.onDeliveryAck(
            CoreEventRecord.DeliveryAckReceived(RoomOpsCodec.hexToBytes(room), 0L)
        )
        assertEquals(1, ui.size, "ack по SF-записи уведомил о доставке после офлайна")
        assertEquals(SF_DELIVERED_TITLE, ui.single().first)

        // Повторный ack (дубль) не уведомляет дважды.
        controller.onDeliveryAck(
            CoreEventRecord.DeliveryAckReceived(RoomOpsCodec.hexToBytes(room), 0L)
        )
        assertEquals(1, ui.size)
    }

    // Путь 4: модерация на себя fires, на другого участника — нет.
    @Test
    fun moderationSelfPathFiresOnlyForSelf() {
        val selfHex = RoomController.DEMO_AUTHOR_KEY_HEX
        val muteSelf = RoomOpsCodec.encodeMute(MuteOp(selfHex, 600_000L, null))
        val muteOther = RoomOpsCodec.encodeMute(MuteOp(peerAuthorHex, 600_000L, null))
        assertNotNull(moderationSelfText(EnvelopeType.MUTE.code, muteSelf, selfHex))
        assertNull(moderationSelfText(EnvelopeType.MUTE.code, muteOther, selfHex))
        val banSelf = RoomOpsCodec.encodeBan(BanOp(selfHex, null, "причина"))
        assertEquals("Вас забанили в комнате", moderationSelfText(EnvelopeType.BAN.code, banSelf, selfHex))
        assertNull(moderationSelfText(EnvelopeType.MESSAGE.code, byteArrayOf(1), selfHex))

        // Интеграция: mute на себя, пришедший конвертом (в т.ч. из SF-блоба), уведомляет.
        val incoming = mutableListOf<String>()
        val ui = mutableListOf<Pair<String, String>>()
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        gateway.sfOpenResult = DomainResult.Success(
            envelopeRaw(EnvelopeType.MUTE.code, muteSelf, peerAuthor, 7L)
        )
        val controller = controller(incoming, ui, gateway)
        assertTrue(controller.handleSfBlob(peerAuthorHex, blob(nowMs), nowMs))
        assertEquals(listOf("Модерация" to "Вас замьютили в комнате"), ui, "mute на себя уведомил")
        assertTrue(incoming.isEmpty(), "модерация — не сообщение, входящее не fires")
    }

    private class NoRouteTransport : spider.chat.domain.TransportRepository {
        override fun openChannel(roomId: ByteArray): DomainResult<spider.chat.domain.ChannelHandle> =
            DomainResult.Success(spider.chat.domain.ChannelHandle("ch_noroute"))

        override fun sendEnvelope(
            channel: spider.chat.domain.ChannelHandle,
            envelopeBytes: ByteArray
        ): DomainResult<Unit> =
            DomainResult.Error(spider.chat.domain.CoreError.Transport.NoRoute("нет маршрута"))

        override fun events(): kotlinx.coroutines.flow.Flow<spider.chat.domain.CoreEvent> =
            kotlinx.coroutines.flow.emptyFlow()

        override fun closeChannel(channel: spider.chat.domain.ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
    }
}
