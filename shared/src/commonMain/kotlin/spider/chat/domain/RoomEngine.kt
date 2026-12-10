package spider.chat.domain

// Детерминированный apply комнаты (C4, room-state-spec).
// compute() — чистая функция множества записей комнаты: порядок передачи записей
// движку на состояние не влияет (тест сходимости в RoomEngineTest).

class RoomEngine(val roomIdHex: String) {

    // Глобальный порядок применения (room-state-spec §2).
    private val applicationOrder =
        compareBy<StoredEnvelope>({ it.timestampMs }, { it.authorKeyHex }, { it.seq })

    // Порядок сообщений: по логу автора — автор лексиграфически, внутри рост seq (§4).
    private val messageOrder = compareBy<RoomMessage>({ it.authorKeyHex }, { it.seq })

    // Проверка права автора на модерацию по текущему состоянию ролей — единая
    // матрица RoleAuthorization (та же, что на отправном пути у клиентов).
    private fun canModerate(authorKeyHex: String, roles: Map<String, RoomRole>): Boolean =
        RoleAuthorization.canModerate(roles[authorKeyHex])

    // Считает состояние комнаты с нуля по полному набору её записей.
    // Записи чужих комнат игнорируются; порядок records не важен.
    fun compute(records: Collection<StoredEnvelope>): RoomState {
        val own = records.filter { it.roomIdHex == roomIdHex }

        // Явные отказы (C7): запись учтена в appliedRecords, но эффект не наложен —
        // причина видна вызывающему, а не исчезает молча.
        val rejected = mutableListOf<RejectedRecord>()
        val content = LinkedHashMap<Pair<String, Long>, RoomMessage>()
        // Декодированные ссылки на медиа (C3 0x08): путь приёма обязан разбирать
        // payload, иначе вложение нечитаемо получателем (F-31).
        val mediaRefs = LinkedHashMap<LogRef, MediaRefOp>()
        val members = LinkedHashMap<String, MemberInfo>()
        val roles = LinkedHashMap<String, RoomRole>()
        val muted = LinkedHashMap<String, MuteInfo>()
        val banned = LinkedHashMap<String, BanInfo>()
        var meta: RoomMeta? = null
        var lastApplied: LogRef? = null
        var appliedCount = 0

        for (record in own.sortedWith(applicationOrder)) {
            val ref = LogRef(record.authorKeyHex, record.seq)
            appliedCount++
            lastApplied = ref

            when (EnvelopeType.fromCode(record.typeCode)) {
                EnvelopeType.MESSAGE ->
                    content[ref.authorKeyHex to ref.seq] = RoomMessage(
                        authorKeyHex = record.authorKeyHex,
                        seq = record.seq,
                        timestampMs = record.timestampMs,
                        typeCode = record.typeCode,
                        payloadBytes = record.payloadBytes
                    )

                // media_ref: запись попадает в контент как сообщение (порядок и
                // дедуп общие), а payload дополнительно декодируется в mediaRefs.
                // Мусор в payload — no-op для ссылки (§5 спеки), контент не портим.
                EnvelopeType.MEDIA_REF -> {
                    content[ref.authorKeyHex to ref.seq] = RoomMessage(
                        authorKeyHex = record.authorKeyHex,
                        seq = record.seq,
                        timestampMs = record.timestampMs,
                        typeCode = record.typeCode,
                        payloadBytes = record.payloadBytes
                    )
                    val op = decode(record) { RoomOpsCodec.decodeMediaRef(it) }
                    if (op != null) mediaRefs[ref] = op
                }

                EnvelopeType.EDIT -> applyEdit(record, ref, content, rejected)
                EnvelopeType.DELETE -> applyDelete(record, ref, content, rejected)
                EnvelopeType.JOIN -> applyJoin(record, ref, members, rejected)
                // leave: членство снимается по автору записи (§5); payload несёт причину —
                // неразбираемая причина даёт явный отказ (C7), на эффект она не влияет.
                EnvelopeType.LEAVE -> {
                    decode(record, rejected) { RoomOpsCodec.decodeLeave(it) }
                    members.remove(record.authorKeyHex)
                }
                EnvelopeType.ROLE -> applyRole(record, roles, rejected)
                EnvelopeType.ROOM_META -> applyRoomMeta(record, meta, rejected) { meta = it }
                EnvelopeType.MUTE -> applyMute(record, ref, roles, muted, rejected)
                EnvelopeType.KICK -> applyKick(record, ref, roles, members, rejected)
                EnvelopeType.BAN -> applyBan(record, ref, roles, banned, rejected)
                // call_signal и device_link состояние комнаты не меняют (§1 спеки);
                // epoch_keys — групповое состояние эпох, считается отдельно в
                // RoomReceivePath.groupState (GroupEpochState), в RoomState не входит.
                // pin (0x15, C3 v2.2): отметка pinned живёт в ModerationState ядра;
                // в RoomState поля pinned пока нет — запись принимается без эффекта.
                EnvelopeType.CALL_SIGNAL, EnvelopeType.DEVICE_LINK,
                EnvelopeType.EPOCH_KEYS, EnvelopeType.PIN -> Unit
                null -> rejected += RejectedRecord(
                    ref,
                    record.typeCode,
                    "неизвестный код типа 0x${record.typeCode.toString(16)}"
                )
            }
        }

        return RoomState(
            roomIdHex = roomIdHex,
            messages = content.values.sortedWith(messageOrder),
            mediaRefs = mediaRefs.toMap(),
            members = members.toMap(),
            roles = roles.toMap(),
            muted = muted.toMap(),
            banned = banned.toMap(),
            meta = meta,
            lastApplied = lastApplied,
            appliedRecords = appliedCount,
            rejected = rejected.toList()
        )
    }

