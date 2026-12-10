package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.BanOp
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.JoinOp
import spider.chat.domain.ModerationAction
import spider.chat.domain.MuteOp
import spider.chat.domain.RoomEngine
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.RoomRecord
import spider.chat.domain.RoomState
import spider.chat.domain.StoredEnvelope
import java.io.File

// Паритет единой таблицы действий модерации (Ф4): строка таблицы, конверт на проводе,
// эффект в RoomEngine и отмена описаны один раз и проверяются против домена.
// Хост-тесты, без устройства.
class ModerationParityTableTest {

    private val room = "55".repeat(32)
    private val actor = "66".repeat(32)
    private val target = "77".repeat(32)

    // Лог комнаты с роль moderator у актора и членством цели.
    private fun repoWithModerator(): InMemoryStorageRepository {
        val repo = InMemoryStorageRepository().also { it.open() }
        repo.saveRoom(RoomRecord(room, 1_000L, """{"name":"T"}"""))
        append(
            repo, actor, 0L, 1_000L,
            EnvelopeType.ROLE.code,
            RoomOpsCodec.encodeRole(
                spider.chat.domain.RoleOp(actor, spider.chat.domain.RoomRole.MODERATOR)
            )
        )
        append(
            repo, target, 0L, 1_001L,
            EnvelopeType.JOIN.code,
            RoomOpsCodec.encodeJoin(JoinOp(target))
        )
        return repo
    }

