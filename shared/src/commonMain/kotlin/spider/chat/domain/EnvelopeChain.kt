package spider.chat.domain

// Цепочка prev_hash лога автора (envelope-wire-spec §4): SHA-256 канонической
// сериализации предыдущей записи — байты полей 1–9 без signature. Первая запись
// автора — нули. Единая точка для клиентов вместо копий формулы
// «sha256(rawBytes)» (та включает signature и расходится со спекой — эскалация
// оператору в operator/status/A3.md).
object EnvelopeChain {

    // prev_hash первой записи автора: 32 нулевых байт (C1).
    fun firstPrevHash(): ByteArray = ByteArray(Envelope.KEY_SIZE)

    // prev_hash следующей записи по сырым байтам предыдущей.
    // null — предыдущая запись не разбирается (строить цепочку нельзя).
    fun prevHashOf(previousRaw: ByteArray): ByteArray? =
        when (val parsed = EnvelopeCodec.parseStructural(previousRaw)) {
            is EnvelopeCodec.ParseResult.Valid ->
                sha256Bytes(Envelope.canonicalBytes(parsed.envelope))
            is EnvelopeCodec.ParseResult.Invalid -> null
        }
}