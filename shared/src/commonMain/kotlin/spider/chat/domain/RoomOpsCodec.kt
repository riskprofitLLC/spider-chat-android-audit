package spider.chat.domain

// Раскладки payload порядковых операций комнаты (room-state-spec §5).
// Декодирование строгое: мусор в payload не молчит, а даёт BadEnvelope (C7).

// Правка сообщения: цель + новый payload.
data class EditOp(val targetAuthorKeyHex: String, val targetSeq: Long, val newPayload: ByteArray)

// Удаление сообщения: цель.
data class DeleteOp(val targetAuthorKeyHex: String, val targetSeq: Long)

// Вход участника: ключ устройства заявителя (автор записи).
data class JoinOp(val deviceKeyHex: String)

// Выход участника с причиной (может быть пустой).
data class LeaveOp(val reason: String)

// Назначение роли цели.
data class RoleOp(val targetAuthorKeyHex: String, val role: RoomRole)

// Мета комнаты; null-поле означает «не меняется».
data class RoomMetaOp(val name: String?, val avatarRef: String?)

// Модерация комнаты (C3 0x11–0x13).
// Mute: срок в мс и причина; 0 срок = снять мут.
data class MuteOp(
    val targetAuthorKeyHex: String,
    val durationMs: Long,
    val reason: String?
)
// Kick: исключение из комнаты с причиной.
data class KickOp(
    val targetAuthorKeyHex: String,
    val reason: String?
)
// Ban: блокировка до joining; untilMs = null — бессрочно.
data class BanOp(
    val targetAuthorKeyHex: String,
    val untilMs: Long?,
    val reason: String?
)
// Pin: закрепление сообщения (C3 v2.2, 0x15); pinned = false снимает отметку.
data class PinOp(
    val authorKeyHex: String,
    val seq: Long,
    val pinned: Boolean
)

// Ссылка на медиа (C3 0x08 media_ref): чанки передаются отдельным каналом,
// в конверте остаётся только ссылка с хешем whole-файла для верификации.
data class MediaRefOp(
    val mediaIdHex: String,
    val transferId: String,
    val fileName: String?,
    val mimeType: String?,
    val totalSizeBytes: Long,
    val totalChunks: Int,
    val finalHashHex: String?
)

// Сигналинг звонка (C3 0x09 call_signal, раскладка call-signaling-spec v1.2).
enum class CallSignalKind(val code: Int) {
    OFFER(0x01),
    ANSWER(0x02),
    ICE_CANDIDATE(0x03),
    // Завершение звонка любой стороной (C3 v2.2).
    BYE(0x05),
    // Отклонение входящего вызова (C3 v2.2).
    DECLINE(0x06);

    companion object {
        fun fromCode(code: Int): CallSignalKind? = entries.firstOrNull { it.code == code }
    }
}

// Тело кадра звонка по подтипу.
sealed interface CallSignalBody {
    data class Offer(val sdp: String) : CallSignalBody
    data class Answer(val sdp: String) : CallSignalBody
    data class IceCandidate(
        val candidate: String,
        val sdpMid: String,
        val sdpMLineIndex: Int
    ) : CallSignalBody
    // Кадры bye/decline тела не несут (call-signaling-spec v1.2).
    data object Empty : CallSignalBody
}

// Кадр сигналинга звонка.
data class CallSignalOp(
    val version: Int,
    val kind: CallSignalKind,
    val sessionIdHex: String,
    val seq: Long,
    val body: CallSignalBody
)

object RoomOpsCodec {

    // Версия кадра сигналинга звонка (call-signaling-spec v1): одна точка на
    // порт, клиенты и ядро вместо локальных копий константы.
    const val CALL_SIGNAL_VERSION = 1

    const val KEY_SIZE = 32
    private const val LEN_SIZE = 2

    // --- кодирование ---

    fun encodeEdit(op: EditOp): ByteArray {
        val key = hexToBytes(op.targetAuthorKeyHex)
        require(key.size == KEY_SIZE) { "target key must be 32 bytes" }
        return key + seqLe(op.targetSeq) + op.newPayload
    }

