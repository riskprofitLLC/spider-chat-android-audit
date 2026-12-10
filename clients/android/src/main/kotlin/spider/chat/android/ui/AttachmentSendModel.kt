package spider.chat.android.ui

import spider.chat.domain.MediaTransferLimits
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.PausedTransfer
import spider.chat.domain.TransferInterrupt

// Исход реальной отправки вложения (§Ф5): конверт media_ref и байты файла уходят
// разными путями, поэтому UI обязан показать, что именно произошло, а не «отправлено»
// за оба. Немого успеха нет — каждый исход назван и несёт причину при отказе.
sealed interface AttachmentOutcome {
    // Конверт в outbox и все чанки ушли в файловый слой ядра.
    data class Sent(val outboxId: Long, val transferIdHex: String) : AttachmentOutcome

    // Конверт в очереди, но байты не ушли: причина из таксономии домена.
    data class EnvelopeOnly(val outboxId: Long, val reason: TransferInterrupt) : AttachmentOutcome

    // Отказ до отправки: текст с причиной из доменного перечисления пределов.
    data class Refused(val reasonText: String) : AttachmentOutcome
}

// Подпись исхода для UI (§Ф5): терминальный успех, честный «только конверт» и отказ
// с причиной различаются текстом — пользователь не видит заведомо неверной картины.
internal fun attachmentOutcomeLabel(outcome: AttachmentOutcome): String = when (outcome) {
    is AttachmentOutcome.Sent ->
        "файл отправлен чанками (" + outcome.transferIdHex.take(8) +
            "…), outbox #" + outcome.outboxId
    is AttachmentOutcome.EnvelopeOnly ->
        "вложение в очереди (outbox #" + outcome.outboxId +
            "), байты не ушли: " + outcome.reason.text
    is AttachmentOutcome.Refused -> "вложение не отправлено: " + outcome.reasonText
}

// Причина отказа до отправки (§Ф5): вариант перечисления пределов домена, а не строка
// вызывающей стороны. Пустое имя и неизвестный размер — отказ, а не молчаливая отправка.
internal fun attachmentRefusalReason(
    fileName: String?,
    sizeBytes: Long?,
    activeCount: Int
): String? = when {
    fileName.isNullOrBlank() -> "без имени файла"
    sizeBytes == null || sizeBytes < 0L -> "неизвестный размер файла"
    else -> MediaTransferLimits.rejectionReason(
        activeCount = activeCount,
        totalSizeBytes = sizeBytes
    )
}

// Переданные байты из фактических чанков (§Ф5): доля принятых индексов записи,
// которую ведут события ядра, а не тик таймера.
internal fun sentBytesOf(record: MediaTransferRecord?, sizeBytes: Long): Long {
    if (record == null || record.totalChunks <= 0) return 0L
    return sizeBytes * record.receivedChunks / record.totalChunks
}

// Вид карточки исходящей передачи (§Ф5): пока записи нет — передача инициирована,
// далее фаза цикла, доля чанков и причина остановки берутся из общей модели домена.
internal fun outgoingTransferView(
    record: MediaTransferRecord?,
    pause: PausedTransfer? = null,
    interrupt: TransferInterrupt? = null,
    refusalLabel: String? = null
): TransferCardView =
    if (record == null) {
        TransferCardView(
            phaseLabel = transferPhaseLabel(spider.chat.domain.TransferPhase.INITIATED),
            fraction = 0f,
            isError = false,
            reasonText = null,
            terminal = false
        )
    } else {
        transferCardView(record, interrupt, pause, refusalLabel)
    }