    // Правка и удаление неизвестной цели — no-op (§5 спеки): докачка пропусков
    // не должна портить состояние.
    private fun applyEdit(
        record: StoredEnvelope,
        ref: LogRef,
        content: LinkedHashMap<Pair<String, Long>, RoomMessage>,
        rejected: MutableList<RejectedRecord>
    ) {
        val op = decode(record, rejected) { RoomOpsCodec.decodeEdit(it) } ?: return
        val key = op.targetAuthorKeyHex to op.targetSeq
        val target = content[key] ?: return
        // Последняя по порядку применения побеждает.
        content[key] =
            target.copy(editedPayloadBytes = op.newPayload, lastEditBy = ref)
    }

    private fun applyDelete(
        record: StoredEnvelope,
        ref: LogRef,
        content: LinkedHashMap<Pair<String, Long>, RoomMessage>,
        rejected: MutableList<RejectedRecord>
    ) {
        val op = decode(record, rejected) { RoomOpsCodec.decodeDelete(it) } ?: return
        val key = op.targetAuthorKeyHex to op.targetSeq
        val target = content[key] ?: return
        // Удаление не снимает правку: effectivePayload у удалённого не читается.
        content[key] = target.copy(deleted = true, lastDeleteBy = ref)
    }

    private fun applyJoin(
        record: StoredEnvelope,
        ref: LogRef,
        members: LinkedHashMap<String, MemberInfo>,
        rejected: MutableList<RejectedRecord>
    ) {
        val op = decode(record, rejected) { RoomOpsCodec.decodeJoin(it) } ?: return
        // Повторный join обновляет данные устройства, членство сохраняется.
        members[record.authorKeyHex] = MemberInfo(
            authorKeyHex = record.authorKeyHex,
            deviceKeyHex = op.deviceKeyHex,
            joinedAtMs = record.timestampMs,
            joinedBy = ref
        )
    }

    // Роль и мета: последняя по порядку применения побеждает. Назначение роли
    // авторизовано той же матрицей (RoleAuthorization.canChangeRole): после
    // bootstrap роли назначают только OWNER/ADMIN/MODERATOR — эскалации
    // самоназначением нет; до bootstrap разрешено первое назначение.
    private fun applyRole(
        record: StoredEnvelope,
        roles: LinkedHashMap<String, RoomRole>,
        rejected: MutableList<RejectedRecord>
    ) {
        // Разбор payload идёт до проверки права: структурный отказ (C7) виден независимо
        // от авторизации, неправомочное назначение игнорируется по матрице (§6).
        val op = decode(record, rejected) { RoomOpsCodec.decodeRole(it) } ?: return
        if (!RoleAuthorization.canChangeRole(roles[record.authorKeyHex], roles.isNotEmpty())) return
        roles[op.targetAuthorKeyHex] = op.role
    }