    fun encodeDelete(op: DeleteOp): ByteArray {
        val key = hexToBytes(op.targetAuthorKeyHex)
        require(key.size == KEY_SIZE) { "target key must be 32 bytes" }
        return key + seqLe(op.targetSeq)
    }

    fun encodeJoin(op: JoinOp): ByteArray {
        val key = hexToBytes(op.deviceKeyHex)
        require(key.size == KEY_SIZE) { "device key must be 32 bytes" }
        return key
    }

    fun encodeLeave(op: LeaveOp): ByteArray {
        val reason = op.reason.toByteArray(Charsets.UTF_8)
        require(reason.size <= 0xFFFF) { "reason too long" }
        return lenLe(reason.size) + reason
    }

    fun encodeRole(op: RoleOp): ByteArray {
        val key = hexToBytes(op.targetAuthorKeyHex)
        require(key.size == KEY_SIZE) { "target key must be 32 bytes" }
        val name = op.role.wireName.toByteArray(Charsets.UTF_8)
        return key + lenLe(name.size) + name
    }

    // Мета: только заполненные поля; null-поле не сериализуется.
    fun encodeRoomMeta(op: RoomMetaOp): ByteArray {
        val name = op.name?.toByteArray(Charsets.UTF_8)
        val avatar = op.avatarRef?.toByteArray(Charsets.UTF_8)
        require((name?.size ?: 0) <= 0xFFFF && (avatar?.size ?: 0) <= 0xFFFF) { "meta too long" }
        val out = mutableListOf<Byte>()
        if (name != null) {
            out.addAll(lenLe(name.size).toList())
            out.addAll(name.toList())
        }
        if (avatar != null) {
            out.addAll(lenLe(avatar.size).toList())
            out.addAll(avatar.toList())
        }
        return out.toByteArray()
    }

    // --- модерация (0x11 mute, 0x12 kick, 0x13 ban) ---

    fun encodeMute(op: MuteOp): ByteArray {
        val key = hexToBytes(op.targetAuthorKeyHex)
        require(key.size == KEY_SIZE) { "target key must be 32 bytes" }
        require(op.durationMs >= 0L) { "mute duration must not be negative" }
        val reason = (op.reason ?: "").toByteArray(Charsets.UTF_8)
        require(reason.size <= 0xFFFF) { "reason too long" }
        return key +
            ByteArray(8) { ((op.durationMs shr (it * 8)) and 0xFF).toByte() } +
            lenLe(reason.size) + reason
    }

    fun encodeKick(op: KickOp): ByteArray {
        val key = hexToBytes(op.targetAuthorKeyHex)
        require(key.size == KEY_SIZE) { "target key must be 32 bytes" }
        val reason = (op.reason ?: "").toByteArray(Charsets.UTF_8)
        require(reason.size <= 0xFFFF) { "reason too long" }
        return key + lenLe(reason.size) + reason
    }

    fun encodeBan(op: BanOp): ByteArray {
        val key = hexToBytes(op.targetAuthorKeyHex)
        require(key.size == KEY_SIZE) { "target key must be 32 bytes" }
        val until = op.untilMs ?: -1L
        val reason = (op.reason ?: "").toByteArray(Charsets.UTF_8)
        require(reason.size <= 0xFFFF) { "reason too long" }
        return key +
            ByteArray(8) { ((until shr (it * 8)) and 0xFF).toByte() } +
            lenLe(reason.size) + reason
    }

    // pin (0x15): author_key(32) || seq u64 LE || pinned u8 (1 — закрепить, 0 — снять).
    fun encodePin(op: PinOp): ByteArray {
        val key = hexToBytes(op.authorKeyHex)
        require(key.size == KEY_SIZE) { "author key must be 32 bytes" }
        return key + seqLe(op.seq) + byteArrayOf(if (op.pinned) 1 else 0)
    }

    // --- декодирование ---

    fun decodeEdit(payload: ByteArray): DomainResult<EditOp> {
        if (payload.size < KEY_SIZE + 8) return bad("edit: короткий payload")
        val key = payload.copyOfRange(0, KEY_SIZE)
        val seq = readSeqLe(payload, KEY_SIZE)
        val newPayload = payload.copyOfRange(KEY_SIZE + 8, payload.size)
        return DomainResult.Success(EditOp(bytesToHex(key), seq, newPayload))
    }

