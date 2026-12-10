package spider.chat.domain

// Материализованный apply комнаты (C4, room-state-spec).
// Состояние — чистая функция множества записей комнаты; одинаковый набор записей
// даёт одинаковое состояние на всех устройствах.

// Ссылка на запись лога: пара (author_key, seq) по C1.
data class LogRef(val authorKeyHex: String, val seq: Long)

// Явный отказ по записи лога (C7): неразбираемый payload операции либо
// неизвестный код типа. Раньше такая запись молча выпадала из состояния,
// оставаясь в appliedRecords/lastApplied — отказ было не видно.
data class RejectedRecord(
    val ref: LogRef,
    val typeCode: Int,
    val reason: String
)

// Информация о муте участника.
data class MuteInfo(
    val authorKeyHex: String,
    val mutedAtMs: Long,
    val durationMs: Long,
    val reason: String?,
    val mutedBy: LogRef
)

// Информация о бане участника.
data class BanInfo(
    val authorKeyHex: String,
    val bannedAtMs: Long,
    val untilMs: Long?,
    val reason: String?,
    val bannedBy: LogRef
)

// Роль участника комнаты (room-state-spec §6). Имя — каноническая строка для JSON.
enum class RoomRole(val wireName: String) {
    OWNER("owner"),
    ADMIN("admin"),
    MODERATOR("moderator"),
    MEMBER("member"),
    BANNED("banned");

    companion object {
        // null — неизвестное имя роли (на валидации payload записи 0x06).
        fun fromWireName(name: String): RoomRole? = entries.firstOrNull { it.wireName == name }
    }
}

// Метаданные комнаты от последней применённой записи room_meta (C3 0x07).
data class RoomMeta(
    val name: String?,
    val avatarRef: String?,
    val appliedBy: LogRef
)

// Участие устройства в комнате: членство и роль из последней применённой записи.
data class MemberInfo(
    val authorKeyHex: String,
    val deviceKeyHex: String?,
    val joinedAtMs: Long,
    val joinedBy: LogRef
)

// Сообщение комнаты в состоянии apply. Поле editedPayloadBytes — payload последней
// применённой правки; deleted — факт последнего применённого удаления.
data class RoomMessage(
    val authorKeyHex: String,
    val seq: Long,
    val timestampMs: Long,
    val typeCode: Int,
    val payloadBytes: ByteArray,
    val editedPayloadBytes: ByteArray? = null,
    val deleted: Boolean = false,
    val lastEditBy: LogRef? = null,
    val lastDeleteBy: LogRef? = null
) {
    // Действующий payload сообщения с учётом правок.
    fun effectivePayload(): ByteArray = editedPayloadBytes ?: payloadBytes

    // data class сравнил бы ByteArray по ссылке; для сходимости состояний нужно
    // сравнение по содержимому.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RoomMessage) return false
        return authorKeyHex == other.authorKeyHex &&
            seq == other.seq &&
            timestampMs == other.timestampMs &&
            typeCode == other.typeCode &&
            payloadBytes.contentEquals(other.payloadBytes) &&
            deleted == other.deleted &&
            lastEditBy == other.lastEditBy &&
            lastDeleteBy == other.lastDeleteBy &&
            when {
                editedPayloadBytes == null && other.editedPayloadBytes == null -> true
                editedPayloadBytes == null || other.editedPayloadBytes == null -> false
                else -> editedPayloadBytes.contentEquals(other.editedPayloadBytes)
            }
    }

    override fun hashCode(): Int {
        var result = authorKeyHex.hashCode()
        result = 31 * result + seq.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + typeCode
        result = 31 * result + payloadBytes.contentHashCode()
        result = 31 * result + deleted.hashCode()
        result = 31 * result + (lastEditBy?.hashCode() ?: 0)
        result = 31 * result + (lastDeleteBy?.hashCode() ?: 0)
        result = 31 * result + (editedPayloadBytes?.contentHashCode() ?: 0)
        return result
    }}

// Состояние комнаты: сообщения, членство, роли, мета и отметка последней применённой записи.
data class RoomState(
    val roomIdHex: String,
    val messages: List<RoomMessage>,
    // Декодированные ссылки на медиа (C3 0x08) по записи лога (F-31): без них
    // вложение на приёме нечитаемо — payload остаётся сырыми байтами.
    val mediaRefs: Map<LogRef, MediaRefOp> = emptyMap(),
    val members: Map<String, MemberInfo>,
    val roles: Map<String, RoomRole>,
    val muted: Map<String, MuteInfo>,
    val banned: Map<String, BanInfo>,
    val meta: RoomMeta?,
    val lastApplied: LogRef?,
    val appliedRecords: Int,
    // Записи, отвергнутые при применении (C7): эффект не наложен, отказ явный.
    val rejected: List<RejectedRecord> = emptyList()
) {
    // Роли с учётом членства: ушедший участник роли не имеет.
    fun effectiveRoles(): Map<String, RoomRole> =
        roles.filterKeys { members.containsKey(it) }

    // Видимые сообщения: без удалённых, в порядке room-state-spec §4.
    fun visibleMessages(): List<RoomMessage> = messages.filterNot { it.deleted }

    // Действующий мут участника на момент nowMs; null — мута нет либо он истёк
    // (на самом сроке mutedAt + duration уже не действует). Срок считается
    // насыщающим сложением — крайние timestamp не заворачиваются (прецедент
    // дедлайна лайвнесса group-epoch-state §9).
    fun activeMute(authorKeyHex: String, nowMs: Long): MuteInfo? {
        val mute = muted[authorKeyHex] ?: return null
        return if (nowMs < saturatingAdd(mute.mutedAtMs, mute.durationMs)) mute else null
    }

    // Действующий бан участника на момент nowMs; untilMs = null — бессрочный.
    fun activeBan(authorKeyHex: String, nowMs: Long): BanInfo? {
        val ban = banned[authorKeyHex] ?: return null
        val until = ban.untilMs ?: return ban
        return if (nowMs < until) ban else null
    }

    // Сложение с насыщением на краю i64 вместо заворота знака.
    private fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        val overflow = (a xor sum) and (b xor sum) < 0
        return if (overflow) Long.MAX_VALUE else sum
    }

    companion object {
        fun empty(roomIdHex: String): RoomState = RoomState(
            roomIdHex = roomIdHex,
            messages = emptyList(),
            members = emptyMap(),
            roles = emptyMap(),
            muted = emptyMap(),
            banned = emptyMap(),
            meta = null,
            lastApplied = null,
            appliedRecords = 0,
            rejected = emptyList()
        )
    }
}
