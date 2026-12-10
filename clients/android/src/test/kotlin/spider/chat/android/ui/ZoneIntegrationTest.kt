package spider.chat.android.ui

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableSfBlobJournal
import spider.chat.android.data.SfClientCoordinator
import spider.chat.android.data.StorageFactory
import spider.chat.domain.BanOp
import spider.chat.domain.CallSessionState
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEvent
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.JoinOp
import spider.chat.domain.MessageDelivery
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.TransportRepository
import spider.chat.ui.RecordedVoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// Финальный интеграционный аудит зоны A4: сквозной прогон RoomController на
// НАСТОЯЩЕМ durable SqliteStorageRepository через шов StorageFactory —
// outbox/SF, уведомления, standby-пин, история после reopen взаимодействуют
// корректно вместе, а не по отдельности.
class ZoneIntegrationTest {

    private val room = "11".repeat(32)
    private val peerAuthor = ByteArray(32) { 0x33 }
    private val peerAuthorHex = RoomOpsCodec.bytesToHex(peerAuthor)
    private val holderHex = "aa".repeat(32)
    private val sessionId = ByteArray(32) { 0x42 }

    private fun tempDb(): File {
        val dir = kotlin.io.path.createTempDirectory(prefix = "zone-it").toFile()
        dir.deleteOnExit()
        return File(dir, "spider-chat.db")
    }

