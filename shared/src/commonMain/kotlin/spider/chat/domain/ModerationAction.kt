package spider.chat.domain

// Операции модерации комнаты как конверты C3 (0x11–0x13, 0x15).
// Переиспользуемая часть для клиентов: пара «код типа + payload кодек домена»
// собирается в одном месте, чтобы клиенты не дублировали связку операция -> код
// (F-32 аудита: desktop не отправлял модерацию, Android держал свою копию).
sealed interface ModerationAction {
    // durationMs = 0 снимает мут.
    data class Mute(val durationMs: Long) : ModerationAction

    data class Kick(val reason: String?) : ModerationAction

    // untilMs = null — бессрочно.
    data class Ban(val untilMs: Long?, val reason: String?) : ModerationAction

    // Закрепление сообщения (C3 v2.2, код 0x15) — полноценное действие модели
    // ядра (moderation.rs), цель Message{author_key, seq}. pinned = false снимает
    // отметку.
    data class Pin(val authorKeyHex: String, val seq: Long, val pinned: Boolean = true) : ModerationAction
}

// Пара «код типа конверта C3» + «полезная нагрузка кодек домена» для участника.
fun moderationEnvelope(
    action: ModerationAction,
    targetKeyHex: String
): Pair<Int, ByteArray> = when (action) {
    is ModerationAction.Mute ->
        EnvelopeType.MUTE.code to
            RoomOpsCodec.encodeMute(MuteOp(targetKeyHex, action.durationMs, reason = null))
    is ModerationAction.Kick ->
        EnvelopeType.KICK.code to
            RoomOpsCodec.encodeKick(KickOp(targetKeyHex, action.reason))
    is ModerationAction.Ban ->
        EnvelopeType.BAN.code to
            RoomOpsCodec.encodeBan(BanOp(targetKeyHex, action.untilMs, action.reason))
    is ModerationAction.Pin ->
        EnvelopeType.PIN.code to
            RoomOpsCodec.encodePin(PinOp(action.authorKeyHex, action.seq, action.pinned))
}