    private fun append(
        repo: InMemoryStorageRepository,
        author: String,
        seq: Long,
        ts: Long,
        type: Int,
        payload: ByteArray
    ) {
        repo.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = author,
                seq = seq,
                version = Envelope.VERSION,
                typeCode = type,
                roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(Envelope.SIGNATURE_SIZE)),
                timestampMs = ts,
                payloadBytes = payload,
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(Envelope.SIGNATURE_SIZE)),
                rawBytes = ByteArray(0)
            )
        )
    }

    private fun stateOf(repo: InMemoryStorageRepository): RoomState =
        RoomEngine(room).compute(repo.envelopesOfRoom(room))

    // Каждая строка таблицы уходит конвертом заявленного типа и кругом кодек.
    @Test
    fun `строки таблицы совпадают с конвертами домена`() {
        val expected = mapOf(
            ModerationAction.Mute(ModerationActionTable.MUTE_10_MIN_MS) to EnvelopeType.MUTE.code,
            ModerationAction.Mute(0) to EnvelopeType.MUTE.code,
            ModerationAction.Kick(reason = null) to EnvelopeType.KICK.code,
            ModerationAction.Ban(untilMs = null, reason = null) to EnvelopeType.BAN.code,
            // В таблице pin хранится с заглушкой цели (00*32, seq=0).
            ModerationAction.Pin("00".repeat(32), 0L) to EnvelopeType.PIN.code
        )
        assertEquals(expected.size, ModerationActionTable.ROWS.size)
        for (row in ModerationActionTable.ROWS) {
            val (type, payload) =
                spider.chat.domain.moderationEnvelope(row.action, target)
            assertEquals(expected[row.action], type, row.label)
            assertEquals(type, row.envelopeCode, row.label)
            when (row.action) {
                is ModerationAction.Mute -> {
                    val op = RoomOpsCodec.decodeMute(payload)
                    assertTrue(op is spider.chat.domain.DomainResult.Success, row.label)
                    assertEquals(target, (op as spider.chat.domain.DomainResult.Success).value.targetAuthorKeyHex)
                }
                is ModerationAction.Kick -> {
                    val op = RoomOpsCodec.decodeKick(payload)
                    assertTrue(op is spider.chat.domain.DomainResult.Success, row.label)
                }
                is ModerationAction.Ban -> {
                    val op = RoomOpsCodec.decodeBan(payload)
                    assertTrue(op is spider.chat.domain.DomainResult.Success, row.label)
                }
                is ModerationAction.Pin -> {
                    val op = RoomOpsCodec.decodePin(payload)
                    assertTrue(op is spider.chat.domain.DomainResult.Success, row.label)
                }
                // Любое новое действие модели по умолчанию не строка таблицы:
                // оно попадает в ROWS только явным решением (§C5).
                else ->
                    throw AssertionError("${row.label}: действие не строка таблицы")
            }
        }
    }

    // Подписи кнопок экрана берутся из таблицы: экран не заводит своих названий.
    @Test
    fun `подписи действий берутся из таблицы`() {
        val labels = ModerationActionTable.ROWS.map { it.label }
        assertEquals(labels.size, labels.toSet().size, "подписи действий уникальны")
        assertEquals("Мют 10м", ModerationActionTable.labelOf(ModerationAction.Mute(ModerationActionTable.MUTE_10_MIN_MS)))
        assertEquals("Снять мут", ModerationActionTable.labelOf(ModerationAction.Mute(0)))
        assertEquals("Кик", ModerationActionTable.labelOf(ModerationAction.Kick(reason = null)))
        assertEquals(
            "Бан",
            ModerationActionTable.labelOf(ModerationAction.Ban(untilMs = null, reason = null))
        )
    }

    // Эффект каждой строки в движке: mute ставит запись, kick снимает членство,
    // ban бессрочный. Состояние считает RoomEngine, не UI.
    @Test
    fun `эффекты таблицы воспроизводит RoomEngine`() {
        var repo = repoWithModerator()
        append(
            repo, actor, 1L, 2_000L,
            EnvelopeType.MUTE.code,
            RoomOpsCodec.encodeMute(MuteOp(target, ModerationActionTable.MUTE_10_MIN_MS, null))
        )
        var state = stateOf(repo)
        val mute = state.muted[target]
        assertNotNull(mute, "mute наложен")
        assertNotNull(state.activeMute(target, mute!!.mutedAtMs + 1_000L), "мут действует")
        assertNull(state.activeMute(target, mute.mutedAtMs + ModerationActionTable.MUTE_10_MIN_MS))

        // Снятие мута — та же операция с durationMs = 0.
        append(
            repo, actor, 2L, 3_000L,
            EnvelopeType.MUTE.code,
            RoomOpsCodec.encodeMute(MuteOp(target, 0L, null))
        )
        state = stateOf(repo)
        assertFalse(state.muted.containsKey(target), "запись мута удалена")

        // Кик снимает членство; сообщения цели в логе остаются.
        append(
            repo, target, 1L, 3_500L,
            EnvelopeType.MESSAGE.code,
            "привет".toByteArray()
        )
        append(
            repo, actor, 3L, 4_000L,
            EnvelopeType.KICK.code,
            RoomOpsCodec.encodeKick(spider.chat.domain.KickOp(target, null))
        )
        state = stateOf(repo)
        assertFalse(state.members.containsKey(target), "членство снято")
        assertTrue(state.messages.any { it.authorKeyHex == target }, "сообщения цели остались")

        // Цель вернулась JOIN — и получает бессрочный бан.
        append(
            repo, target, 2L, 5_000L,
            EnvelopeType.JOIN.code,
            RoomOpsCodec.encodeJoin(JoinOp(target))
        )
        append(
            repo, actor, 4L, 6_000L,
            EnvelopeType.BAN.code,
            RoomOpsCodec.encodeBan(BanOp(target, null, null))
        )
        state = stateOf(repo)
        val ban = state.banned[target]
        assertNotNull(ban)
        assertEquals(null, ban!!.untilMs)
        assertNotNull(state.activeBan(target, Long.MAX_VALUE / 2), "бан бессрочен")
    }

    // Отмена бана по таблице: новый бан с untilMs в прошлом гасит activeBan.
    @Test
    fun `бан снимается новым баном с сроком в прошлом`() {
        val repo = repoWithModerator()
        append(
            repo, actor, 1L, 2_000L,
            EnvelopeType.BAN.code,
            RoomOpsCodec.encodeBan(BanOp(target, null, null))
        )
        assertNotNull(stateOf(repo).activeBan(target, 9_000L))

        append(
            repo, actor, 2L, 3_000L,
            EnvelopeType.BAN.code,
            RoomOpsCodec.encodeBan(BanOp(target, 1L, null))
        )
        assertNull(stateOf(repo).activeBan(target, 9_000L), "бан снят сроком в прошлом")
    }

    // pin — действие модели ядра; код 0x15 ратифицирован контрактом C3 v2.2
    // (решение оператора 2026-12-09): строка есть в единой таблице, конверт строится.
    @Test
    fun `pin ратифицирован и есть в таблице отправляемых действий`() {
        assertEquals(EnvelopeType.PIN, EnvelopeType.fromCode(0x15))
        assertEquals(0x15, EnvelopeType.PIN.code)
        val pin = ModerationActionTable.ROWS.firstOrNull { it.action is ModerationAction.Pin }
        assertNotNull(pin, "pin назван в единой таблице действий")
        assertEquals("Закрепить сообщение", pin!!.label)
        assertEquals(EnvelopeType.PIN.code, pin.envelopeCode)
        // Отправляемых строк пять: pin добавлен к mute/unmute/kick/ban.
        assertEquals(5, ModerationActionTable.ROWS.size)
        val screen =
            listOf(
                File("src/main/kotlin/spider/chat/android/ui/ModerationScreen.kt"),
                File("clients/android/src/main/kotlin/spider/chat/android/ui/ModerationScreen.kt")
            ).first { it.isFile }
        val text = screen.readText()
        assertTrue(
            text.contains("ModerationAction.Pin("),
            "экран отправляет pin через moderate"
        )
    }

    // Guard обхода: действия модерации уходят только через controller.moderate.
    // Сырой sendModerationEnvelope на экране — лишь для роли (0x06).
    @Test
    fun `экран не обходит moderate сырыми конвертами модерации`() {
        val screen =
            listOf(
                File("src/main/kotlin/spider/chat/android/ui/ModerationScreen.kt"),
                File("clients/android/src/main/kotlin/spider/chat/android/ui/ModerationScreen.kt")
            ).first { it.isFile }
        val text = screen.readText()
        assertTrue(
            text.contains("controller.moderate("),
            "действия модерации уходят через controller.moderate"
        )
        assertFalse(
            Regex("sendModerationEnvelope\\([^)]*EnvelopeType\\.(MUTE|KICK|BAN)")
                .containsMatchIn(text),
            "сырой путь отправки не используется для mute/kick/ban"
        )
        assertFalse(
            text.contains("moderationEnvelope("),
            "экран не собирает конверты модерации сам"
        )
    }

    // Self-target guard — на контроллере: отказ до отправки, лог чистый.
    @Test
    fun `moderate отказывает на себя и не пишет в лог`() {
        val repo = InMemoryStorageRepository().also { it.open() }
        repo.saveRoom(RoomRecord(room, 1_000L, """{"name":"T"}"""))
        val controller = RoomController(repo, logDebug = { _, _ -> })
        for (action in listOf(
            ModerationAction.Mute(600_000L),
            ModerationAction.Kick(null),
            ModerationAction.Ban(null, null)
        )) {
            val status = controller.moderate(room, action, RoomController.DEMO_AUTHOR_KEY_HEX)
            assertTrue(status is spider.chat.domain.SendStatus.Failed, "$action на себя")
            assertEquals(
                "нельзя применить операцию к себе",
                (status as spider.chat.domain.SendStatus.Failed).message
            )
        }
        assertTrue(
            repo.envelopesOfRoom(room).none { it.authorKeyHex == RoomController.DEMO_AUTHOR_KEY_HEX },
            "отказ по self-target не оставляет конверта в логе"
        )
    }
}
