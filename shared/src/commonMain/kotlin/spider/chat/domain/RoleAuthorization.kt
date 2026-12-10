package spider.chat.domain

// Единая матрица авторизации ролей (Ф4): один источник правды для отправного пути
// (клиент проверяет до постановки конверта в outbox) и для применяющего пути
// (RoomEngine/RoomEventLog проверяют по той же функции) — расхождение невозможно
// по построению. Семантика по moderation.md и room-state-spec §6:
// - модерация (mute/kick/ban): только OWNER/ADMIN/MODERATOR; ранг цели не ограничивает
//   (в контракте C3 v2.1 ограничение по цели не задано — OPEN у владельца);
// - назначение роли (0x06): самоназначение допустимо для owner/admin/moderator;
//   bootstrap — первое назначение при пустом наборе ролей комнаты разрешено, чтобы
//   комната могла быть создана; дальше назначать роли могут только OWNER/ADMIN/MODERATOR.
//   Это закрывает эскалацию: участник не может сам повысить себе роль после bootstrap,
//   а чужой role-конверт не переигрывается — автор привязан подписью C1, дедуп по
//   (author_key, seq) отсекает replay как дубль/конфликт.
object RoleAuthorization {

    val MODERATION_ROLES: Set<RoomRole> =
        setOf(RoomRole.OWNER, RoomRole.ADMIN, RoomRole.MODERATOR)

    // Может ли роль применить модерацию (независимо от ранга цели).
    fun canModerate(actorRole: RoomRole?): Boolean = actorRole in MODERATION_ROLES

    // Полная клетка матрицы: actor x action x target. Сейчас verdict зависит только от
    // роли актора (см. семантику выше); targetRole в сигнатуре — чтобы правило по
    // ранту цели, если владелец его введёт, менялось в одной точке.
    fun canApply(
        actorRole: RoomRole?,
        action: ModerationAction,
        targetRole: RoomRole?
    ): Boolean = canModerate(actorRole)

    // Может ли автор назначить роль. rolesAssigned — в комнате уже есть назначенные
    // роли (bootstrap пройден). До bootstrap первое назначение разрешено.
    fun canChangeRole(actorRole: RoomRole?, rolesAssigned: Boolean): Boolean =
        !rolesAssigned || canModerate(actorRole)
}