    fun decodeDelete(payload: ByteArray): DomainResult<DeleteOp> {
        if (payload.size != KEY_SIZE + 8) return bad("delete: ожидается 40 байт")
        val key = payload.copyOfRange(0, KEY_SIZE)
        return DomainResult.Success(DeleteOp(bytesToHex(key), readSeqLe(payload, KEY_SIZE)))
    }

    fun decodeJoin(payload: ByteArray): DomainResult<JoinOp> {
        if (payload.size != KEY_SIZE) return bad("join: ожидается 32 байта")
        return DomainResult.Success(JoinOp(bytesToHex(payload)))
    }

    fun decodeLeave(payload: ByteArray): DomainResult<LeaveOp> {
        if (payload.size < LEN_SIZE) return bad("leave: короткий payload")
        val len = readLenLe(payload, 0)
        if (payload.size != LEN_SIZE + len) return bad("leave: длина причины не сходится")
        val reason = payload.copyOfRange(LEN_SIZE, payload.size).toString(Charsets.UTF_8)
        return DomainResult.Success(LeaveOp(reason))
    }

    fun decodeRole(payload: ByteArray): DomainResult<RoleOp> {
        if (payload.size < KEY_SIZE + LEN_SIZE) return bad("role: короткий payload")
        val key = payload.copyOfRange(0, KEY_SIZE)
        val len = readLenLe(payload, KEY_SIZE)
        if (payload.size != KEY_SIZE + LEN_SIZE + len) return bad("role: длина имени не сходится")
        val name = payload.copyOfRange(KEY_SIZE + LEN_SIZE, payload.size).toString(Charsets.UTF_8)
        val role = RoomRole.fromWireName(name) ?: return bad("role: неизвестная роль '$name'")
        return DomainResult.Success(RoleOp(bytesToHex(key), role))
    }

    // Мета читается позиционно: заполненные поля идут в порядке name, avatar;
    fun decodeRoomMeta(payload: ByteArray): DomainResult<RoomMetaOp> {
        var offset = 0
        var name: String? = null
        var avatar: String? = null
        if (offset + LEN_SIZE <= payload.size) {
            val len = readLenLe(payload, offset)
            offset += LEN_SIZE
            if (offset + len > payload.size) return bad("room_meta: длина имени не сходится")
            name = payload.copyOfRange(offset, offset + len).toString(Charsets.UTF_8)
            offset += len
        }
        if (offset + LEN_SIZE <= payload.size) {
            val len = readLenLe(payload, offset)
            offset += LEN_SIZE
            if (offset + len > payload.size) return bad("room_meta: длина аватара не сходится")
            avatar = payload.copyOfRange(offset, offset + len).toString(Charsets.UTF_8)
            offset += len
        }
        if (offset != payload.size) return bad("room_meta: лишние байты в payload")
        return DomainResult.Success(RoomMetaOp(name, avatar))
    }

    fun decodeMute(payload: ByteArray): DomainResult<MuteOp> {
        if (payload.size < KEY_SIZE + 8 + LEN_SIZE) return bad("mute: короткий payload")
        val key = payload.copyOfRange(0, KEY_SIZE)
        var offset = KEY_SIZE
        var durationMs = 0L
        for (i in 0 until 8) {
            durationMs = durationMs or ((payload[offset + i].toLong() and 0xFF) shl (i * 8))
        }
        offset += 8
        if (durationMs < 0L) return bad("mute: отрицательный срок")
        if (offset + LEN_SIZE > payload.size) return bad("mute: длина причины не сходится")
        val len = readLenLe(payload, offset)
        offset += LEN_SIZE
        if (payload.size != offset + len) return bad("mute: длина причины не совпадает с payload")
        val reason = payload.copyOfRange(offset, offset + len).toString(Charsets.UTF_8).takeIf { it.isNotEmpty() }
        return DomainResult.Success(MuteOp(bytesToHex(key), durationMs, reason))
    }

