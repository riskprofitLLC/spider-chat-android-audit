package spider.chat.domain

// Результат вызова отправки для UI (линия Ф6: «сообщение ждёт» одинаково на
// обоих клиентах — модель одна, в общем домене, а не копиями в клиентах).
sealed interface SendStatus {
    // Запись встала в outbox и ждёт доставки (статус пузыря — MessageDelivery.Sent).
    data class Queued(val outboxId: Long, val seq: Long) : SendStatus
    // Отказ до очереди: пустое сообщение, блок модерации, невалидный ключ.
    data class Failed(val message: String) : SendStatus
}

// Маппинг состояния outbox в статус пузыря: PENDING/SENDING — «ждёт» (Sent),
// SENT — доставлено, FAILED — терминальный отказ с причиной.
fun OutboxState.toMessageDelivery(outboxId: Long, failureMessage: String? = null): MessageDelivery =
    when (this) {
        OutboxState.PENDING, OutboxState.SENDING -> MessageDelivery.Sent
        OutboxState.SENT -> MessageDelivery.Delivered(outboxId)
        OutboxState.FAILED -> MessageDelivery.Failed(failureMessage ?: "повторы исчерпаны")
    }

// Seq автора из сырых байт записи outbox — для ключования статуса по seq (C1).
fun outboxSeqOf(envelopeRaw: ByteArray): Long? =
    (EnvelopeCodec.parseStructural(envelopeRaw) as? EnvelopeCodec.ParseResult.Valid)
        ?.envelope?.seq
