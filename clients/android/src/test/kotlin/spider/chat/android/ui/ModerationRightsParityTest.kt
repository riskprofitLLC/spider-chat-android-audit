package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.JoinOp
import spider.chat.domain.LogRef
import spider.chat.domain.MemberInfo
import spider.chat.domain.ModerationAction
import spider.chat.domain.MuteOp
import spider.chat.domain.RoleAuthorization
import spider.chat.domain.RoleOp
import spider.chat.domain.RoomEngine
import spider.chat.domain.RoomEventKind
import spider.chat.domain.RoomEventLog
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.RoomRecord
import spider.chat.domain.RoomRole
import spider.chat.domain.RoomState
import spider.chat.domain.StoredEnvelope
import java.io.File

// Паритет модерации Android с доменом (Ф4): права сверяются с единственной матрицей
// RoleAuthorization; отказ даёт текстовую причину ДО отправки (не молчаный no-op,
// который RoomEngine отбросит на всех устройствах); конверты собираются только общим
// путём moderationEnvelope (guard против F-32). Хост-тесты, без устройства.
class ModerationRightsParityTest {

    private val ROOM = "66".repeat(32)
    private val TARGET = "77".repeat(32)
    private val ATTACKER = "88".repeat(32)

    // Состояние комнаты с заданным составом и ролями (эффективные роли = роли членов).
    private fun stateWith(
        members: Set<String>,
        roles: Map<String, RoomRole>
    ): RoomState = RoomState.empty(ROOM).copy(
        members = members.associate { key ->
            key to MemberInfo(
                authorKeyHex = key,
                deviceKeyHex = null,
                joinedAtMs = 1_000L,
                joinedBy = LogRef(key, 0L)
            )
        },
        roles = roles
    )

    @Test
    fun `модерация доступна только модераторам через общую матрицу`() {
        for (role in RoomRole.entries) {
            val state = stateWith(setOf(ATTACKER), mapOf(ATTACKER to role))
            val reason = moderationRefusalReason(state, ATTACKER)
            if (RoleAuthorization.canModerate(role)) {
                assertNull(reason, "$role должен иметь право на модерацию")
            } else {
                assertNotNull(reason, "$role не должен иметь право на модерацию")
                assertTrue(reason!!.startsWith("нет прав на модерацию"), reason)
            }
        }
        val noRole = stateWith(setOf(ATTACKER), emptyMap())
        assertNotNull(moderationRefusalReason(noRole, ATTACKER))
    }

    @Test
    fun `helper матчит клеткам RoleAuthorization для всех ролей и действий`() {
        val actions = listOf(
            ModerationAction.Mute(1L),
            ModerationAction.Kick(null),
            ModerationAction.Ban(null, null)
        )
        for (role in RoomRole.entries) {
            val state = stateWith(setOf(ATTACKER), mapOf(ATTACKER to role))
            val effectiveRole = state.effectiveRoles()[ATTACKER]
            assertEquals(
                RoleAuthorization.canModerate(effectiveRole),
                moderationRefusalReason(state, ATTACKER) == null,
                "вердикт helper должен совпадать с canModerate для $role"
            )
            for (action in actions) {
                assertEquals(
                    RoleAuthorization.canApply(effectiveRole, action, null),
                    moderationRefusalReason(state, ATTACKER) == null,
                    "вердикт helper должен совпадать с клеткой canApply для $role/$action"
                )
            }
        }
    }

    @Test
    fun `назначение роли bootstrap разрешено без ролей и требует модератора после`() {
        // Свежая комната: ролей нет — первое назначение разрешено любому (bootstrap).
        val fresh = stateWith(setOf(ATTACKER), emptyMap())
        assertNull(roleChangeRefusalReason(fresh, ATTACKER), "bootstrap комнаты разрешён")
        assertEquals(true, RoleAuthorization.canChangeRole(null, false))

        // Роли уже назначены: member — отказ.
        val assigned =
            stateWith(setOf(ATTACKER, TARGET), mapOf(TARGET to RoomRole.MODERATOR))
        assertNotNull(
            roleChangeRefusalReason(assigned, ATTACKER),
            "member после bootstrap не назначает роли"
        )

        // Модератор — может.
        val moderator = stateWith(setOf(TARGET), mapOf(TARGET to RoomRole.MODERATOR))
        assertNull(
            roleChangeRefusalReason(moderator, TARGET),
            "moderator назначает роли"
        )
    }

