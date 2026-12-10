package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.StorageFactory
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.EPOCH_KEYS_TYPE_CODE
import spider.chat.domain.EpochRekeyReason
import spider.chat.domain.GroupDistributionEntry
import spider.chat.domain.GroupEpochState
import spider.chat.domain.GroupRecord
import spider.chat.domain.GroupRecordKind
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoredEnvelope
import java.io.File

// Эпохи/rekey групп (F-z54): UI-рендер на Android — чистая функция shared GroupEpochState.
// Guard: клиент не вычисляет эпохи сам — view контроллера равен независимому выводу
// shared-модели по тем же записям.
class GroupEpochViewTest {

    private val room = "11".repeat(32)
    private val self = "22".repeat(32)
    private val peer = "33".repeat(32)

    private fun record(author: String, seq: Long, kind: GroupRecordKind, gen: ULong? = null, reason: EpochRekeyReason? = null, epoch: ULong? = null, entries: List<GroupDistributionEntry> = emptyList()) =
        GroupRecord(author, seq.toULong(), 1000L, kind, gen, reason, epoch, entries)

    // View — чистая функция shared-модели: каноническое поколение, членство,
    // кто может читать (canDecrypt self под каноническим gen).
    @Test
    fun viewIsPureFunctionOfSharedModel() {
        val records = listOf(
            record(self, 0, GroupRecordKind.JOIN),
            record(peer, 0, GroupRecordKind.JOIN),
            record(peer, 1, GroupRecordKind.DECLARATION, gen = 1uL, reason = EpochRekeyReason.PERIODIC),
            record(peer, 2, GroupRecordKind.DISTRIBUTION, epoch = 1uL,
                entries = listOf(GroupDistributionEntry(self, 1u, byteArrayOf(1, 2))))
        )
        val state = GroupEpochState.fromRecords(records)
        val view = groupEpochView(state, self)
        assertEquals(1uL, view.canonicalGen)
        assertEquals(listOf(self, peer), view.members, "членство — из shared, детерминированный порядок")
        assertEquals(listOf(peer), view.selfReadableAuthors, "self читает автора peer под gen=1 (рассылка применена)")
        val label = groupEpochLabel(view, self)
        assertTrue(label.contains("поколение 1"), label)
        assertTrue(label.contains("своё чтение: есть"), label)
        // Детерминизм: тот же вход — тот же view.
        assertEquals(view, groupEpochView(GroupEpochState.fromRecords(records), self))
    }

    // Без рассылки ключей self «ожидает ключей» — member-visible последствие, не локальная деривация.
    @Test
    fun awaitingKeysWhenNoDistribution() {
        val records = listOf(
            record(self, 0, GroupRecordKind.JOIN),
            record(peer, 0, GroupRecordKind.JOIN),
            record(peer, 1, GroupRecordKind.DECLARATION, gen = 3uL, reason = EpochRekeyReason.ROLE_REKEY)
        )
        val view = groupEpochView(GroupEpochState.fromRecords(records), self)
        assertEquals(3uL, view.canonicalGen)
        assertTrue(view.selfReadableAuthors.isEmpty())
        assertTrue(groupEpochLabel(view, self).contains("ожидает ключей"))
    }

    // Guard: view контроллера равен независимому выводу shared-модели по тем же
    // записям лога — клиент потребляет GroupEpochState, а не считает сам.
    @Test
    fun controllerViewMatchesSharedModelDerivation() {
        val db = File(kotlin.io.path.createTempDirectory(prefix = "epoch").toFile(), "e.db")
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        repo.saveRoom(spider.chat.domain.RoomRecord(roomIdHex = room, createdAtMs = 1000L, metaJson = null))

        // JOIN + DECLARATION(gen=2) как конверты epoch_keys (9-байтовый payload: gen LE + reason).
        fun envelope(type: Int, payload: ByteArray, author: String, seq: Long) = StoredEnvelope(
            authorKeyHex = author, seq = seq, version = Envelope.VERSION, typeCode = type,
            roomIdHex = room, prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
            timestampMs = 1000L, payloadBytes = payload,
            signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
            rawBytes = Envelope.encode(
                Envelope(Envelope.VERSION, type, RoomOpsCodec.hexToBytes(room),
                    RoomOpsCodec.hexToBytes(author), seq, ByteArray(32), 1000L, payload, ByteArray(64))
            )
        )
        repo.appendEnvelope(envelope(EnvelopeType.JOIN.code, RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(self)), self, 0))
        repo.appendEnvelope(envelope(EnvelopeType.JOIN.code, RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(peer)), peer, 0))
        val decl = ByteArray(9).also {
            val gen = 2L
            for (i in 0..7) it[i] = (gen shr (8 * i)).toByte()
            it[8] = 0 // PERIODIC
        }
        repo.appendEnvelope(envelope(EPOCH_KEYS_TYPE_CODE, decl, peer, 1))

        val controller = RoomController(repo, logDebug = { _, _ -> })
        val controllerView = controller.groupEpochView(room)

        // Независимый вывод shared-модели по тем же записям.
        val sharedRecords = repo.envelopesOfRoom(room).mapNotNull { spider.chat.domain.groupRecordOf(it) }
        val expected = groupEpochView(GroupEpochState.fromRecords(sharedRecords), controller.authorKeyHex)

        assertEquals(expected, controllerView, "view контроллера == вывод shared GroupEpochState (без локальной деривации)")
        assertEquals(2uL, controllerView.canonicalGen)
        assertEquals(listOf(self, peer), controllerView.members)
    }

    // Guard-продолжение: смена shared-состояния (новое поколение) меняет view —
    // клиент не кэширует и не выводит своё.
    @Test
    fun viewTracksSharedStateChanges() {
        val db = File(kotlin.io.path.createTempDirectory(prefix = "epoch2").toFile(), "e.db")
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        repo.saveRoom(spider.chat.domain.RoomRecord(roomIdHex = room, createdAtMs = 1000L, metaJson = null))
        val controller = RoomController(repo, logDebug = { _, _ -> })
        assertEquals(0uL, controller.groupEpochView(room).canonicalGen, "пустая комната — gen 0 из shared")

        fun decl(gen: Long, author: String, seq: Long) = StoredEnvelope(
            authorKeyHex = author, seq = seq, version = Envelope.VERSION, typeCode = EPOCH_KEYS_TYPE_CODE,
            roomIdHex = room, prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
            timestampMs = 1000L, payloadBytes = ByteArray(9).also {
                for (i in 0..7) it[i] = (gen shr (8 * i)).toByte(); it[8] = 2 // LEAVE_APPLIED
            },
            signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
            rawBytes = ByteArray(0)
        )
        repo.appendEnvelope(decl(5, peer, 1))
        assertEquals(5uL, controller.groupEpochView(room).canonicalGen, "view следует за shared-моделью")
    }
}
