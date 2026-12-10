package spider.chat.android.ui

import spider.chat.domain.isTerminalTransfer

// Робастность передачи медиа на клиенте (Ф5/Ф6): каждое прерывание либо завершает
// передачу, либо даёт чистый отказ/возобновление с состоянием, которое UI показывает.
// Чистая логика — хост-тесты MediaTransferRobustnessTest.

enum class TransferInterruption {
    PROCESS_DEATH,   // процесс убит ОС на середине передачи
    LOW_STORAGE,     // место кончилось на середине
    PERMISSION_REVOKED, // доступ к файлам отозван на середине
    NETWORK_LOST     // сеть пропала на середине
}

sealed interface TransferOutcome {
    // Передача завершена (в т.ч. частично принятые чанки сохранены и сверены).
    data class Completed(val receivedChunks: Int, val totalChunks: Int) : TransferOutcome
    // Чанки персистентны, передачу можно возобновить (process death / сеть).
    data class Resumable(val receivedChunks: Int, val totalChunks: Int) : TransferOutcome
    // Чистый отказ с причиной для UI.
    data class Failed(val reason: String) : TransferOutcome
}

// Решение по прерыванию и состоянию передачи. storageFreeBytes — свободное место;
// remainingBytes — остаток файла. PERMISSION_REVOKED — всегда чистый отказ.
// LOW_STORAGE — отказ, если на остаток не хватает места, иначе продолжаем.
// PROCESS_DEATH/NETWORK_LOST — возобновляемая передача (чанки уже в durable storage).
fun decideTransferOutcome(
    interruption: TransferInterruption,
    receivedChunks: Int,
    totalChunks: Int,
    remainingBytes: Long,
    storageFreeBytes: Long
): TransferOutcome = when (interruption) {
    TransferInterruption.PERMISSION_REVOKED ->
        TransferOutcome.Failed("доступ к файлам отозван — передача остановлена")
    TransferInterruption.LOW_STORAGE ->
        if (storageFreeBytes >= remainingBytes) {
            TransferOutcome.Resumable(receivedChunks, totalChunks)
        } else {
            TransferOutcome.Failed("не хватает места: осталось ${remainingBytes / 1024} КБ, свободно ${storageFreeBytes / 1024} КБ")
        }
    TransferInterruption.PROCESS_DEATH, TransferInterruption.NETWORK_LOST ->
        TransferOutcome.Resumable(receivedChunks, totalChunks)
}

// Подпись статуса передачи для UI: терминальные помечены явно, чтобы FAILED не был немым.
// Терминальность записи — общее правило домена (MediaStatus.isTerminalTransfer).
fun transferStatusLabel(status: spider.chat.domain.MediaStatus): String =
    if (status.isTerminalTransfer()) {
        when (status) {
            spider.chat.domain.MediaStatus.RECEIVED -> "принят"
            spider.chat.domain.MediaStatus.FAILED -> "ошибка"
            spider.chat.domain.MediaStatus.DELETED -> "удалён"
            else -> status.name.lowercase()
        }
    } else {
        status.name.lowercase()
    }