    @Test
    fun `ушедший модератор теряет права по effectiveRoles`() {
        // Роль есть в карте roles, но членства нет — effectiveRoles исключает ушедшего.
        val departed =
            RoomState.empty(ROOM).copy(
                members = emptyMap(),
                roles = mapOf(ATTACKER to RoomRole.MODERATOR)
            )
        assertTrue(departed.effectiveRoles().isEmpty())
        assertNotNull(
            moderationRefusalReason(departed, ATTACKER),
            "ушедший модератор не модерирует"
        )
    }

    @Test
    fun `guard — android не собирает конверты модерации локально в обход shared-пути`() {
        val mainDir =
            listOf(File("src/main"), File("clients/android/src/main"))
                .firstOrNull { it.isDirectory }
                ?: error("не найден clients/android/src/main от рабочей директории")
        val offenders =
            mainDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file ->
                    Regex("RoomOpsCodec\\.(encodeMute|encodeKick|encodeBan)")
                        .containsMatchIn(file.readText())
                }
                .map { it.path }
                .toList()
        assertTrue(
            offenders.isEmpty(),
            "локальная сборка конвертов mute/kick/ban в android: $offenders — используйте shared moderationEnvelope"
        )
    }

    @Test
    fun `честный отказ до отправки и молчаный no-op движка без гейта + эффект после bootstrap`() {
        val repo = InMemoryStorageRepository().also { it.open() }
        repo.saveRoom(RoomRecord(ROOM, 1_000L, """{"name":"T"}"""))

        fun append(author: String, seq: Long, ts: Long, type: Int, payload: ByteArray) {
            repo.appendEnvelope(
                StoredEnvelope(
                    authorKeyHex = author,
                    seq = seq,
                    version = Envelope.VERSION,
                    typeCode = type,
                    roomIdHex = ROOM,
                    prevHashHex =
                        RoomOpsCodec.bytesToHex(ByteArray(Envelope.SIGNATURE_SIZE)),
                    timestampMs = ts,
                    payloadBytes = payload,
                    signatureHex =
                        RoomOpsCodec.bytesToHex(ByteArray(Envelope.SIGNATURE_SIZE)),
                    rawBytes = ByteArray(0)
                )
            )
        }

        // Цель и атакующий входят в комнату.
        append(TARGET, 0L, 1_000L, EnvelopeType.JOIN.code, RoomOpsCodec.encodeJoin(JoinOp(TARGET)))
        append(ATTACKER, 0L, 1_001L, EnvelopeType.JOIN.code, RoomOpsCodec.encodeJoin(JoinOp(ATTACKER)))

        var state = RoomEngine(ROOM).compute(repo.envelopesOfRoom(ROOM))

        // Атакующий member без роли: честный отказ ДО отправки конверта.
        val refusal = moderationRefusalReason(state, ATTACKER)
        assertNotNull(refusal)
        assertTrue(refusal!!.startsWith("нет прав на модерацию"), refusal)

        // Что было бы БЕЗ гейта: конверт уходит в лог, но движок молча игнорирует.
        append(
            ATTACKER, 1L, 2_000L,
            EnvelopeType.MUTE.code,
            RoomOpsCodec.encodeMute(MuteOp(TARGET, 600_000L, null))
        )
        state = RoomEngine(ROOM).compute(repo.envelopesOfRoom(ROOM))
        assertTrue(state.muted.isEmpty(), "mute от member молча выпадает на apply")
        assertTrue(
            RoomEventLog.events(ROOM, repo.envelopesOfRoom(ROOM))
                .none { it.kind == RoomEventKind.MUTE_APPLIED },
            "события MUTE_APPLIED без права не порождаются"
        )

        // Bootstrap: атакующий назначает себе роль moderator (первое назначение разрешено).
        append(
            ATTACKER, 2L, 3_000L,
            EnvelopeType.ROLE.code,
            RoomOpsCodec.encodeRole(RoleOp(ATTACKER, RoomRole.MODERATOR))
        )
        state = RoomEngine(ROOM).compute(repo.envelopesOfRoom(ROOM))
        assertEquals(RoomRole.MODERATOR, state.effectiveRoles()[ATTACKER])
        assertNull(moderationRefusalReason(state, ATTACKER), "после bootstrap модерация разрешена")
        assertNull(roleChangeRefusalReason(state, ATTACKER), "модератор назначает роли")

        // Теперь модерация применяется: mute от авторизованного модератора действует.
        append(
            ATTACKER, 3L, 4_000L,
            EnvelopeType.MUTE.code,
            RoomOpsCodec.encodeMute(MuteOp(TARGET, 600_000L, null))
        )
        state = RoomEngine(ROOM).compute(repo.envelopesOfRoom(ROOM))
        assertTrue(state.muted.containsKey(TARGET), "mute от модератора применяется")
    }
}