package spider.chat.domain

// Прерывание передачи на клиенте (§Ф5/§Ф6): каждое прерывание либо завершает
// передачу, либо даёт чистый отказ/возобновление с состоянием, которое UI
// показывает. Общее решение вместо локальных копий в Android и desktop:
// причина отказа — вариант таксономии домена, а не строка клиента.
enum class TransferInterruption {
    PROCESS_DEATH,      // процесс убит ОС на середине передачи
    LOW_STORAGE,        // место кончилось на середине
    PERMISSION_REVOKED, // доступ к файлам отозван на середине
    NETWORK_LOST        // сеть пропала на середине
}

sealed interface TransferOutcome {
    // Передача завершена (в т.ч. частично принятые чанки сохранены и сверены).
    data class Completed(val receivedChunks: Int, val totalChunks: Int) : TransferOutcome

    // Чанки персистентны, передачу можно возобновлять (process death / сеть).
    data class Resumable(val receivedChunks: Int, val totalChunks: Int) : TransferOutcome

    // Чистый отказ с причиной из таксономии домена; detail — текст для лога и UI.
    data class Failed(val reason: TransferInterrupt, val detail: String? = null) : TransferOutcome
}

object MediaInterruptOutcome {

    // Решение по прерыванию (§Ф5). storageFreeBytes — свободное место,
    // remainingBytes — остаток файла. PERMISSION_REVOKED — всегда чистый отказ:
    // доступ отозван навсегда. LOW_STORAGE — отказ только если на остаток не
    // хватает места; иначе передача возобновляется. PROCESS_DEATH/NETWORK_LOST —
    // возобновляемая передача: чанки уже в durable-хранилище.
    fun decide(
        interruption: TransferInterruption,
        receivedChunks: Int,
        totalChunks: Int,
        remainingBytes: Long,
        storageFreeBytes: Long
    ): TransferOutcome = when (interruption) {
        TransferInterruption.PERMISSION_REVOKED ->
            TransferOutcome.Failed(TransferInterrupt.PERMISSION_REVOKED)
        TransferInterruption.LOW_STORAGE ->
            if (storageFreeBytes >= remainingBytes) {
                TransferOutcome.Resumable(receivedChunks, totalChunks)
            } else {
                TransferOutcome.Failed(
                    TransferInterrupt.STORAGE_FAILURE,
                    "не хватает места: осталось ${remainingBytes / 1024} КБ, " +
                        "свободно ${storageFreeBytes / 1024} КБ"
                )
            }
        TransferInterruption.PROCESS_DEATH, TransferInterruption.NETWORK_LOST ->
            TransferOutcome.Resumable(receivedChunks, totalChunks)
    }
}