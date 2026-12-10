package spider.chat.domain

// Шлюз файлового слоя ядра (F-z55, uniffi-экспорт A1): fileSendChunk/fileTakeCompleted/
// fileWantChunks. Единый контракт для Android и Desktop (F8 аудита): отказ ядра
// приходит исключением на обоих клиентах, «отказ без исключения» не маскируется
// под успех. Поверх шлюза — FileTransferDriver; в тестах — фейк.
interface CoreFileGateway {

    // Завершённый файл из ядра (зеркало uniffi CompletedFileRecord в hex-форме домена).
    data class CompletedFile(
        val transferIdHex: String,
        val data: ByteArray,
        val finalHashHex: String
    )

    // Отправить чанк файла пиру (chainHash — хеш цепи: sha256(prevHash || blob)).
    // Отказ ядра — исключение.
    fun sendChunk(
        peerKeyHex: String,
        transferIdHex: String,
        index: Long,
        total: Long,
        blob: ByteArray,
        chainHash: ByteArray
    )

    // Забрать завершённые передачи из ядра (данные + transfer_id + финальный хеш цепи).
    fun takeCompleted(): List<CompletedFile>

    // Запросить недостающие чанки у источника (докачка после прерывания).
    // Отказ ядра — исключение.
    fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>)

    // Прогресса отправки медиа в шлюзе нет намеренно (§Ф5, durable-resume):
    // export/restore/resume_from_chunk проведены через общий доменный CoreGateway
    // (b956859e) — вторая копия тех же функций в клиенте расходилась бы с доменом.
}
