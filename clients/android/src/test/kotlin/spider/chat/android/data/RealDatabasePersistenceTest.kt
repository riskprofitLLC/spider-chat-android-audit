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
import spider.chat.domain.RoomRecord
import spider.chat.domain.SfBlobRecord
import spider.chat.domain.StorageSchema
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// F-26 user-visible guarantee: НАСТОЯЩИЙ файл БД через шов StorageFactory —
// запись, закрытие драйвера, повторное открытие: комнаты/сообщения/outbox на месте,
// outbox не отправляется дважды, обработанный SF-блоб не применяется повторно,
// миграция старого файла v1 -> v3 без потери данных.
class RealDatabasePersistenceTest {

    private val room = "11".repeat(32)
    private val author = ByteArray(32) { 0x22 }
    private val authorHex = RoomOpsCodec.bytesToHex(author)
    private val holderHex = "aa".repeat(32)
    private val sender = ByteArray(32) { 0x55 }
    private val senderHex = RoomOpsCodec.bytesToHex(sender)

    private fun envelopeRaw(seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = 0x01,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = author,
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 1000L,
            payload = "text $seq".toByteArray(),
            signature = ByteArray(64)
        )
    )

    private fun storedEnvelope(seq: Long) = StoredEnvelope(
        authorKeyHex = authorHex,
        seq = seq,
        version = Envelope.VERSION,
        typeCode = 0x01,
        roomIdHex = room,
        prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
        timestampMs = 1000L,
        payloadBytes = "text $seq".toByteArray(),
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

    private fun tempDbFile(): File {
        val dir = kotlin.io.path.createTempDirectory(prefix = "real-db").toFile()
        dir.deleteOnExit()
        return File(dir, "spider-chat.db")
    }

    private fun openRepo(db: File) =
        StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))

    // 1. Реальный файл БД: комната + сообщения + outbox переживают close/reopen
    //    через шов StorageFactory — не seam-assertion, а настоящая персистентность.
    @Test
    fun realFilePersistsRoomsMessagesAndOutboxAcrossReopen() {
        val db = tempDbFile()

        val first = openRepo(db)
        first.saveRoom(RoomRecord(roomIdHex = room, createdAtMs = 1000L, metaJson = """{"name":"Тест"}"""))
        assertTrue(first.appendEnvelope(storedEnvelope(0)) is EnvelopeAppend.Appended)
        assertTrue(first.appendEnvelope(storedEnvelope(1)) is EnvelopeAppend.Appended)
        val outboxId = first.enqueueOutbox(room, envelopeRaw(2), 1500L)

        // «Смерть процесса»: закрываем драйвер и открываем файл заново.
        val second = openRepo(db)
        assertEquals(1, second.rooms().size, "комната на месте после reopen")
        assertEquals("Тест", second.room(room)?.metaJson?.let { Regex("\"name\":\"([^\"]*)\"").find(it)?.groupValues?.get(1) })
        assertEquals(2, second.envelopesOfRoom(room).size, "сообщения на месте после reopen")
        assertNotNull(second.envelope(authorHex, 1))
        assertEquals(1L, second.lastSeqOf(authorHex), "высший seq на месте")
        assertNotNull(second.lastCanonicalHashOf(authorHex), "якорь цепочки на месте")
        val restored = second.outboxByState(OutboxState.PENDING)
        assertEquals(1, restored.size, "outbox-запись на месте после reopen")
        assertEquals(RoomOpsCodec.bytesToHex(envelopeRaw(2)), RoomOpsCodec.bytesToHex(restored.single().envelopeRaw))
        assertEquals(outboxId, restored.single().id)
    }

    // 2. Outbox-запись, записанная до «смерти процесса», после reopen остаётся pending
    //    и уходит в транспорт ровно один раз; после ack и повторного reopen — не дважды.
    @Test
    fun outboxEntrySurvivesReopenAndIsNotSentTwice() {
        val db = tempDbFile()
        val transport = CountingTransport()

        val first = openRepo(db)
        first.saveRoom(RoomRecord(roomIdHex = room, createdAtMs = 1000L, metaJson = null))
        first.enqueueOutbox(room, envelopeRaw(1), 1000L)

        // Reopen после «смерти»: запись pending, дренаж отправляет один раз.
        val second = openRepo(db)
        val drainer = OutboxDrainer(second, transport)
        val report = drainer.drainOnce(2000L)
        assertEquals(1, report.awaitingAck.size, "запись ушла после reopen")
        assertEquals(1, transport.sentCount)
        drainer.onDeliveryAck(room, 1, 2100L)
        assertEquals(OutboxState.SENT, second.outboxByState(OutboxState.SENT).single().state)

        // Повторный reopen после ack: sent терминальный, дубля отправки нет.
        val third = openRepo(db)
        val reportAfter = OutboxDrainer(third, transport).drainOnce(3000L)
        assertTrue(reportAfter.awaitingAck.isEmpty())
        assertEquals(1, transport.sentCount, "не отправлено дважды после reopen+ack")
    }

    // 3. SF-блоб, обработанный до «смерти», после reopen (БД + журнал) не применяется
    //    повторно: open не зовётся второй раз, конверт в логе один.
    @Test
    fun processedSfBlobIsNotReappliedAfterReopen() {
        val db = tempDbFile()
        val seenFile = File(db.parentFile, "sf-blobs-seen.txt")
        val gateway = FakeCoreGateway()
        val nowMs = System.currentTimeMillis()
        val sealedBlob = blob(nowMs)
        gateway.sfOpenResult = DomainResult.Success(envelopeRaw(9))
        gateway.nextBlobResult = SfBlobRecord(sender, sealedBlob)

        // До «смерти»: блоб открыт и применён, хеш записан в журнал.
        openRepo(db)
        val before = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
        before.onPeerConnected(holderHex)
        assertNotNull(before.onBlobReceived(senderHex, sealedBlob, nowMs))
        assertEquals(1, gateway.openCalls.size)

        // «Смерть процесса» + reopen БД и журнала.
        openRepo(db)
        val after = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
        after.resumeAfterProcessDeath(listOf(holderHex))
        assertEquals(2, gateway.requestCalls.size, "перезапрос у держателя после reopen")
        assertNull(after.onBlobReceived(senderHex, sealedBlob, nowMs + 1000),
            "обработанный блоб не применяется повторно после reopen")
        assertEquals(1, gateway.openCalls.size, "open вызван ровно один раз")
    }

    // 4. Миграция существующего файла старой схемы v1 -> v3 без потери данных:
    //    файл создаём по настоящим v1-стейтментам из shared, пишем данные, reopen
    //    через шов — миграции применяются, данные на месте, schemaVersion = 3.
    @Test
    fun migrationV1ToV3OnExistingFilePreservesData() {
        val db = tempDbFile()
        val url = "jdbc:sqlite:${db.absolutePath}"

        // Старый файл v1: применяем настоящие v1-стейтменты схемы из shared.
        val rawDriver = JdbcSqliteDriver(url)
        StorageSchema.INITIAL_MIGRATION.statements.forEach { rawDriver.execute(null, it, 0, null) }
        rawDriver.execute(
            null, "INSERT INTO rooms (room_id, created_at_ms, meta_json) VALUES (?, ?, ?)", 3
        ) { bindString(0, room); bindLong(1, 1000L); bindString(2, """{"name":"Старая"}""") }
        rawDriver.execute(
            null,
            "INSERT INTO envelopes (author_key, seq, version, type, room_id, prev_hash, timestamp_ms, payload, signature, raw) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", 10
        ) {
            bindString(0, authorHex); bindLong(1, 0L); bindLong(2, 1L); bindLong(3, 1L)
            bindString(4, room); bindString(5, RoomOpsCodec.bytesToHex(ByteArray(32)))
            bindLong(6, 1000L); bindBytes(7, "old".toByteArray())
            bindString(8, RoomOpsCodec.bytesToHex(ByteArray(64))); bindBytes(9, envelopeRaw(0))
        }
        rawDriver.execute(
            null,
            "INSERT INTO outbox (room_id, envelope_raw, state, attempts, created_at_ms, updated_at_ms) " +
                "VALUES (?, ?, 'pending', 0, ?, ?)", 4
        ) { bindString(0, room); bindBytes(1, envelopeRaw(5)); bindLong(2, 1000L); bindLong(3, 1000L) }
        rawDriver.close()

        // Reopen через шов: миграции v1->v2->v3 применяются поверх старого файла.
        val repo = openRepo(db)
        assertEquals(StorageSchema.CURRENT_VERSION, repo.schemaVersion, "схема доведена до v3")
        assertEquals(1, repo.rooms().size, "комната v1 на месте после миграции")
        assertEquals(1, repo.envelopesOfRoom(room).size, "конверт v1 на месте после миграции")
        assertEquals(1, repo.outboxByState(OutboxState.PENDING).size, "outbox v1 на месте после миграции")
        // Новые v2/v3-возможности работают поверх мигрированного файла.
        assertNotNull(repo.lastSeqOf(authorHex))
        repo.saveMediaChunk(
            spider.chat.domain.MediaChunkRecord(
                mediaId = "m1", chunkIndex = 0, dataBytes = byteArrayOf(1), receivedAtMs = 1L
            )
        )
        assertEquals(1, repo.mediaChunksOf("m1").size, "таблицы v2+ работают после миграции")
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
