package spider.chat.domain

// Пауза передачи в домене (Ф5). Статус хранилища паузу не выражает:
// TransferPhase.PAUSED отображается в MediaStatus.RECEIVING, поэтому причина
// паузы и прогресс на её момент живут отдельной моделью общей для Android и
// desktop вместо двух локальных оверлеев. С v6 причина и прогресс паузы
// персистентны — колонки media_transfers (миграция v6), пауза переживает
// рестарт процесса.
data class PausedTransfer(
    val reason: TransferInterrupt,
    val receivedAtPause: Int
)

object MediaPauseOverlay {

    // Пауза из durable-записи (v6): после рестарта процесса причина паузы и
    // прогресс на её момент читаются из самой записи, а не только из оверлея.
    fun pauseOf(record: MediaTransferRecord): PausedTransfer? {
        val reason = record.pauseReason ?: return null
        return PausedTransfer(reason, record.pauseReceivedChunks ?: record.receivedChunks)
    }

    // Запись с сохранённой паузой (pause = null — пауза снята): статус записи не
    // меняется, PAUSED отображается в RECEIVING и живёт в колонках v6.
    fun recordWithPause(
        record: MediaTransferRecord,
        pause: PausedTransfer?
    ): MediaTransferRecord = record.copy(
        pauseReason = pause?.reason,
        pauseReceivedChunks = pause?.receivedAtPause
    )


    // Передачи оборванного пира, которые обязаны встать на паузу (§Ф5 «молчаливой
    // потери нет»): незавершённые, ещё без паузы и с известным отправителем.
    fun transfersToPauseOnPeerGone(
        records: List<MediaTransferRecord>,
        senderByTransfer: Map<String, String>,
        peerKeyHex: String,
        alreadyPaused: Set<String>
    ): List<String> =
        records
            .filter {
                it.transferId !in alreadyPaused &&
                    senderByTransfer[it.transferId] == peerKeyHex &&
                    !it.status.isTerminalTransfer()
            }
            .map { it.transferId }

    // Снятие паузы по потоку прогресса: терминальная фаза записи либо реальный
    // рост принятых чанков сверх сохранённого на момент паузы.
    fun shouldClearPauseOnProgress(
        receivedAtPause: Int,
        eventReceivedChunks: Int,
        terminalNow: Boolean
    ): Boolean = terminalNow || eventReceivedChunks > receivedAtPause

    // Фаза с учётом оверлея: пауза перекрывает статус записи, терминальная фаза
    // записи паузу не воскрешает (COMPLETED остаётся COMPLETED).
    fun effectivePhase(record: MediaTransferRecord?, pause: PausedTransfer?): TransferPhase? {
        val phase = record?.status?.toTransferPhaseOrNull() ?: return null
        if (pause == null) return phase
        if (phase == TransferPhase.COMPLETED || phase == TransferPhase.FAILED) return phase
        return TransferPhase.PAUSED
    }
}

// Оверлей пауз в памяти клиента поверх durable-записей хранилища.
// С хуком persist пауза пишется в запись передачи (v6) и восстанавливается
// через fromRecords после рестарта; без хука остаётся только в памяти процесса.
class MediaPauseRegistry(
    // Необязательная персистенция паузы в запись передачи (v6): клиент передаёт
    // запись через хранилище; без хука оверлей живёт только в памяти процесса.
    private val persist: ((String, PausedTransfer?) -> Unit)? = null
) {

    private val paused = mutableMapOf<String, PausedTransfer>()

    // Пауза с обязательной причиной и прогрессом на её момент.
    fun pause(transferIdHex: String, reason: TransferInterrupt, receivedAtPause: Int) {
        paused[transferIdHex] = PausedTransfer(reason, receivedAtPause)
        persist?.invoke(transferIdHex, paused[transferIdHex])
    }

    // Снятие паузы без изменения durable-прогресса.
    fun resume(transferIdHex: String) {
        val removed = paused.remove(transferIdHex)
        if (removed != null) persist?.invoke(transferIdHex, null)
    }

    fun isPaused(transferIdHex: String): Boolean = transferIdHex in paused

    fun reasonOf(transferIdHex: String): TransferInterrupt? = paused[transferIdHex]?.reason

    fun receivedAtPauseOf(transferIdHex: String): Int? = paused[transferIdHex]?.receivedAtPause

    fun all(): Map<String, PausedTransfer> = paused.toMap()

    // Применяет правило обрыва пира к записям хранилища; возвращает новые паузы.
    fun pauseTransfersOfPeer(
        records: List<MediaTransferRecord>,
        senderByTransfer: Map<String, String>,
        peerKeyHex: String,
        reason: TransferInterrupt = TransferInterrupt.PEER_GONE,
        receivedAtPauseOf: (String) -> Int = { 0 }
    ): List<String> {
        val ids = MediaPauseOverlay.transfersToPauseOnPeerGone(
            records = records,
            senderByTransfer = senderByTransfer,
            peerKeyHex = peerKeyHex,
            alreadyPaused = paused.keys.toSet()
        )
        for (id in ids) {
            pause(id, reason, receivedAtPauseOf(id))
        }
        return ids
    }

    companion object {
        // Восстановление оверлея из durable-записей после рестарта процесса (v6):
        // пауза переживает рестарт, если причина сохранена в записи передачи.
        fun fromRecords(records: List<MediaTransferRecord>): MediaPauseRegistry {
            val registry = MediaPauseRegistry()
            for (record in records) {
                MediaPauseOverlay.pauseOf(record)?.let { pause ->
                    registry.pause(record.transferId, pause.reason, pause.receivedAtPause)
                }
            }
            return registry
        }
    }

    // Снятие по событию прогресса; true — пауза снята этим событием.
    fun clearOnProgress(
        transferIdHex: String,
        eventReceivedChunks: Int,
        terminalNow: Boolean
    ): Boolean {
        val pause = paused[transferIdHex] ?: return false
        if (!MediaPauseOverlay.shouldClearPauseOnProgress(
                pause.receivedAtPause, eventReceivedChunks, terminalNow
            )
        ) {
            return false
        }
        resume(transferIdHex)
        return true
    }
}