    fun decodeKick(payload: ByteArray): DomainResult<KickOp> {
        if (payload.size < KEY_SIZE + LEN_SIZE) return bad("kick: короткий payload")
        val key = payload.copyOfRange(0, KEY_SIZE)
        var offset = KEY_SIZE
        if (offset + LEN_SIZE > payload.size) return bad("kick: длина причины не сходится")
        val len = readLenLe(payload, offset)
        offset += LEN_SIZE
        if (payload.size != offset + len) return bad("kick: длина причины не совпадает с payload")
        val reason = payload.copyOfRange(offset, offset + len).toString(Charsets.UTF_8).takeIf { it.isNotEmpty() }
        return DomainResult.Success(KickOp(bytesToHex(key), reason))
    }

    fun decodePin(payload: ByteArray): DomainResult<PinOp> {
        if (payload.size != KEY_SIZE + 8 + 1) return bad("pin: ожидается 41 байт")
        val key = payload.copyOfRange(0, KEY_SIZE)
        val seq = readSeqLe(payload, KEY_SIZE)
        val pinned = when (payload[KEY_SIZE + 8].toInt()) {
            1 -> true
            0 -> false
            else -> return bad("pin: флаг закрепления вне {0,1}")
        }
        return DomainResult.Success(PinOp(bytesToHex(key), seq, pinned))
    }

    fun decodeBan(payload: ByteArray): DomainResult<BanOp> {
        if (payload.size < KEY_SIZE + 8 + LEN_SIZE) return bad("ban: короткий payload")
        val key = payload.copyOfRange(0, KEY_SIZE)
        var offset = KEY_SIZE
        var untilRaw = 0L
        for (i in 0 until 8) {
            untilRaw = untilRaw or ((payload[offset + i].toLong() and 0xFF) shl (i * 8))
        }
        offset += 8
        val untilMs = if (untilRaw == -1L) null else untilRaw
        if (offset + LEN_SIZE > payload.size) return bad("ban: длина причины не сходится")
        val len = readLenLe(payload, offset)
        offset += LEN_SIZE
        if (payload.size != offset + len) return bad("ban: длина причины не совпадает с payload")
        val reason = payload.copyOfRange(offset, offset + len).toString(Charsets.UTF_8).takeIf { it.isNotEmpty() }
        return DomainResult.Success(BanOp(bytesToHex(key), untilMs, reason))
    }

    // --- media_ref (0x08) ---
    fun encodeMediaRef(op: MediaRefOp): ByteArray {
        val mediaId = hexToBytes(op.mediaIdHex)
        require(mediaId.size == KEY_SIZE) { "media id must be 32 bytes" }
        val transfer = op.transferId.toByteArray(Charsets.UTF_8)
        require(transfer.size <= 0xFFFF) { "transfer id too long" }
        val fileName = (op.fileName ?: "").toByteArray(Charsets.UTF_8)
        require(fileName.size <= 0xFFFF) { "file name too long" }
        val mime = (op.mimeType ?: "").toByteArray(Charsets.UTF_8)
        require(mime.size <= 0xFFFF) { "mime type too long" }
        val finalHash = op.finalHashHex?.let { hexToBytes(it) }
        require(finalHash == null || finalHash.size == KEY_SIZE) { "final hash must be 32 bytes" }
        return mediaId +
            lenLe(transfer.size) + transfer +
            lenLe(fileName.size) + fileName +
            lenLe(mime.size) + mime +
            seqLe(op.totalSizeBytes) +
            ByteArray(4) { ((op.totalChunks shr (it * 8)) and 0xFF).toByte() } +
            (finalHash ?: ByteArray(KEY_SIZE))
    }

