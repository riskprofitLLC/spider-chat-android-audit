package spider.chat.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

// Состояние передачи медиа из событий ядра (без парсинга конвертов доменом).
// Каждое событие MediaTransferProgress обновляет запись media_transfers в
// StorageRepository: статус, принято чанков, время обновления.
// totalSizeBytes не приходит в событии — ноль до первого чанка, запись создаётся
// с первым событием и дозаписывается при последующих.
class MediaTransferStateTracker(private val storage: StorageRepository) {

    // Фаза жизненного цикла по каждой передаче (MediaTransferLifecycle) и
    // аномалии потока событий: регресс завершённой передачи и уменьшение
    // прогресса не проходят молча — запись сохраняется (транспорт знает
    // правду), но аномалия видна вызывающему.
    private val phases = mutableMapOf<String, TransferPhase>()
    private val anomalies = mutableListOf<String>()

    // Одно событие — одно обновление хранилища. Чистая функция события +nowMs,
    // легко тестируется без корутин.
    fun onEvent(event: CoreEvent, nowMs: Long) {
        if (event !is CoreEvent.MediaTransferProgress) return

        val existingRecord = storage.mediaTransfer(event.transferId)
        val record = existingRecord?.let {
            it.copy(
                receivedChunks = event.receivedChunks,
                totalChunks = event.totalChunks,
                status = event.status,
                updatedAtMs = nowMs
            )
        } ?: MediaTransferRecord(
            transferId = event.transferId,
            mediaId = event.mediaId,
            totalSizeBytes = 0,
            totalChunks = event.totalChunks,
            receivedChunks = event.receivedChunks,
            status = event.status,
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )
        noteAnomalies(existingRecord, event)
        storage.saveMediaTransfer(record)
        event.status.toTransferPhaseOrNull()?.let { phases[event.transferId] = it }
    }

    // Фаза передачи по последнему событию ядра (null — событий не было).
    fun phase(transferIdHex: String): TransferPhase? = phases[transferIdHex]

    // Зафиксированные аномалии потока (пусто — поток монотонен).
    fun lastAnomalies(): List<String> = anomalies.toList()

    // Регресс завершённой передачи и уменьшение принятых чанков — аномалии:
    // молчаливая перезапись прогресса назад недопустима.
    private fun noteAnomalies(
        previous: MediaTransferRecord?,
        event: CoreEvent.MediaTransferProgress
    ) {
        if (previous == null) return
        val previousPhase = previous.status.toTransferPhaseOrNull()
        if (previousPhase == TransferPhase.COMPLETED &&
            event.status.toTransferPhaseOrNull() != TransferPhase.COMPLETED
        ) {
            anomalies +=
                "${event.transferId}: регресс завершённой передачи в ${event.status}"
        }
        if (event.receivedChunks < previous.receivedChunks) {
            anomalies +=
                "${event.transferId}: прогресс уменьшился ${previous.receivedChunks} -> " +
                    "${event.receivedChunks}"
        }
    }

    // Подписка на поток событий ядра: обновляет хранилище по ходу потока.
    fun start(
        scope: CoroutineScope,
        events: Flow<CoreEvent>,
        nowMs: () -> Long = { System.currentTimeMillis() }
    ): Job = scope.launch {
        events.collect { event -> onEvent(event, nowMs()) }
    }
}
