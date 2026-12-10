package spider.chat.domain

// Системные события комнаты (Ф4): first-class доменная модель, выводимая из лога
// конвертов (а не ad-hoc строки в клиентах). События следуют за записями лога в том
// же глобальном порядке применения, что и RoomEngine (timestamp, author_key, seq),
// поэтому порядок получения записей и пропуски (gaps) на список событий не влияют.
// Модерационные события эмитятся только для эффективных операций — с тем же правилом
// прав, что и в состоянии (OWNER/ADMIN/MODERATOR), чтобы событие не расходилось с состоянием.

enum class RoomEventKind {
    MEMBER_JOINED,
    MEMBER_LEFT,
    ROLE_CHANGED,
    MUTE_APPLIED,
    MUTE_LIFTED,
    MEMBER_KICKED,
    BAN_APPLIED
}

sealed interface RoomEvent {
    val kind: RoomEventKind
    // Время записи-источника (глобальный порядок событий — по нему сортировка при выводе).
    val atMs: Long
    // Автор записи, породившей событие.
    val by: LogRef

    data class MemberJoined(
        val memberKeyHex: String,
        override val atMs: Long,
        override val by: LogRef
    ) : RoomEvent {
        override val kind = RoomEventKind.MEMBER_JOINED
    }

    data class MemberLeft(
        val memberKeyHex: String,
        val reason: String?,
        override val atMs: Long,
        override val by: LogRef
    ) : RoomEvent {
        override val kind = RoomEventKind.MEMBER_LEFT
    }

    data class RoleChanged(
        val targetKeyHex: String,
        val role: RoomRole,
        override val atMs: Long,
        override val by: LogRef
    ) : RoomEvent {
        override val kind = RoomEventKind.ROLE_CHANGED
    }

    data class MuteApplied(
        val targetKeyHex: String,
        val durationMs: Long,
        val reason: String?,
        override val atMs: Long,
        override val by: LogRef
    ) : RoomEvent {
        override val kind = RoomEventKind.MUTE_APPLIED
    }

    data class MuteLifted(
        val targetKeyHex: String,
        override val atMs: Long,
        override val by: LogRef
    ) : RoomEvent {
        override val kind = RoomEventKind.MUTE_LIFTED
    }

    data class MemberKicked(
        val targetKeyHex: String,
        val reason: String?,
        override val atMs: Long,
        override val by: LogRef
    ) : RoomEvent {
        override val kind = RoomEventKind.MEMBER_KICKED
    }

    data class BanApplied(
        val targetKeyHex: String,
        val untilMs: Long?, // null — бессрочно
        val reason: String?,
        override val atMs: Long,
        override val by: LogRef
    ) : RoomEvent {
        override val kind = RoomEventKind.BAN_APPLIED
    }
}

// Вывод событий комнаты из её записей лога. Чистая функция набора записей:
// одинаковый набор -> одинаковый список событий на любом устройстве.

// События плюс структурные отказы (C7) по тем же записям: отказ по payload виден
// вызывающему рядом с событиями, а не исчезает молча (INV-14).
data class RoomEventsResult(
    val events: List<RoomEvent>,
    val refusals: List<RejectedRecord>
)

object RoomEventLog {

    fun events(roomIdHex: String, records: Collection<StoredEnvelope>): List<RoomEvent> =
        eventsWithRefusals(roomIdHex, records).events

