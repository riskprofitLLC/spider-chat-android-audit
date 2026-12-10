package spider.chat.domain

// Возобновление outbox после смерти процесса среди дренажа (§6 storage-schema,
// спека outbox-resume.md): какие записи пережившего рестарт можно повторять,
// не дублируя доставку. Дубль на приёме снимает дедуп по паре (author_key, seq)
// по C1 — значит повтор безопасен ровно пока байты и личность записи не меняются.

// Стабильная личность записи outbox: пара дедупа C1 в шестнадцатеричном виде.
data class OutboxIdentity(val authorKeyHex: String, val seq: Long)

// Решение возобновления по одной записи.
enum class ResumeAction {
    // Повторять можно: байты уйдут как есть, личность сохранена.
    RESEND,

    // Повторять нельзя: стабильной личности нет — повтор неотличим от нового
    // сообщения, а подтверждение доставки не с чем сопоставить.
    HOLD,
}

object OutboxResume {

    // Личность записи из её байт; null — байты не разбираются структурно.
    fun identityOf(envelopeRaw: ByteArray): OutboxIdentity? =
        when (val parsed = EnvelopeCodec.parseStructural(envelopeRaw)) {
            is EnvelopeCodec.ParseResult.Valid ->
                OutboxIdentity(
                    authorKeyHex = RoomOpsCodec.bytesToHex(parsed.envelope.authorKey),
                    seq = parsed.envelope.seq
                )
            is EnvelopeCodec.ParseResult.Invalid -> null
        }

    // null — терминальное состояние: возобновление её не касается вовсе.
    fun actionFor(entry: OutboxEntry): ResumeAction? = when (entry.state) {
        // Байты ещё не уходили в транспорт — повторять можно всегда.
        OutboxState.PENDING -> ResumeAction.RESEND

        // Байты ушли, доставка не подтверждена: повтор безопасен только с
        // сохранением личности, иначе на приёме это новое сообщение.
        OutboxState.SENDING ->
            if (identityOf(entry.envelopeRaw) != null) ResumeAction.RESEND else ResumeAction.HOLD

        // Доставка подтверждена либо попытки исчерпаны — молча не повторяется.
        OutboxState.SENT, OutboxState.FAILED -> null
    }
}

// Итог возобновления на рестарте: что вернули в очередь и что удерживали.
data class ResumeReport(
    val resent: List<Long> = emptyList(),
    val held: List<Long> = emptyList()
)