package spider.chat.android.ui

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableSfBlobJournal
import spider.chat.android.data.StorageFactory
import spider.chat.domain.CallSessionState
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.JoinOp
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.StoreForwardPolicy
import java.io.File

// Финальный интеграционный аудит зоны A4 на текущем HEAD: матрица «фича × durable
// storage» — все пути, landed сегодня, работают вместе на НАСТОЯЩЕМ
// SqliteStorageRepository через шов StorageFactory, и каждый fires по триггеру.
class ZoneFinalAuditTest {

    private val room = "11".repeat(32)
    private val peer = "33".repeat(32)
    private val peerBytes = RoomOpsCodec.hexToBytes(peer)
    private val holderHex = "aa".repeat(32)

    private fun tempDb(): File {
        val dir = kotlin.io.path.createTempDirectory(prefix = "final-audit").toFile()
        dir.deleteOnExit()
        return File(dir, "spider-chat.db")
    }

    private fun openRepo(db: File) =
        StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))

    private fun blob(createdAtMs: Long): ByteArray {
        val h = ByteArray(StoreForwardPolicy.HEADER_LEN)
        h[0] = StoreForwardPolicy.SF_BLOB_VERSION.toByte()
        ByteArray(32) { 0x77 }.copyInto(h, 1)
        fun put64(at: Int, v: Long) = (0..7).forEach { h[at + it] = (v shr (8 * it)).toByte() }
        put64(33, createdAtMs)
        put64(41, StoreForwardPolicy.DEFAULT_SF_TTL_MS)
        put64(49, 1)
        put64(59, 42)
        h[67] = 8
        return h + ByteArray(8) { 1 }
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

    private class NoRouteTransport : spider.chat.domain.TransportRepository {
        override fun openChannel(roomId: ByteArray): DomainResult<spider.chat.domain.ChannelHandle> =
            DomainResult.Success(spider.chat.domain.ChannelHandle("ch_nr"))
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

    // Матрица на durable-репозитории: e2e-маркеры + уведомления + SF + эпохи + reopen.
    @Test
    fun allPathsFireTogetherOnDurableRepository() {
        val db = tempDb()
        val seenFile = File(db.parentFile, "sf-seen.txt")
        val logs = mutableListOf<String>()
        val incoming = mutableListOf<String>()
        val uiEvents = mutableListOf<Pair<String, String>>()
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        gateway.sealResult = DomainResult.Success(blob(nowMs))

        val repo = openRepo(db)
        repo.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = peer, seq = 0, version = Envelope.VERSION,
                typeCode = EnvelopeType.JOIN.code, roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)), timestampMs = 1000L,
                payloadBytes = RoomOpsCodec.encodeJoin(JoinOp(peer)),
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = envelopeRaw(EnvelopeType.JOIN.code, RoomOpsCodec.encodeJoin(JoinOp(peer)), peerBytes, 0)
            )
        )
        val controller = RoomController(
            repo, NoRouteTransport(), gateway,
            logDebug = { _, m -> logs.add(m) },
            sfBlobJournal = DurableSfBlobJournal(seenFile),
            incomingNotifier = { _, _, t -> incoming.add(t) },
            uiNotifier = { t, x -> uiEvents.add(t to x) }
        )
        controller.sfCoordinator.onPeerConnected(holderHex)
        controller.sfCoordinator.registerRecipient(peer, "99".repeat(32))

        // e2e-маркеры на durable: room joined + deliver/outbox.
        assertTrue(controller.joinRoom(room))
        controller.send(room, "final audit")
        assertTrue(logs.any { it.contains("room joined $room") }, "маркер room joined на durable")
        assertTrue(logs.any { it.contains("deliver: room=") && it.contains("outbox=") }, "маркер deliver/outbox на durable")

        // SF: запись ушла блобом, ack уведомил.
        val entry = repo.outboxByState(OutboxState.PENDING).single()
        assertEquals(1, controller.resendPendingOutbox(entry.createdAtMs + 1000).storeForward.size)
        assertEquals(1, gateway.sealCalls.size)
        repo.updateOutboxState(entry.id, OutboxState.SENDING, entry.createdAtMs + 2000)
        controller.onDeliveryAck(CoreEventRecord.DeliveryAckReceived(RoomOpsCodec.hexToBytes(room), 0L))
        assertTrue(uiEvents.any { it.first == SF_DELIVERED_TITLE }, "уведомление о доставке после офлайна на durable")

        // Уведомления: входящее сообщение + входящий звонок.
        gateway.sfOpenResult = DomainResult.Success(
            envelopeRaw(EnvelopeType.MESSAGE.code, "hi".toByteArray(), peerBytes, 5L)
        )
        assertTrue(controller.handleSfBlob(peer, blob(nowMs), nowMs))
        assertEquals(listOf("hi"), incoming, "уведомление о входящем на durable")
        controller.onCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(ByteArray(32) { 0x42 }, CallSessionState.RINGING.code, listOf(peer), 1L)
        )
        assertTrue(uiEvents.any { it.first == "Входящий звонок" }, "уведомление о звонке на durable")
        assertTrue(controller.callActive)

        // Эпохи: view из shared-модели на durable-репозитории.
        val epochView = controller.groupEpochView(room)
        assertEquals(0uL, epochView.canonicalGen)
        assertTrue(epochView.members.contains(peer), "членство из durable-логa")

        // Reopen: всё на месте, дублей нет.
        val repo2 = openRepo(db)
        assertEquals(3, repo2.envelopesOfRoom(room).size, "история после reopen (join + своё + входящее)")
        assertEquals(1, repo2.outboxByState(OutboxState.SENT).size, "sent после reopen")
        assertTrue(repo2.outboxByState(OutboxState.PENDING).isEmpty())
        val controller2 = RoomController(repo2, logDebug = { _, _ -> })
        assertEquals(epochView.members, controller2.groupEpochView(room).members, "эпохи пережили reopen")
    }
}