    fun decodeMediaRef(payload: ByteArray): DomainResult<MediaRefOp> {
        var offset = 0
        if (payload.size < KEY_SIZE) return bad("media_ref: короткий payload")
        val mediaId = payload.copyOfRange(0, KEY_SIZE)
        offset = KEY_SIZE

        // Строка с длиной: отказ проводится вызывающему, а не бросает исключение
        // (обрыв поля длины ронял приём ArrayIndexOutOfBounds).
        fun readLString(): DomainResult<String> {
            if (offset + LEN_SIZE > payload.size) {
                return bad("media_ref: длина строки не сходится")
            }
            val len = readLenLe(payload, offset)
            offset += LEN_SIZE
            if (len < 0 || offset + len > payload.size) {
                return bad("media_ref: строка не помещается")
            }
            val str = payload.copyOfRange(offset, offset + len).toString(Charsets.UTF_8)
            offset += len
            return DomainResult.Success(str)
        }

        val transferId = when (val t = readLString()) {
            is DomainResult.Error -> return t
            is DomainResult.Success -> t.value
        }
        val fileName = when (val f = readLString()) {
            is DomainResult.Error -> return f
            is DomainResult.Success -> f.value.takeIf { it.isNotEmpty() }
        }
        val mimeType = when (val m = readLString()) {
            is DomainResult.Error -> return m
            is DomainResult.Success -> m.value.takeIf { it.isNotEmpty() }
        }
        if (payload.size - offset < 8) return bad("media_ref: нет total_size")
        val totalSizeBytes = readSeqLe(payload, offset)
        offset += 8
        if (payload.size - offset < 4) return bad("media_ref: нет total_chunks")
        var totalChunks = 0
        for (i in 0 until 4) {
            totalChunks = totalChunks or ((payload[offset + i].toInt() and 0xFF) shl (i * 8))
        }
        offset += 4

        // Финальный хеш на проводе есть всегда (encode пишет нули при отсутствии):
        // нехватка поля или лишние байты — отказ, как у остальных кодеков.
        if (payload.size - offset != KEY_SIZE) {
            return bad("media_ref: размер финального хеша не сходится")
        }
        val finalHashHex =
            bytesToHex(payload.copyOfRange(offset, offset + KEY_SIZE))
                .takeIf { it != "00".repeat(KEY_SIZE) }

        return DomainResult.Success(
            MediaRefOp(
                mediaIdHex = bytesToHex(mediaId),
                transferId = transferId,
                fileName = fileName,
                mimeType = mimeType,
                totalSizeBytes = totalSizeBytes,
                totalChunks = totalChunks,
                finalHashHex = finalHashHex
            )
        )
    }

    // --- call_signal (0x09, call-signaling-spec v1) ---
    private const val CALL_SIGNAL_HEADER = 42 // version + kind + session_id(32) + seq(8)

    fun encodeCallSignal(op: CallSignalOp): ByteArray {
        val sessionId = hexToBytes(op.sessionIdHex)
        require(sessionId.size == KEY_SIZE) { "session id must be 32 bytes" }
        // Тело обязано соответствовать подтипу: bye/decline без тела, offer/answer — SDP.
        val bodyMatches = when (op.kind) {
            CallSignalKind.OFFER -> op.body is CallSignalBody.Offer
            CallSignalKind.ANSWER -> op.body is CallSignalBody.Answer
            CallSignalKind.ICE_CANDIDATE -> op.body is CallSignalBody.IceCandidate
            CallSignalKind.BYE, CallSignalKind.DECLINE -> op.body is CallSignalBody.Empty
        }
        require(bodyMatches) { "call_signal: тело не соответствует подтипу ${op.kind}" }
        val bodyBytes = when (val body = op.body) {
            is CallSignalBody.Offer -> {
                val sdp = body.sdp.toByteArray(Charsets.UTF_8)
                require(sdp.size <= 0xFFFF) { "sdp too long" }
                lenLe(sdp.size) + sdp
            }
            is CallSignalBody.Answer -> {
                val sdp = body.sdp.toByteArray(Charsets.UTF_8)
                require(sdp.size <= 0xFFFF) { "sdp too long" }
                lenLe(sdp.size) + sdp
            }
            is CallSignalBody.IceCandidate -> {
                val candidate = body.candidate.toByteArray(Charsets.UTF_8)
                require(candidate.size <= 0xFFFF) { "candidate too long" }
                val mid = body.sdpMid.toByteArray(Charsets.UTF_8)
                require(mid.size <= 0xFFFF) { "sdp_mid too long" }
                lenLe(candidate.size) + candidate + lenLe(mid.size) + mid +
                    ByteArray(4) { ((body.sdpMLineIndex shr (it * 8)) and 0xFF).toByte() }
            }
            CallSignalBody.Empty -> ByteArray(0)
        }
        return byteArrayOf(op.version.toByte(), op.kind.code.toByte()) +
            sessionId +
            seqLe(op.seq) +
            bodyBytes
    }

