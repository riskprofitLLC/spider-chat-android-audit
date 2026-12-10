package spider.chat.domain

// Состояние активной сессии звонка (domain-level модель, отдельно от wire-операции
// call_signal C3 0x09). Хранит id сессии, участников и текущее состояние;
// применяется другим слоями и не меняет состояние комнаты (§1 room-state-spec).
enum class CallSessionState(val code: Byte) {
    CALLING(0x01), // исходящий вызов, ожидаем ответ
    RINGING(0x02), // вызов принят, сторона не сняла трубку
    ACTIVE(0x03),  // аудиосоединение установлено
    ENDED(0x04),   // звонок завершён сторонами
    FAILED(0x05);  // сбой сессии (нет ответа, сеть, сбой кодека)

    companion object {
        fun fromCode(code: Byte): CallSessionState? = entries.firstOrNull { it.code == code }
    }
}

// Активная сессия звонка между устройствами комнаты.
data class CallSession(
    // 32-байтовый идентификатор сессии (случайный, генерируется iniciрующей стороной).
    val sessionId: ByteArray,
    // Участники сессии — hex публичные ключи устройств.
    val participants: List<String>,
    val state: CallSessionState,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

// Бинарный кодек CallSession (без внешних зависимостей, для обмена между узлами).
object CallSessionCodec {

    private const val SESSION_ID_SIZE = 32

    fun encode(session: CallSession): ByteArray {
        require(session.sessionId.size == SESSION_ID_SIZE) { "sessionId must be 32 bytes" }
        require(session.participants.size <= 0xFF) { "too many participants" }
        for (p in session.participants) {
            require(p.toByteArray(Charsets.UTF_8).size <= 0xFF) { "participant key too long" }
        }

        val participantsBytes = session.participants.flatMap { p ->
            val b = p.toByteArray(Charsets.UTF_8)
            listOf(b.size.toByte()) + b.toList()
        }
        val buf = ByteArray(
            SESSION_ID_SIZE + 1 + participantsBytes.size + 1 + 8 + 8
        )
        var offset = 0

        for (i in session.sessionId.indices) { buf[offset + i] = session.sessionId[i] }
        offset += SESSION_ID_SIZE
        buf[offset++] = session.participants.size.toByte()
        for (b in participantsBytes) { buf[offset++] = b }
        buf[offset++] = session.state.code
        for (i in 0 until 8) { buf[offset++] = ((session.createdAtMs shr (i * 8)) and 0xFF).toByte() }
        for (i in 0 until 8) { buf[offset++] = ((session.updatedAtMs shr (i * 8)) and 0xFF).toByte() }

        return buf
    }

    fun decode(bytes: ByteArray): DomainResult<CallSession> {
        if (bytes.size < SESSION_ID_SIZE + 1 + 1 + 8 + 8) {
            return DomainResult.Error(CoreError.Protocol.BadEnvelope("call session too short"))
        }
        var offset = 0

        val sessionId = bytes.copyOfRange(offset, offset + SESSION_ID_SIZE)
        offset += SESSION_ID_SIZE

        val participantCount = bytes[offset].toInt() and 0xFF
        offset += 1
        val participants = mutableListOf<String>()
        for (_i in 0 until participantCount) {
            if (offset + 1 > bytes.size) {
                return DomainResult.Error(CoreError.Protocol.BadEnvelope("call session truncated participant length"))
            }
            val keyLen = bytes[offset].toInt() and 0xFF
            offset += 1
            if (offset + keyLen > bytes.size) {
                return DomainResult.Error(CoreError.Protocol.BadEnvelope("call session truncated participant key"))
            }
            participants.add(String(bytes.copyOfRange(offset, offset + keyLen), Charsets.UTF_8))
            offset += keyLen
        }

        val state = CallSessionState.fromCode(bytes[offset]) ?: return DomainResult.Error(
            CoreError.Protocol.BadEnvelope("unknown call session state 0x${(bytes[offset].toInt() and 0xFF).toString(16)}")
        )
        offset += 1

        var createdAtMs = 0L
        for (i in 0 until 8) { createdAtMs = createdAtMs or (((bytes[offset + i].toInt() and 0xFF).toLong() shl (i * 8))) }
        offset += 8
        var updatedAtMs = 0L
        for (i in 0 until 8) { updatedAtMs = updatedAtMs or (((bytes[offset + i].toInt() and 0xFF).toLong() shl (i * 8))) }
        offset += 8

        if (offset != bytes.size) {
            return DomainResult.Error(CoreError.Protocol.BadEnvelope("trailing bytes in call session"))
        }

        return DomainResult.Success(
            CallSession(sessionId, participants, state, createdAtMs, updatedAtMs)
        )
    }
}
