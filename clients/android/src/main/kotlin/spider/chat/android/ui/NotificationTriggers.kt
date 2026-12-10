package spider.chat.android.ui

import spider.chat.domain.CallSessionState
import spider.chat.domain.DomainResult
import spider.chat.domain.EnvelopeType
import spider.chat.domain.RoomOpsCodec

// Триггеры уведомлений зоны A4 (аудит «feature that silently does nothing»):
// каждая pure-функция отвечает, должно ли уведомление fires по своему событию,
// и не fires по чужим. Покрывается NotificationPathsTest.

// Входящий звонок: уведомляем только на RINGING (звонок на той стороне), остальные
// состояния сессии — не повод будить пользователя.
fun callNotificationTitle(state: CallSessionState): String? =
    if (state == CallSessionState.RINGING) "Входящий звонок" else null

// Модерация, применённая к самому пользователю: mute/kick/ban с target == author.
// Возвращает текст уведомления либо null, если операция не про этого автора.
fun moderationSelfText(typeCode: Int, payload: ByteArray, authorKeyHex: String): String? {
    val target = when (typeCode) {
        EnvelopeType.MUTE.code ->
            (RoomOpsCodec.decodeMute(payload) as? DomainResult.Success)?.value?.targetAuthorKeyHex
        EnvelopeType.KICK.code ->
            (RoomOpsCodec.decodeKick(payload) as? DomainResult.Success)?.value?.targetAuthorKeyHex
        EnvelopeType.BAN.code ->
            (RoomOpsCodec.decodeBan(payload) as? DomainResult.Success)?.value?.targetAuthorKeyHex
        else -> null
    } ?: return null
    if (!target.equals(authorKeyHex, ignoreCase = true)) return null
    return when (typeCode) {
        EnvelopeType.MUTE.code -> "Вас замьютили в комнате"
        EnvelopeType.KICK.code -> "Вас исключили из комнаты"
        EnvelopeType.BAN.code -> "Вас забанили в комнате"
        else -> null
    }
}

// Доставка сообщения, которое ждало офлайн-период (ушло SF-блобом): ack по записи,
// отмеченной как storeForward.
const val SF_DELIVERED_TITLE = "Сообщение доставлено"
const val SF_DELIVERED_TEXT = "доставлено адресату после офлайн-периода"