    fun decodeCallSignal(payload: ByteArray): DomainResult<CallSignalOp> {
        if (payload.size < CALL_SIGNAL_HEADER) return bad("call_signal: короткий payload")
        val version = payload[0].toInt() and 0xFF
        if (version != CALL_SIGNAL_VERSION) return bad("call_signal: неизвестная версия $version")
        val kind = CallSignalKind.fromCode(payload[1].toInt() and 0xFF)
            ?: return bad("call_signal: неизвестный kind 0x${(payload[1].toInt() and 0xFF).toString(16)}")
        val sessionId = bytesToHex(payload.copyOfRange(2, 34))
        val seq = readSeqLe(payload, 34)
        val bodyOffset = CALL_SIGNAL_HEADER
        val rest = payload.size - bodyOffset
        val body = when (kind) {
            CallSignalKind.BYE, CallSignalKind.DECLINE -> {
                if (rest != 0) return bad("call_signal: у bye/decline не должно быть тела")
                CallSignalBody.Empty
            }
            CallSignalKind.OFFER, CallSignalKind.ANSWER -> {
                if (rest < LEN_SIZE) return bad("call_signal: нет длины sdp")
                val len = readLenLe(payload, bodyOffset)
                if (rest != LEN_SIZE + len) return bad("call_signal: длина sdp не сходится")
                val sdp = payload.copyOfRange(bodyOffset + LEN_SIZE, bodyOffset + LEN_SIZE + len)
                    .toString(Charsets.UTF_8)
                if (kind == CallSignalKind.OFFER) CallSignalBody.Offer(sdp)
                else CallSignalBody.Answer(sdp)
            }
            CallSignalKind.ICE_CANDIDATE -> {
                if (rest < 2 * LEN_SIZE + 4) return bad("call_signal: короткое тело ice-candidate")
                var off = bodyOffset
                val candLen = readLenLe(payload, off)
                off += LEN_SIZE
                if (rest < off - bodyOffset + candLen) return bad("call_signal: candidate не помещается")
                val candidate = payload.copyOfRange(off, off + candLen).toString(Charsets.UTF_8)
                off += candLen
                val midLen = readLenLe(payload, off)
                off += LEN_SIZE
                if (rest < off - bodyOffset + midLen + 4) return bad("call_signal: sdp_mid не помещается")
                val sdpMid = payload.copyOfRange(off, off + midLen).toString(Charsets.UTF_8)
                off += midLen
                val sdpMLineIndex = readIntLe(payload, off)
                off += 4
                // Точный размер тела, как у offer/answer и остальных декодеров файла:
                // лишние байты после m-line index — отказ, а не молчаливый пропуск.
                if (off - bodyOffset != rest) return bad("call_signal: лишние байты в теле ice-candidate")
                CallSignalBody.IceCandidate(candidate, sdpMid, sdpMLineIndex)
            }
        }
        return DomainResult.Success(
            CallSignalOp(version = version, kind = kind, sessionIdHex = sessionId, seq = seq, body = body)
        )
    }


    private fun bad(message: String) =
        DomainResult.Error(CoreError.Protocol.BadEnvelope(message))

    private fun seqLe(value: Long): ByteArray =
        ByteArray(8) { ((value shr (it * 8)) and 0xFF).toByte() }

    private fun readSeqLe(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[offset + i].toLong() and 0xFF) shl (i * 8))
        }
        return value
    }

    private fun lenLe(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun readLenLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    // hex <-> байты; lower-case по storage-schema §3.
    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex length must be even" }
        return ByteArray(hex.length / 2) {
            hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }
}
