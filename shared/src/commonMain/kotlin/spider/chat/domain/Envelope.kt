package spider.chat.domain

// Доменная модель конверта сообщения по контракту C1 / envelope-wire-spec §2.
// Все бинарные поля: фиксированный размер, little-endian для чисел.
data class Envelope(
    val version: Int,        // u8, сейчас 0x01
    val type: Int,           // u8, коды C3
    val roomId: ByteArray,   // 32 байта
    val authorKey: ByteArray, // 32 байта
    val seq: Long,           // u64
    val prevHash: ByteArray, // 32 байта, нули для первой записи автора
    val timestampMs: Long,   // i64, мс Unix
    val payload: ByteArray,  // зашифрованная нагрузка
    val signature: ByteArray // 64 байта Ed25519
) {
    // Тип операции по коду C3; null при неизвестном коде (UnknownType на валидации).
    fun typeEnum(): EnvelopeType? = EnvelopeType.fromCode(type)

    companion object {
        const val VERSION: Int = 0x01
        const val HEADER_SIZE: Int = 118  // байты [0, 118) — фиксированный заголовок
        const val MIN_ENVELOPE_SIZE: Int = 182  // 118 + 0(payload) + 64(signature)
        const val ROOM_ID_SIZE: Int = 32
        const val KEY_SIZE: Int = 32
        const val SIGNATURE_SIZE: Int = 64
        const val SEQ_SIZE: Int = 8
        const val TIMESTAMP_SIZE: Int = 8
        const val PAYLOAD_LEN_SIZE: Int = 4

        // Кодирует конверт в канонические байты по envelope-wire-spec §2.
        fun encode(envelope: Envelope): ByteArray {
            require(envelope.roomId.size == ROOM_ID_SIZE) { "roomId must be 32 bytes" }
            require(envelope.authorKey.size == KEY_SIZE) { "authorKey must be 32 bytes" }
            require(envelope.prevHash.size == KEY_SIZE) { "prevHash must be 32 bytes" }
            require(envelope.signature.size == SIGNATURE_SIZE) { "signature must be 64 bytes" }

            val buf = ByteArray(HEADER_SIZE + envelope.payload.size + SIGNATURE_SIZE)
            var offset = 0

            buf[offset++] = envelope.version.toByte()
            buf[offset++] = envelope.type.toByte()

            System.arraycopy(envelope.roomId, 0, buf, offset, ROOM_ID_SIZE)
            offset += ROOM_ID_SIZE

            System.arraycopy(envelope.authorKey, 0, buf, offset, KEY_SIZE)
            offset += KEY_SIZE

            // seq: u64 little-endian
            for (i in 0 until SEQ_SIZE) {
                buf[offset++] = ((seqAsLong(envelope.seq) shr (i * 8)) and 0xFF.toLong()).toByte()
            }

            System.arraycopy(envelope.prevHash, 0, buf, offset, KEY_SIZE)
            offset += KEY_SIZE

            // timestamp: i64 little-endian
            for (i in 0 until TIMESTAMP_SIZE) {
                buf[offset++] = ((envelope.timestampMs shr (i * 8)) and 0xFF.toLong()).toByte()
            }

            // payload_len: u32 little-endian
            val payloadLen = envelope.payload.size
            for (i in 0 until PAYLOAD_LEN_SIZE) {
                buf[offset++] = ((payloadLen shr (i * 8)) and 0xFF).toByte()
            }

            System.arraycopy(envelope.payload, 0, buf, offset, payloadLen)
            offset += payloadLen

            System.arraycopy(envelope.signature, 0, buf, offset, SIGNATURE_SIZE)

            return buf
        }

        // Декодирует конверт из байтов. Не выполняет криптографическую проверку подписи.
        fun decode(bytes: ByteArray): Envelope {
            require(bytes.size >= HEADER_SIZE) { "envelope too small: ${bytes.size} < $HEADER_SIZE" }

            var offset = 0
            val version = bytes[offset++].toInt() and 0xFF
            val type = bytes[offset++].toInt() and 0xFF

            val roomId = ByteArray(ROOM_ID_SIZE)
            System.arraycopy(bytes, offset, roomId, 0, ROOM_ID_SIZE)
            offset += ROOM_ID_SIZE

            val authorKey = ByteArray(KEY_SIZE)
            System.arraycopy(bytes, offset, authorKey, 0, KEY_SIZE)
            offset += KEY_SIZE

            var seq = 0L
            for (i in 0 until SEQ_SIZE) {
                seq = seq shl 8 or ((bytes[offset + SEQ_SIZE - 1 - i].toInt() and 0xFF).toLong())
            }
            offset += SEQ_SIZE

            val prevHash = ByteArray(KEY_SIZE)
            System.arraycopy(bytes, offset, prevHash, 0, KEY_SIZE)
            offset += KEY_SIZE

            var timestampMs = 0L
            for (i in 0 until TIMESTAMP_SIZE) {
                timestampMs = timestampMs shl 8 or ((bytes[offset + TIMESTAMP_SIZE - 1 - i].toInt() and 0xFF).toLong())
            }
            offset += TIMESTAMP_SIZE

            var payloadLen = 0
            for (i in 0 until PAYLOAD_LEN_SIZE) {
                payloadLen = payloadLen shl 8 or ((bytes[offset + PAYLOAD_LEN_SIZE - 1 - i].toInt() and 0xFF))
            }
            offset += PAYLOAD_LEN_SIZE

            require(bytes.size >= offset + payloadLen + SIGNATURE_SIZE) {
                "envelope truncated: payload_len=$payloadLen but only ${bytes.size - offset - SIGNATURE_SIZE} bytes available"
            }

            val payload = ByteArray(payloadLen)
            System.arraycopy(bytes, offset, payload, 0, payloadLen)
            offset += payloadLen

            val signature = ByteArray(SIGNATURE_SIZE)
            System.arraycopy(bytes, offset, signature, 0, SIGNATURE_SIZE)

            return Envelope(
                version = version,
                type = type,
                roomId = roomId,
                authorKey = authorKey,
                seq = seq,
                prevHash = prevHash,
                timestampMs = timestampMs,
                payload = payload,
                signature = signature
            )
        }

        // Каноническая сериализация полей 1–9 (без подписи), по envelope-wire-spec §4.
        fun canonicalBytes(envelope: Envelope): ByteArray {
            return encode(envelope).copyOfRange(0, HEADER_SIZE + envelope.payload.size)
        }

        private fun seqAsLong(v: Long): Long = v
    }
}