    // Мета комнаты (§5 спеки): отсутствие поля означает «не меняется», пустое значение —
    // очистку. Правка имени не сбрасывает аватар и наоборот; запись без полей — no-op.
    private fun applyRoomMeta(
        record: StoredEnvelope,
        current: RoomMeta?,
        rejected: MutableList<RejectedRecord>,
        apply: (RoomMeta?) -> Unit
    ) {
        val op = decode(record, rejected) { RoomOpsCodec.decodeRoomMeta(it) } ?: return
        if (op.name == null && op.avatarRef == null) return
        apply(
            RoomMeta(
                name = op.name ?: current?.name,
                avatarRef = op.avatarRef ?: current?.avatarRef,
                appliedBy = LogRef(record.authorKeyHex, record.seq)
            )
        )
    }

    // Мут: только модератор может мутить. durationMs = 0 — снять мут.
    // Последняя по порядку применения побеждает.
    private fun applyMute(
        record: StoredEnvelope,
        ref: LogRef,
        roles: Map<String, RoomRole>,
        muted: LinkedHashMap<String, MuteInfo>,
        rejected: MutableList<RejectedRecord>
    ) {
        // Разбор payload до проверки права — как у роли: отказ по структуре (C7)
        // виден всегда, игнор по авторизации остаётся тихим по §6 спеки.
        val op = decode(record, rejected) { RoomOpsCodec.decodeMute(it) } ?: return
        if (!canModerate(record.authorKeyHex, roles)) return
        if (op.durationMs == 0L) {
            muted.remove(op.targetAuthorKeyHex)
        } else {
            muted[op.targetAuthorKeyHex] = MuteInfo(
                authorKeyHex = op.targetAuthorKeyHex,
                mutedAtMs = record.timestampMs,
                durationMs = op.durationMs,
                reason = op.reason,
                mutedBy = ref
            )
        }
    }

    // Кик: только модератор может кикать. Удаляет членство цели.
    private fun applyKick(
        record: StoredEnvelope,
        ref: LogRef,
        roles: Map<String, RoomRole>,
        members: LinkedHashMap<String, MemberInfo>,
        rejected: MutableList<RejectedRecord>
    ) {
        val op = decode(record, rejected) { RoomOpsCodec.decodeKick(it) } ?: return
        if (!canModerate(record.authorKeyHex, roles)) return
        members.remove(op.targetAuthorKeyHex)
    }

    // Бан: только модератор может банить. untilMs = null — бессрочно.
    // Последняя по порядку применения побеждает.
    private fun applyBan(
        record: StoredEnvelope,
        ref: LogRef,
        roles: Map<String, RoomRole>,
        banned: LinkedHashMap<String, BanInfo>,
        rejected: MutableList<RejectedRecord>
    ) {
        val op = decode(record, rejected) { RoomOpsCodec.decodeBan(it) } ?: return
        if (!canModerate(record.authorKeyHex, roles)) return
        banned[op.targetAuthorKeyHex] = BanInfo(
            authorKeyHex = op.targetAuthorKeyHex,
            bannedAtMs = record.timestampMs,
            untilMs = op.untilMs,
            reason = op.reason,
            bannedBy = ref
        )
    }

    // Декодирование payload: мусор в порядке операции — BadEnvelope, применение
    // такой записи пропускается (состояние не портим, отказ виден вызывающему).
    // Перегрузка без реестра отказов — только media_ref: по §5 спеки неразбираемый
    // payload это no-op для ссылки, а контент записи при этом применяется.
    private fun <T> decode(record: StoredEnvelope, decoder: (ByteArray) -> DomainResult<T>): T? =
        when (val result = decoder(record.payloadBytes)) {
            is DomainResult.Success -> result.value
            is DomainResult.Error -> null
        }

    private fun <T> decode(
        record: StoredEnvelope,
        rejected: MutableList<RejectedRecord>,
        decoder: (ByteArray) -> DomainResult<T>
    ): T? =
        when (val result = decoder(record.payloadBytes)) {
            is DomainResult.Success -> result.value
            is DomainResult.Error -> {
                rejected += RejectedRecord(
                    LogRef(record.authorKeyHex, record.seq),
                    record.typeCode,
                    result.error.message
                )
                null
            }
        }
}
