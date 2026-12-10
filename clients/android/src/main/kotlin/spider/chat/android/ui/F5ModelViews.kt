package spider.chat.android.ui

import spider.chat.domain.CallFailureReason
import spider.chat.domain.CallSessionState
import spider.chat.domain.MediaPauseOverlay
import spider.chat.domain.MediaRejection
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.PausedTransfer
import spider.chat.domain.TransferInterrupt
import spider.chat.domain.isTerminalTransfer
import spider.chat.domain.TransferPhase

// Применение доменной модели Ф5 (shared) в клиенте Android: чистые функции вывода
// передач и звонков. Локальных копий модели здесь нет — пауза, причины отказа,
// терминальность и контекст звонка берутся из домена; клиент отвечает только за
// подписи и вид карточки (§Ф5).

// Подпись фазы цикла для UI: пауза и отказ называются явно.
internal fun transferPhaseLabel(phase: TransferPhase): String = when (phase) {
    TransferPhase.INITIATED -> "инициирована"
    TransferPhase.IN_FLIGHT -> "в полёте"
    TransferPhase.PAUSED -> "приостановлена"
    TransferPhase.COMPLETED -> "завершена"
    TransferPhase.FAILED -> "ошибка"
}

// Вид карточки передачи для UI над общей моделью.
internal data class TransferCardView(
    val phaseLabel: String,
    val fraction: Float,
    val isError: Boolean,
    val reasonText: String?,
    val terminal: Boolean
)

internal fun transferCardView(
    record: MediaTransferRecord,
    interrupt: TransferInterrupt? = null,
    // Оверлей пауз общей модели (§Ф5): без него приостановленная передача
    // показывалась бы «в полёте» — статус хранения паузу не выражает.
    pause: PausedTransfer? = null,
    // Детализированная причина отказа политики приёма (§Ф5): вариант перечисления
    // с пределами решения — она важнее общей подписи таксономии передачи.
    refusalLabel: String? = null
): TransferCardView {
    // Фаза с учётом оверлея домена: PAUSED перекрывает RECEIVING, терминальные
    // фазы записи паузу не воскрешают.
    val phase = MediaPauseOverlay.effectivePhase(record, pause)
    return TransferCardView(
        phaseLabel = phase?.let { transferPhaseLabel(it) } ?: transferStatusLabel(record.status),
        fraction = transferFraction(record.receivedChunks, record.totalChunks),
        isError = phase == TransferPhase.FAILED || record.status == MediaStatus.DELETED,
        // Причина остановки (§Ф5): отказ политики, затем причина паузы оверлея —
        // у паузы причина обязательна, немой «приостановлена» не бывает.
        reasonText = refusalLabel ?: interrupt?.text ?: pause?.reason?.text,
        terminal = record.status.isTerminalTransfer()
    )
}

// Подпись состояния сессии с причиной отказа (§Ф5): FAILED без причины немой.
internal fun callStateLabelWithReason(
    state: CallSessionState,
    reason: CallFailureReason?
): String =
    if (state == CallSessionState.FAILED && reason != null) {
        callStateLabel(state) + ": " + reason.text
    } else {
        callStateLabel(state)
    }

// Отказ политики приёма с зафиксированными на момент решения пределами (§Ф5):
// причина — вариант перечисления домена, числа взяты из решения отказа, а не из строки.
internal data class PolicyRefusal(
    val rejection: MediaRejection,
    val activeCount: Int,
    val maxActive: Int,
    val maxFileBytes: Long
)

// Подпись причины отказа политики приёма (§Ф5): when по варианту перечисления —
// новый вариант ломает сборку здесь вместо молчаливой общей подписи.
internal fun policyRefusalLabel(refusal: PolicyRefusal): String = when (refusal.rejection) {
    MediaRejection.FILE_TOO_LARGE ->
        "файл больше предела (" + refusal.maxFileBytes / 1024 / 1024 + " МБ)"
    MediaRejection.TOO_MANY_ACTIVE ->
        "слишком много одновременных передач (" + refusal.activeCount + "/" + refusal.maxActive + ")"
}