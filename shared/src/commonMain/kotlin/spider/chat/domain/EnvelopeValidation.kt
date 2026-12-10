package spider.chat.domain

// Результат валидации конверта: либо валидный Envelope, либо ошибка C7.
sealed interface EnvelopeValidationResult {
    data class Valid(val envelope: Envelope) : EnvelopeValidationResult
    data class Invalid(val error: CoreError) : EnvelopeValidationResult
}

// Валидация конверта при приёме по envelope-wire-spec §5.
// Порядок проверок обязателен.
object EnvelopeValidator {

    // Известные версии конверта (C1).
    private val knownVersions = setOf(Envelope.VERSION)

    // Известные коды type для версии 0x01 (C3).
    // Единый источник правды — EnvelopeType.entries; коды модерации 0x11–0x13
    // вошли в контракт в версии C3 v2.1 (журнал решений в promts/contracts.md).
    private val knownTypes = EnvelopeType.entries.map { it.code }.toSet()

    // Инвариант C1: prev_hash первой записи автора = нули (envelope-wire-spec §4).
    // authorLogEmpty — в логе автора ещё нет записей; отказ — BadEnvelope (C7).
    // Зеркало spider_crypto::envelope_wire::check_first_prev_hash.
    fun firstPrevHashError(prevHash: ByteArray, authorLogEmpty: Boolean): CoreError? =
        if (authorLogEmpty && prevHash.any { it != 0.toByte() })
            CoreError.Protocol.BadEnvelope("prev_hash первой записи автора должен быть нулевым")
        else null

    // Правило приёма на границе ретеншна (зеркало check_first_seq_invariant ядра,
    // D-f6-retention-head-link): нулевой prev_hash обязателен только для записи
    // с seq=0. При seq>0 предшественник мог быть вытеснен окном LOG_RETAIN —
    // ссылку проверить нечем, действуют подпись автора и дедуп по паре (C1).
    fun firstPrevHashErrorForSeq(prevHash: ByteArray, seq: Long): CoreError? =
        if (seq == 0L && prevHash.any { it != 0.toByte() })
            CoreError.Protocol.BadEnvelope("prev_hash записи с seq=0 должен быть нулевым")
        else null

    fun validate(bytes: ByteArray): EnvelopeValidationResult {
        // 1. Минимальная длина: ≥ 182 байт → BadEnvelope
        if (bytes.size < Envelope.MIN_ENVELOPE_SIZE) {
            return EnvelopeValidationResult.Invalid(
                CoreError.Protocol.BadEnvelope("конверт меньше минимального размера ${Envelope.MIN_ENVELOPE_SIZE} байт")
            )
        }

        // 2. version известен → UnknownVersion
        val version = bytes[0].toInt() and 0xFF
        if (!knownVersions.contains(version)) {
            return EnvelopeValidationResult.Invalid(
                CoreError.Protocol.UnknownVersion("неизвестная версия конверта: $version")
            )
        }

        // 3. payload_len согласован с фактической длиной → BadEnvelope
        val payloadLen = payloadLen(bytes)
        val expectedSize = Envelope.HEADER_SIZE + payloadLen + Envelope.SIGNATURE_SIZE
        if (bytes.size != expectedSize) {
            return EnvelopeValidationResult.Invalid(
                CoreError.Protocol.BadEnvelope("payload_len=$payloadLen не совпадает с фактическим размером конверта ${bytes.size}")
            )
        }

        // 4. type известен для данной версии → UnknownType
        val type = bytes[1].toInt() and 0xFF
        if (!knownTypes.contains(type)) {
            return EnvelopeValidationResult.Invalid(
                CoreError.Protocol.UnknownType("неизвестный код type: 0x${type.toString(16).uppercase()}")
            )
        }

        // Декодируем конверт (структурно уже корректен после проверок 1–4).
        val envelope = Envelope.decode(bytes)

        // 5. Подпись проверяется до любого применения payload (C1).
        //    Криптографическая проверка вынесена на сторону вызывающего кода
        //    (CoreCrypto.verifySignature). Здесь только фиксируем, что подпись присутствует.
        if (envelope.signature.size != Envelope.SIGNATURE_SIZE) {
            return EnvelopeValidationResult.Invalid(
                CoreError.Protocol.BadSignature("подпись не 64 байта")
            )
        }

        return EnvelopeValidationResult.Valid(envelope)
    }

    // payload_len читается little-endian — как его пишет Envelope.encode.
    private fun payloadLen(bytes: ByteArray): Int {
        var len = 0
        val base = Envelope.HEADER_SIZE - Envelope.PAYLOAD_LEN_SIZE
        for (i in 0 until Envelope.PAYLOAD_LEN_SIZE) {
            len = len or ((bytes[base + i].toInt() and 0xFF) shl (i * 8))
        }
        return len
    }
}
