package spider.chat.domain

// Класс рассогласования durable-прогресса передачи: почему возобновление
// отказало. Перечисление вместо строки — клиент показывает причину по варианту,
// а не сравнивает текст сообщения.
enum class ProgressMismatch {
    NO_RECORD,               // записи передачи нет и возобновлять нечего
    CHUNKS_WITHOUT_RECORD,   // чанки есть, а записи передачи нет
    DELETED,                 // запись удалена политикой хранения
    INDEX_OUT_OF_RANGE,      // индекс чанка вне заявленного диапазона
    COUNTER_MISMATCH,        // счётчик received_chunks не сходится с набором чанков
    STATUS_OUTSIDE_LIFECYCLE // статус записи вне жизненного цикла передачи
}

// Причина рассогласования либо null — прогресс согласован и возобновляем.
fun progressMismatchOf(
    record: MediaTransferRecord?,
    chunkIndices: Set<Int>
): ProgressMismatch? = when {
    record == null && chunkIndices.isEmpty() -> ProgressMismatch.NO_RECORD
    record == null -> ProgressMismatch.CHUNKS_WITHOUT_RECORD
    record.status == MediaStatus.DELETED -> ProgressMismatch.DELETED
    chunkIndices.any { it < 0 || it >= record.totalChunks } ->
        ProgressMismatch.INDEX_OUT_OF_RANGE
    record.receivedChunks != chunkIndices.size -> ProgressMismatch.COUNTER_MISMATCH
    record.status.toTransferPhaseOrNull() == null -> ProgressMismatch.STATUS_OUTSIDE_LIFECYCLE
    else -> null
}

// План докачки передачи из durable-прогресса (§Ф5). Один строитель на обоих
// клиентов вместо локальных копий: Android считал have префиксом счётчика,
// desktop — по журналу отправки ядра.
data class MediaResumePlan(
    val transferIdHex: String,
    val totalChunks: Int,
    val receivedCount: Int,
    val missingIndices: List<Int>,
    val nextWantBatch: List<Int>,
    // true — принятые индексы неизвестны (событие прогресса несёт только счётчик),
    // план построен на допущении непрерывного префикса 0 until receivedChunks;
    // дырки out-of-order приёма в таком плане не видны (инкремент C5).
    val assumesPrefix: Boolean,
    // true только для живой незавершённой передачи с пропусками.
    val autoResumable: Boolean
) {
    val isComplete: Boolean get() = missingIndices.isEmpty()
}

object MediaResumePlanner {

    // План по факту принятых индексов (PK media_chunks либо журнал отправки ядра):
    // рассогласование прогресса — явный отказ по классу причины.
    fun planFromIndices(
        record: MediaTransferRecord?,
        knownIndices: Set<Int>,
        batchSize: Int = MediaChunkGapPlanner.WANT_BATCH,
        nowMs: Long = 0L
    ): DomainResult<MediaResumePlan> =
        when (val r = MediaTransferLifecycle.resume(record, knownIndices, nowMs)) {
            is DomainResult.Error -> r
            is DomainResult.Success -> DomainResult.Success(r.value.toPlan(batchSize))
        }

    // План по одному durable-счётчику received_chunks без знания индексов:
    // have считается префиксом, план честно помечается assumesPrefix.
    fun planFromCounter(
        record: MediaTransferRecord?,
        batchSize: Int = MediaChunkGapPlanner.WANT_BATCH,
        nowMs: Long = 0L
    ): DomainResult<MediaResumePlan> {
        if (record == null) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("нечего возобновлять")
            )
        }
        if (record.status == MediaStatus.DELETED) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("передача удалена политикой хранения")
            )
        }
        if (record.totalChunks <= 0) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("заявленный объём передачи неизвестен")
            )
        }
        if (record.receivedChunks > record.totalChunks) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope(
                    "прогресс рассогласован: счётчик ${record.receivedChunks}, " +
                        "заявлено ${record.totalChunks}"
                )
            )
        }
        val prefix = (0 until record.receivedChunks).toSet()
        return when (val r = planFromIndices(record, prefix, batchSize, nowMs)) {
            is DomainResult.Error -> r
            is DomainResult.Success ->
                DomainResult.Success(r.value.copy(assumesPrefix = true))
        }
    }

    private fun TransferSnapshot.toPlan(batchSize: Int): MediaResumePlan {
        val missing = missingIndices
        return MediaResumePlan(
            transferIdHex = transferId,
            totalChunks = totalChunks,
            receivedCount = receivedIndices.size,
            missingIndices = missing,
            nextWantBatch = missing.take(batchSize),
            assumesPrefix = false,
            autoResumable = missing.isNotEmpty() && phase != TransferPhase.COMPLETED && phase != TransferPhase.FAILED
        )
    }
}