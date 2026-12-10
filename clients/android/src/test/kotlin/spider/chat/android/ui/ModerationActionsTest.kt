package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.EnvelopeType
import spider.chat.domain.ModerationAction
import spider.chat.domain.moderationEnvelope
import spider.chat.domain.RoomOpsCodec

// Операции модерации экрана — реальные конверты C3 v2.1 (0x11–0x13), а не
// room_meta-флаги: тип на проводе и payload кодек домена проверяются round-trip.
class ModerationActionsTest {

    private val target = "ab".repeat(32)

    @Test
    fun muteUsesC3CodeAndRoundTripsPayload() {
        val (type, payload) = moderationEnvelope(ModerationAction.Mute(600_000), target)
        assertEquals(EnvelopeType.MUTE.code, type)
        assertEquals(0x11, type)
        val decoded = RoomOpsCodec.decodeMute(payload)
        assertTrue(decoded is spider.chat.domain.DomainResult.Success)
        decoded as spider.chat.domain.DomainResult.Success
        val op = decoded.value as spider.chat.domain.MuteOp
        assertEquals(target, op.targetAuthorKeyHex)
        assertEquals(600_000L, op.durationMs)
    }

    @Test
    fun unmuteIsSameOpWithZeroDuration() {
        val (type, payload) = moderationEnvelope(ModerationAction.Mute(0), target)
        assertEquals(EnvelopeType.MUTE.code, type)
        val decoded = RoomOpsCodec.decodeMute(payload)
        assertTrue(decoded is spider.chat.domain.DomainResult.Success)
        decoded as spider.chat.domain.DomainResult.Success
        assertEquals(
            0L,
            (decoded.value as spider.chat.domain.MuteOp).durationMs,
            "durationMs = 0 снимает мут по движку комнаты"
        )
    }

    @Test
    fun kickUsesC3CodeAndRoundTripsPayload() {
        val (type, payload) = moderationEnvelope(ModerationAction.Kick("спам"), target)
        assertEquals(EnvelopeType.KICK.code, type)
        assertEquals(0x12, type)
        val decoded = RoomOpsCodec.decodeKick(payload)
        assertTrue(decoded is spider.chat.domain.DomainResult.Success)
        decoded as spider.chat.domain.DomainResult.Success
        val op = decoded.value as spider.chat.domain.KickOp
        assertEquals(target, op.targetAuthorKeyHex)
        assertEquals("спам", op.reason)
    }

    @Test
    fun banWithoutDeadlineIsEncodedAsForever() {
        val (type, payload) = moderationEnvelope(ModerationAction.Ban(null, null), target)
        assertEquals(EnvelopeType.BAN.code, type)
        assertEquals(0x13, type)
        val decoded = RoomOpsCodec.decodeBan(payload)
        assertTrue(decoded is spider.chat.domain.DomainResult.Success)
        decoded as spider.chat.domain.DomainResult.Success
        val op = decoded.value as spider.chat.domain.BanOp
        assertEquals(target, op.targetAuthorKeyHex)
        assertEquals(null, op.untilMs, "untilMs = null кодируется как -1 (бессрочно)")
    }
}