package spider.chat.android.ui

import spider.chat.domain.ModerationAction
import spider.chat.domain.moderationEnvelope

// Цель-заглушка для вычисления кода конверта: любой 32-байтный hex.
private val TABLE_TARGET_KEY = "00".repeat(32)

// Единая таблица действий модерации Android (Ф4): одна строка на действие — конверт
// на проводе, эффект в RoomEngine, что видит участник и как отменяется. Подписи
// кнопок экрана берутся отсюда, чтобы таблица и UI не расходились. Отправка любого
// действия — только через RoomController.moderate: предохранитель (self-target guard)
// живёт там, UI пути его обойти не имеет.
data class ModerationActionRow(
    val action: ModerationAction,
    val label: String,
    val engineEffect: String,
    val uiShows: String,
    val undo: String
) {
    // Код конверта из общего moderationEnvelope — таблица не дублирует провод.
    val envelopeCode: Int get() = moderationEnvelope(action, TABLE_TARGET_KEY).first
}

object ModerationActionTable {

    // Мют на 10 минут; снятие — та же операция с durationMs = 0.
    const val MUTE_10_MIN_MS = 600_000L

    val ROWS: List<ModerationActionRow> = listOf(
        ModerationActionRow(
            action = ModerationAction.Mute(MUTE_10_MIN_MS),
            label = "Мют 10м",
            engineEffect =
                "RoomEngine ставит MuteInfo; действует до mutedAt+duration " +
                    "(RoomState.activeMute), затем истекает сам",
            uiShows = "статус «в очереди» / «не доставлено: <причина>»; эффект после эха записи",
            undo = "тот же конверт 0x11 с durationMs = 0 удаляет запись мута"
        ),
        ModerationActionRow(
            action = ModerationAction.Mute(0),
            label = "Снять мут",
            engineEffect = "RoomEngine удаляет запись мута цели",
            uiShows = "статус «в очереди» / «не доставлено: <причина>»",
            undo = "—"
        ),
        ModerationActionRow(
            action = ModerationAction.Kick(reason = null),
            label = "Кик",
            engineEffect =
                "RoomEngine снимает членство цели; сообщения цели в логе остаются",
            uiShows = "статус «в очереди» / «не доставлено: <причина>»; цель исчезает из состава",
            undo = "отмены нет — цель возвращается сама через JOIN (0x04)"
        ),
        ModerationActionRow(
            action = ModerationAction.Ban(untilMs = null, reason = null),
            label = "Бан",
            engineEffect =
                "RoomEngine ставит BanInfo бессрочно (untilMs = null); забаненный не пишет " +
                    "(moderationBlockReason)",
            uiShows = "статус «в очереди» / «не доставлено: <причина>»",
            undo = "новый бан с untilMs в прошлом — activeBan становится null"
        ),
        // pin (C3 v2.2, 0x15): цель — сообщение (автор + seq), не участник.
        // В таблице строка с заглушкой цели; экран подставляет последнее
        // сообщение целевого участника.
        ModerationActionRow(
            action = ModerationAction.Pin(TABLE_TARGET_KEY, 0L),
            label = "Закрепить сообщение",
            engineEffect =
                "RoomEngine ставит отметку pinned на (автор, seq); последняя по порядку " +
                    "применения побеждает; правка/удаление цели снимает отметку",
            uiShows = "статус «в очереди» / «не доставлено: <причина>»",
            undo = "тот же конверт 0x15 с pinned = false снимает отметку"
        )
    )

    // Pin в таблице один (цель — заглушка): любая цель Pin матчится на него.
    fun rowOf(action: ModerationAction): ModerationActionRow? =
        ROWS.firstOrNull { row ->
            if (row.action is ModerationAction.Pin && action is ModerationAction.Pin) true
            else row.action == action
        }

    fun labelOf(action: ModerationAction): String =
        rowOf(action)?.label ?: error("действие вне единой таблицы модерации")

}