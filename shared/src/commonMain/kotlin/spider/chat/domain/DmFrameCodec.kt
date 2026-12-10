package spider.chat.domain

// Кадр данных DM транспортного канала v2 (dm_frame, чанк 12):
// frame = kind(0x02) || room_id(32) || wire_seq(u64 LE) || blob,
// где blob = seal_message(...) — AEAD-запечатанные байты конверта C1.
//
// Валидация структуры кадра без расшифровки. Дешифрование blob выполняется
// ядром (Rust, seal_dm_frame/open_dm_frame, dm_frame.rs) перед передачей
// байтов конверта в домен. Домен отсекает плохие кадры ДО применения payload.
object DmFrameCodec {

    const val FRAME_KIND_DATA: Int = 0x02
    // kind(1) + room_id(32) + wire_seq(8) = 41 байт заголовка.
    const val FRAME_HEADER_LEN: Int = 41

    sealed interface Result {
        data class Valid(
            val roomId: ByteArray,   // 32 байта из заголовка кадра
            val wireSeq: Long,       // u64 LE из заголовка кадра
            val blob: ByteArray      // AEAD-запечатанное тело (envelope байты)
        ) : Result
        data class Invalid(val error: CoreError) : Result
    }

    // Разбирает кадр и проверяет структуру. Плохой кадр (чужой kind, слишком
    // короткий) — Invalid(BadEnvelope), без какого-либо продвижения цепочки
    // ключей (зеркало dm_frame.rs::open_frame / parse_dm_frame).
    fun parseFrame(bytes: ByteArray): Result {
        if (bytes.size < FRAME_HEADER_LEN) {
            return Result.Invalid(
                CoreError.Protocol.BadEnvelope(
                    "dm_frame короче заголовка $FRAME_HEADER_LEN байт, got ${bytes.size}"
                )
            )
        }
        val kind = bytes[0].toInt() and 0xFF
        if (kind != FRAME_KIND_DATA) {
            return Result.Invalid(
                CoreError.Protocol.BadEnvelope(
                    "dm_frame чужой kind: 0x${kind.toString(16).uppercase()}, ожидается 0x02"
                )
            )
        }

        val roomId = ByteArray(32)
        System.arraycopy(bytes, 1, roomId, 0, 32)

        var wireSeq = 0L
        for (i in 0 until 8) {
            wireSeq = wireSeq or (((bytes[33 + i].toLong() and 0xFF) shl (i * 8)))
        }

        val blob = bytes.copyOfRange(FRAME_HEADER_LEN, bytes.size)
        return Result.Valid(roomId, wireSeq, blob)
    }
}