    private fun openRepo(db: File) =
        StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))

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
                version = Envelope.VERSION, type = type,
                roomId = RoomOpsCodec.hexToBytes(room), authorKey = author, seq = seq,
                prevHash = ByteArray(32), timestampMs = 2000L, payload = payload,
                signature = ByteArray(64)
            )
        )

    private fun appendPeerJoin(repo: spider.chat.domain.StorageRepository) {
        repo.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = peerAuthorHex, seq = 0, version = Envelope.VERSION,
                typeCode = EnvelopeType.JOIN.code, roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)), timestampMs = 1000L,
                payloadBytes = RoomOpsCodec.encodeJoin(JoinOp(peerAuthorHex)),
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = envelopeRaw(EnvelopeType.JOIN.code, RoomOpsCodec.encodeJoin(JoinOp(peerAuthorHex)), peerAuthor, 0)
            )
        )
    }

    // Сквозной сценарий на durable-репозитории: сообщение при офлайне уходит SF-блобом,
    // ack доставляет + уведомляет, reopen сохраняет историю и терминальный sent,
    // входящий звонок пинит standby и уведомляет, входящее сообщение уведомляет,
    // модерация на себя уведомляет, голосовое сохраняется в durable-хранилище.
    @Test
    fun fullScenarioOnDurableRepository() {
        val db = tempDb()
        val seenFile = File(db.parentFile, "sf-seen.txt")
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        gateway.sealResult = DomainResult.Success(blob(nowMs))
        val incoming = mutableListOf<String>()
        val uiEvents = mutableListOf<Pair<String, String>>()

        val repo = openRepo(db)
        appendPeerJoin(repo)
        val transport = SwitchableTransport()
        val controller = RoomController(
            repo, transport, gateway, { _, _ -> },
            sfBlobJournal = DurableSfBlobJournal(seenFile),
            incomingNotifier = { _, _, t -> incoming.add(t) },
            uiNotifier = { t, x -> uiEvents.add(t to x) }
        )
        controller.sfCoordinator.onPeerConnected(holderHex)
        controller.sfCoordinator.registerRecipient(peerAuthorHex, "99".repeat(32))

        // 1. Офлайн: сообщение уходит SF-блобом, статус «ждёт».
        controller.send(room, "интеграция")
        val entry = repo.outboxByState(OutboxState.PENDING).single()
        val report = controller.resendPendingOutbox(entry.createdAtMs + 1000)
        assertEquals(1, report.storeForward.size)
        assertEquals(1, gateway.sealCalls.size, "блоб запечатан на durable-репозитории")
        assertEquals(1, gateway.pushCalls.size)
        assertTrue(controller.messages(room).single { it.outgoing }.delivery is MessageDelivery.Sent)

        // 2. Маршрут появился, ack доставил — уведомление о доставке после офлайна.
        transport.routeAvailable = true
        repo.updateOutboxState(entry.id, OutboxState.SENDING, entry.createdAtMs + 2000)
        controller.onDeliveryAck(CoreEventRecord.DeliveryAckReceived(RoomOpsCodec.hexToBytes(room), 0L))
        assertTrue(uiEvents.any { it.first == SF_DELIVERED_TITLE }, "уведомление о доставке после офлайна")
        assertEquals(OutboxState.SENT, repo.outboxByState(OutboxState.SENT).single().state)

        // 3. Входящий звонок: пин standby + уведомление; входящее сообщение: уведомление.
        controller.onCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(sessionId, CallSessionState.RINGING.code, listOf(peerAuthorHex), 1L)
        )
        assertTrue(uiEvents.any { it.first == "Входящий звонок" }, "уведомление о входящем звонке")
        assertTrue(controller.callActive, "звонок запинил standby")
        gateway.sfOpenResult = DomainResult.Success(
            envelopeRaw(EnvelopeType.MESSAGE.code, "привет".toByteArray(), peerAuthor, 5L)
        )
        assertTrue(controller.handleSfBlob(peerAuthorHex, blob(nowMs), nowMs))
        assertEquals(listOf("привет"), incoming, "входящее сообщение уведомило")

        // 4. Модерация на себя: уведомление.
        val selfHex = controller.authorKeyHex
        gateway.sfOpenResult = DomainResult.Success(
            envelopeRaw(EnvelopeType.BAN.code, RoomOpsCodec.encodeBan(BanOp(selfHex, null, "x")), peerAuthor, 6L)
        )
        assertTrue(controller.handleSfBlob(peerAuthorHex, blob(nowMs + 1), nowMs + 1))
        assertTrue(uiEvents.any { it.first == "Модерация" }, "модерация на себя уведомила")

        // 5. Голосовое на durable-хранилище: save + load.
        val audioFile = File(db.parentFile, "v.m4a")
        audioFile.writeBytes(ByteArray(512) { 0x0A })
        val saved = controller.saveVoiceMessage(
            spider.chat.ui.VoiceMessage(
                id = "voice-1", roomIdHex = room, path = audioFile.absolutePath,
                durationMs = 1000L, sizeBytes = 512L, timestampMs = nowMs
            )
        )
        assertNotNull(saved)
        assertEquals(1, controller.voiceMessages(room).size, "голосовое в durable media_chunks")

        // 6. «Смерть процесса» + reopen: история, sent, журнал блобов — на месте.
        val repo2 = openRepo(db)
        // join + своё сообщение + входящее сообщение + ban — все пережили reopen.
        assertEquals(4, repo2.envelopesOfRoom(room).size, "история пережила reopen")
        assertEquals(1, repo2.outboxByState(OutboxState.SENT).size, "sent пережил reopen")
        assertTrue(repo2.outboxByState(OutboxState.PENDING).isEmpty())
        val coordinator2 = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
        assertTrue(
            coordinator2.onBlobReceived(peerAuthorHex, blob(nowMs), nowMs + 2) == null,
            "обработанный блоб не применяется повторно после reopen"
        )
        assertEquals(2, gateway.openCalls.size, "два разных блоба открыты ровно по разу")
        // Голосовое перечитывается после reopen.
        val repo3 = openRepo(db)
        val controller3 = RoomController(repo3, logDebug = { _, _ -> })
        assertEquals(1, controller3.voiceMessages(room).size, "голосовое пережило reopen")
    }

    private class SwitchableTransport : TransportRepository {
        var routeAvailable = false
        var sentCount = 0
            private set

        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_it"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> {
            if (!routeAvailable) return DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))
            sentCount++
            return DomainResult.Success(Unit)
        }

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
    }
}
