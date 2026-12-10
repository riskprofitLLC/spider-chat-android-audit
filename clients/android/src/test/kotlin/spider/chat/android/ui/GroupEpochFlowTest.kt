package spider.chat.android.ui

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.StorageFactory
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

// E2E групповых эпох на Android: core-produced записи из tests/vectors/crypto
// (те же group_apply-векторы, что гоняет Rust-ядро) прогоняются через приёмный путь
// зоны (storage -> groupRecordOf -> GroupEpochState.fromRecords -> groupEpochView).
class GroupEpochFlowTest {

    private val room = "11".repeat(32)
    private val self = "a1".repeat(32)
    private val other = "b2".repeat(32)

    // Каталог векторов: test workingDir = модуль, поэтому ищем tests/vectors вверх от user.dir.
    private fun vectorsDir(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "tests/vectors/crypto")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        error("tests/vectors/crypto не найден от ${System.getProperty("user.dir")}")
    }

    // Вектор -> GroupRecord (формат ядра: kind/reason строками, поля опциональны).
    private fun vectorRecords(file: String): List<GroupRecord> {
        val json = JSONObject(File(vectorsDir(), file).readText())
        return run {
            val recordsJson = json.getJSONObject("input").getJSONArray("records")
            (0 until recordsJson.length()).map { i ->
                val r = recordsJson.getJSONObject(i)
                val kind = when (r.getString("kind")) {
                    "join" -> GroupRecordKind.JOIN
                    "leave" -> GroupRecordKind.LEAVE
                    "declaration" -> GroupRecordKind.DECLARATION
                    "distribution" -> GroupRecordKind.DISTRIBUTION
                    else -> error("unknown kind ${r.getString("kind")}")
                }
                val reason = if (r.has("reason") && !r.isNull("reason")) {
                    when (r.getString("reason")) {
                        "periodic" -> EpochRekeyReason.PERIODIC
                        "role_rekey" -> EpochRekeyReason.ROLE_REKEY
                        "leave_applied" -> EpochRekeyReason.LEAVE_APPLIED
                        else -> null
                    }
                } else null
                val entries = if (r.has("entries")) {
                    val arr = r.getJSONArray("entries")
                    (0 until arr.length()).map { j ->
                        val e = arr.getJSONObject(j)
                        GroupDistributionEntry(
                            recipientKeyHex = e.getString("recipient_key_hex"),
                            dmSeq = if (e.has("dm_seq")) e.getLong("dm_seq").toULong() else 0uL,
                            wrappedSk = ByteArray(0)
                        )
                    }
                } else emptyList()
                GroupRecord(
                    authorKeyHex = r.getString("author_key_hex"),
                    seq = r.getLong("seq").toULong(),
                    timestampMs = if (r.has("timestamp_ms")) r.getLong("timestamp_ms") else 0L,
                    kind = kind,
                    newGen = if (r.has("new_gen") && !r.isNull("new_gen")) r.getLong("new_gen").toULong() else null,
                    reason = reason,
                    epoch = if (r.has("epoch") && !r.isNull("epoch")) r.getLong("epoch").toULong() else null,
                    entries = entries
                )
            }
        }
    }

    // 1. Core-produced записи (вектор basic-01: declaration gen=2 + distribution epoch=2)
    //    через приёмный путь зоны дают корректный UI-view.
    @Test
    fun coreVectorRecordsDeriveCorrectUiState() {
        val records = vectorRecords("crypto-group-apply-basic-01.json")
        val state = GroupEpochState.fromRecords(records)
        val view = groupEpochView(state, self)
        assertEquals(2uL, view.canonicalGen, "каноническое поколение из core-записей")
        assertTrue(view.members.contains(self) && view.members.contains(other))
        // distribution от b2 к a1 под epoch=2: a1 читает b2.
        assertTrue(view.selfReadableAuthors.contains(other), "self читает автора рассылки под gen=2")
        assertTrue(groupEpochLabel(view, self).contains("поколение 2"))
    }

    // Rekey-последствие: leave_applied с новым поколением поднимает canonicalGen (вектор PCS).
    @Test
    fun rekeyVectorBumpsCanonicalGeneration() {
        val records = vectorRecords("crypto-group-pcs-after-leave-01.json")
        val state = GroupEpochState.fromRecords(records)
        val view = groupEpochView(state, self)
        // Вектор: после leave-rekey каноническое поколение — объявленное в leave.
        val leaveRekey = records.filter { it.kind == GroupRecordKind.LEAVE && it.reason == EpochRekeyReason.LEAVE_APPLIED }
        assertTrue(leaveRekey.isNotEmpty())
        assertEquals(leaveRekey.maxOf { it.newGen!! }, view.canonicalGen, "canonicalGen = поколение leave-rekey")
    }

    // 2. Out-of-order и дублированные записи не меняют производное состояние.
    @Test
    fun outOfOrderAndDuplicatesDoNotChangeDerivedState() {
        val records = vectorRecords("crypto-group-apply-basic-01.json")
        val baseline = groupEpochView(GroupEpochState.fromRecords(records), self)
        val shuffled = records.shuffled(java.util.Random(42)) + records.take(2) // дубли первых двух
        val after = groupEpochView(GroupEpochState.fromRecords(shuffled), self)
        assertEquals(baseline, after, "порядок подачи и дубли не меняют view")
    }

    // 3. Участник, пропустивший записи, после replay приходит к тому же состоянию.
    @Test
    fun missedRecordsConvergeAfterReplay() {
        val records = vectorRecords("crypto-group-apply-basic-01.json")
        val full = groupEpochView(GroupEpochState.fromRecords(records), self)
        // "Пропустил" рассылку: replay без distribution — ключи ожидаются.
        val missed = records.filter { it.kind != GroupRecordKind.DISTRIBUTION }
        val partial = groupEpochView(GroupEpochState.fromRecords(missed), self)
        assertTrue(partial.selfReadableAuthors.isEmpty(), "без рассылки — ожидает ключей")
        assertEquals(full.canonicalGen, partial.canonicalGen, "поколение то же")
        // Полный replay после пропуска — сходится.
        val replayed = groupEpochView(GroupEpochState.fromRecords(missed + records), self)
        assertEquals(full, replayed, "после replay состояние сходится")
    }

    // 4. Guard: путь контроллера потребляет shared-модель, а не локальную деривацию —
    //    на core-записях (join/declaration как конверты) view контроллера == shared-выводу.
    @Test
    fun controllerConsumesSharedModelOnCoreRecords() {
        val db = File(kotlin.io.path.createTempDirectory(prefix = "epoch-e2e").toFile(), "e.db")
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        repo.saveRoom(spider.chat.domain.RoomRecord(roomIdHex = room, createdAtMs = 1000L, metaJson = null))

        val records = vectorRecords("crypto-group-apply-basic-01.json")
        // Конверты только для join/declaration (у них простой wire-payload).
        for (r in records.filter { it.kind == GroupRecordKind.JOIN || it.kind == GroupRecordKind.DECLARATION }) {
            val payload = when (r.kind) {
                GroupRecordKind.JOIN -> RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(r.authorKeyHex))
                GroupRecordKind.DECLARATION -> ByteArray(9).also {
                    val gen = r.newGen!!.toLong()
                    for (i in 0..7) it[i] = (gen shr (8 * i)).toByte()
                    it[8] = when (r.reason) {
                        EpochRekeyReason.PERIODIC -> 0
                        EpochRekeyReason.ROLE_REKEY -> 1
                        EpochRekeyReason.LEAVE_APPLIED -> 2
                        null -> 0
                    }.toByte()
                }
                else -> ByteArray(0)
            }
            val type = if (r.kind == GroupRecordKind.JOIN) EnvelopeType.JOIN.code else EPOCH_KEYS_TYPE_CODE
            repo.appendEnvelope(
                StoredEnvelope(
                    authorKeyHex = r.authorKeyHex, seq = r.seq.toLong(), version = Envelope.VERSION,
                    typeCode = type, roomIdHex = room,
                    prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)), timestampMs = r.timestampMs,
                    payloadBytes = payload, signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                    rawBytes = Envelope.encode(
                        Envelope(Envelope.VERSION, type, RoomOpsCodec.hexToBytes(room),
                            RoomOpsCodec.hexToBytes(r.authorKeyHex), r.seq.toLong(), ByteArray(32),
                            r.timestampMs, payload, ByteArray(64))
                    )
                )
            )
        }

        val controller = RoomController(repo, logDebug = { _, _ -> })
        val controllerView = controller.groupEpochView(room)
        val sharedRecords = repo.envelopesOfRoom(room).mapNotNull { spider.chat.domain.groupRecordOf(it) }
        val expected = groupEpochView(GroupEpochState.fromRecords(sharedRecords), controller.authorKeyHex)
        assertEquals(expected, controllerView, "view контроллера == shared GroupEpochState (guard против локальной деривации)")
        assertEquals(2uL, controllerView.canonicalGen)
    }
}
