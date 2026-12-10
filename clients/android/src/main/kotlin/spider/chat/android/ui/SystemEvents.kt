package spider.chat.android.ui

import spider.chat.domain.RoomRole
import spider.chat.domain.RoomState

// Вид системного события комнаты.
enum class SystemEventKind { JOIN, LEAVE, ROLE }

// Системное сообщение диалога: вход/выход участника либо смена роли.
data class SystemEvent(
    val kind: SystemEventKind,
    val actorKeyHex: String,
    val targetKeyHex: String,
    val roleName: String?,
    val timestampMs: Long
)

// Системные события из RoomState (§spec): вход участников и текущие роли.
// LEAVE в apply-модели не сохраняется (участник удаляется из членства) —
// события выхода появятся вместе с apply-движком shared.
fun systemEventsOf(state: RoomState): List<SystemEvent> {
    val joins = state.members.values.map { member ->
        SystemEvent(
            kind = SystemEventKind.JOIN,
            actorKeyHex = member.joinedBy.authorKeyHex,
            targetKeyHex = member.authorKeyHex,
            roleName = null,
            timestampMs = member.joinedAtMs
        )
    }

    val roles = state.effectiveRoles().map { (key, role) ->
        SystemEvent(
            kind = SystemEventKind.ROLE,
            actorKeyHex = key,
            targetKeyHex = key,
            roleName = role.wireName,
            timestampMs = state.members[key]?.joinedAtMs ?: 0L
        )
    }

    return (joins + roles).sortedBy { it.timestampMs }
}

// Подпись системного сообщения для диалога.
fun systemEventCaption(event: SystemEvent): String {
    val short = event.targetKeyHex.take(8)
    return when (event.kind) {
        SystemEventKind.JOIN -> "Устройство $short присоединилось к комнате"
        SystemEventKind.LEAVE -> "Устройство $short покинуло комнату"
        SystemEventKind.ROLE -> "Устройство $short: роль ${event.roleName ?: RoomRole.MEMBER.wireName}"
    }
}