    // Тот же детерминированный вывод, что и RoomEngine.compute: разбор payload до
    // проверки права, поэтому структурный отказ (C7) виден и для неправомочной
    // записи, а игнор по авторизации остаётся тихим (§6 спеки).
    fun eventsWithRefusals(
        roomIdHex: String,
        records: Collection<StoredEnvelope>
    ): RoomEventsResult {
        val own = records
            .filter { it.roomIdHex == roomIdHex }
            .sortedWith(compareBy({ it.timestampMs }, { it.authorKeyHex }, { it.seq }))
        val roles = mutableMapOf<String, RoomRole>()
        val out = mutableListOf<RoomEvent>()
        val refusals = mutableListOf<RejectedRecord>()
        fun refuse(record: StoredEnvelope, error: CoreError) {
            refusals += RejectedRecord(
                LogRef(record.authorKeyHex, record.seq),
                record.typeCode,
                error.message
            )
        }
        for (r in own) {
            val ref = LogRef(r.authorKeyHex, r.seq)
            when (EnvelopeType.fromCode(r.typeCode)) {
                EnvelopeType.JOIN -> {
                    // Автор join — заявитель; payload несёт ключ устройства.
                    out += RoomEvent.MemberJoined(r.authorKeyHex, r.timestampMs, ref)
                }
                EnvelopeType.LEAVE -> {
                    // Членство снимается по автору (§5): событие выводится всегда,
                    // неразбираемая причина даёт отказ рядом с ним (C7).
                    when (val op = decode(r) { RoomOpsCodec.decodeLeave(it) }) {
                        is DomainResult.Success ->
                            out += RoomEvent.MemberLeft(r.authorKeyHex, op.value.reason, r.timestampMs, ref)
                        is DomainResult.Error -> {
                            refuse(r, op.error)
                            out += RoomEvent.MemberLeft(r.authorKeyHex, null, r.timestampMs, ref)
                        }
                    }
                }
                EnvelopeType.ROLE -> {
                    // Та же матрица, что в RoomEngine: bootstrap или роль модератора.
                    val op = when (val d = decode(r) { RoomOpsCodec.decodeRole(it) }) {
                        is DomainResult.Success -> d.value
                        is DomainResult.Error -> {
                            refuse(r, d.error)
                            continue
                        }
                    }
                    if (!RoleAuthorization.canChangeRole(roles[r.authorKeyHex], roles.isNotEmpty())) continue
                    roles[op.targetAuthorKeyHex] = op.role
                    out += RoomEvent.RoleChanged(op.targetAuthorKeyHex, op.role, r.timestampMs, ref)
                }
                EnvelopeType.MUTE -> {
                    val op = when (val d = decode(r) { RoomOpsCodec.decodeMute(it) }) {
                        is DomainResult.Success -> d.value
                        is DomainResult.Error -> {
                            refuse(r, d.error)
                            continue
                        }
                    }
                    if (!RoleAuthorization.canModerate(roles[r.authorKeyHex])) continue
                    out += if (op.durationMs == 0L) {
                        RoomEvent.MuteLifted(op.targetAuthorKeyHex, r.timestampMs, ref)
                    } else {
                        RoomEvent.MuteApplied(op.targetAuthorKeyHex, op.durationMs, op.reason, r.timestampMs, ref)
                    }
                }
                EnvelopeType.KICK -> {
                    val op = when (val d = decode(r) { RoomOpsCodec.decodeKick(it) }) {
                        is DomainResult.Success -> d.value
                        is DomainResult.Error -> {
                            refuse(r, d.error)
                            continue
                        }
                    }
                    if (!RoleAuthorization.canModerate(roles[r.authorKeyHex])) continue
                    out += RoomEvent.MemberKicked(op.targetAuthorKeyHex, op.reason, r.timestampMs, ref)
                }
                EnvelopeType.BAN -> {
                    val op = when (val d = decode(r) { RoomOpsCodec.decodeBan(it) }) {
                        is DomainResult.Success -> d.value
                        is DomainResult.Error -> {
                            refuse(r, d.error)
                            continue
                        }
                    }
                    if (!RoleAuthorization.canModerate(roles[r.authorKeyHex])) continue
                    out += RoomEvent.BanApplied(op.targetAuthorKeyHex, op.untilMs, op.reason, r.timestampMs, ref)
                }
                else -> Unit // контент и прочие типы системных событий не порождают
            }
        }
        return RoomEventsResult(out.toList(), refusals.toList())
    }

    private fun <T> decode(record: StoredEnvelope, decoder: (ByteArray) -> DomainResult<T>): DomainResult<T> =
        decoder(record.payloadBytes)
}

// Каноническая подпись системного события — единый rendering input для обоих
// клиентов: клиент рендерит kind (иконка/цвет) и caption() (текст), сам не форматирует.
fun RoomEvent.caption(): String {
    val short = when (this) {
        is RoomEvent.MemberJoined -> memberKeyHex
        is RoomEvent.MemberLeft -> memberKeyHex
        is RoomEvent.RoleChanged -> targetKeyHex
        is RoomEvent.MuteApplied -> targetKeyHex
        is RoomEvent.MuteLifted -> targetKeyHex
        is RoomEvent.MemberKicked -> targetKeyHex
        is RoomEvent.BanApplied -> targetKeyHex
    }.take(8)
    return when (this) {
        is RoomEvent.MemberJoined -> "Устройство $short присоединилось к комнате"
        is RoomEvent.MemberLeft -> "Устройство $short покинуло комнату"
        is RoomEvent.RoleChanged -> "Устройство $short: роль ${role.wireName}"
        is RoomEvent.MuteApplied -> "Устройство $short заглушено на $durationMs мс"
        is RoomEvent.MuteLifted -> "Мут с устройства $short снят"
        is RoomEvent.MemberKicked -> "Устройство $short исключено из комнаты"
        is RoomEvent.BanApplied ->
            if (untilMs == null) "Устройство $short заблокировано бессрочно"
            else "Устройство $short заблокировано до $untilMs"
    }
}
