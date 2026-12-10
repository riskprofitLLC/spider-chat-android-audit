package spider.chat.domain

// Разбор конверта с валидацией в порядке envelope-wire-spec §5.
// Кодирование и структурный decode остаются в Envelope.
object EnvelopeCodec {

    sealed interface ParseResult {
        data class Valid(val envelope: Envelope) : ParseResult
        data class Invalid(val error: CoreError) : ParseResult
    }

    // Разбор приёмного конверта с ОБЯЗАТЕЛЬНОЙ проверкой подписи автора
    // (§5 шаг 5). Молчаливого пропуска проверки в API нет (Fz71): путь приёма
    // обязан передать верификатор, иначе конверт не разбирается вовсе.
    fun parse(
        bytes: ByteArray,
        verifier: SignatureVerifier
    ): ParseResult {
        val structural = parseStructural(bytes)
        if (structural is ParseResult.Valid &&
            !verifier.verify(structural.envelope.authorKey,
                Envelope.canonicalBytes(structural.envelope),
                structural.envelope.signature)
        ) {
            return ParseResult.Invalid(
                CoreError.Protocol.BadSignature("author signature failed verification")
            )
        }
        return structural
    }

    // Структурный разбор без подписи (шаги 1–4 §5) — только для служебных путей,
    // которые не принимают конверт извне: цепочка prev_hash, свои записи outbox
    // перед повторной отправкой, тестовые векторы кодеков.
    fun parseStructural(bytes: ByteArray): ParseResult {

        if (bytes.size < Envelope.MIN_ENVELOPE_SIZE) {
            return ParseResult.Invalid(
                CoreError.Protocol.BadEnvelope("envelope shorter than ${Envelope.MIN_ENVELOPE_SIZE} bytes")
            )
        }

        val version = bytes[0].toInt() and 0xFF
        if (version != Envelope.VERSION) {
            return ParseResult.Invalid(
                CoreError.Protocol.UnknownVersion("unknown envelope version: $version")
            )
        }

        val payloadLen = readU32LE(bytes, Envelope.HEADER_SIZE - Envelope.PAYLOAD_LEN_SIZE)
        val expectedSize = Envelope.HEADER_SIZE.toLong() + payloadLen + Envelope.SIGNATURE_SIZE
        if (bytes.size.toLong() < expectedSize) {
            return ParseResult.Invalid(
                CoreError.Protocol.BadEnvelope("payload_len=$payloadLen inconsistent with size ${bytes.size}")
            )
        }
        // Хвост после signature внутри version=0x01 запрещён (D11, F-10 аудита):
        // точная длина на шаге 3 §5, иначе побайтовый дедуп даёт ложный конфликт.
        if (bytes.size.toLong() > expectedSize) {
            return ParseResult.Invalid(
                CoreError.Protocol.BadEnvelope("trailing ${bytes.size - expectedSize} bytes after signature rejected")
            )
        }

        val type = bytes[1].toInt() and 0xFF
        if (EnvelopeType.fromCode(type) == null) {
            return ParseResult.Invalid(
                CoreError.Protocol.UnknownType("unknown type code: 0x${type.toString(16).uppercase()}")
            )
        }

        return ParseResult.Valid(Envelope.decode(bytes.copyOfRange(0, expectedSize.toInt())))
    }

    private fun readU32LE(bytes: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until Envelope.PAYLOAD_LEN_SIZE) {
            v = v or (((bytes[offset + i].toLong() and 0xFF) shl (i *  8)))
        }
        return v
    }
}
