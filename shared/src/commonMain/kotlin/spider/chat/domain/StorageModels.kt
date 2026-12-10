package spider.chat.domain

// Записи таблиц storage-schema §2. Домен-модель; раскладка в колонки SQL — на DAO-слое.

// Личность на устройстве (identities).
data class IdentityRecord(
    val identityIdHex: String,
    val seedPhrase: String,
    val createdAtMs: Long
)

// Роль устройства личности (devices).
enum class DeviceRole { PRIMARY, LINKED }

// Устройство личности (devices).
data class DeviceRecord(
    val deviceKeyHex: String,
    val identityIdHex: String,
    val role: DeviceRole,
    val addedAtMs: Long,
    val label: String?
)

// Комната (rooms).
data class RoomRecord(
    val roomIdHex: String,
    val createdAtMs: Long,
    val metaJson: String?
)

// Запись лога конвертов (envelopes); PK — (authorKeyHex, seq) по C1.
data class StoredEnvelope(
    val authorKeyHex: String,
    val seq: Long,
    val version: Int,
    val typeCode: Int,
    val roomIdHex: String,
    val prevHashHex: String,
    val timestampMs: Long,
    val payloadBytes: ByteArray,
    val signatureHex: String,
    val rawBytes: ByteArray
)

// Материализованный apply комнаты (room_state).
data class RoomStateRecord(
    val roomIdHex: String,
    val stateJson: String,
    val lastAppliedAuthorKeyHex: String,
    val lastAppliedSeq: Long
)

// Чанк медиа (media_chunks); PK — (mediaId, chunkIndex).
// v5 (file-backed): содержимое в файле (path), в БД — метаданные + sha256; dataBytes
// остаётся для переходного состояния и in-memory реализации (null после выноса в файл).
data class MediaChunkRecord(
    val mediaId: String,
    val chunkIndex: Int,
    val dataBytes: ByteArray? = null,
    val receivedAtMs: Long,
    val path: String? = null,
    val sizeBytes: Int = 0,
    val chunkSha256Hex: String? = null
)

// Статус передачи медиа/голосового сообщения (storage-schema §2, таблицы media_*).
enum class MediaStatus {
    PENDING, RECEIVING, RECEIVED, FAILED, DELETED;

    companion object {
        // Строка из события ядра (универсальный регистр) -> MediaStatus;
        // неизвестная строка — null, вызывающий решает, как пометить передачу.
        fun fromName(name: String): MediaStatus? =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }

        // Строка состояния события прогресса ядра (C5 FileTransferProgress:
        // sending | receiving | completed | failed) -> статус домена. Имена
        // набора не совпадают с именами статуса («completed» vs RECEIVED),
        // поэтому fromName здесь не подходит; null — строка вне набора.
        fun fromCoreState(name: String): MediaStatus? = when (name.lowercase()) {
            "sending" -> PENDING
            "receiving" -> RECEIVING
            "completed" -> RECEIVED
            "failed" -> FAILED
            else -> null
        }
    }
}

// Голосовое сообщение (voice_messages); PK — messageId.
// chunkIndex — индекс чанка внутри передачи, sizeBytes — размер чанка,
// durationMs — длительность аудио в мс, path — локальный путь к файлу.
data class VoiceMessageRecord(
    val messageId: String,
    val transferId: String,
    val chunkIndex: Int,
    val sizeBytes: Int,
    val durationMs: Long,
    val path: String,
    val status: MediaStatus,
    val createdAtMs: Long
)

// Направление передачи медиа (v4, A3-O05): входящая/исходящая — раздельный бюджет
// направлений возможен поверх этой колонки.
enum class TransferDirection { INCOMING, OUTGOING }

// Передача медиа (media_transfers); PK — transferId.
// Отслеживает прогресс приёма/отправки файла по чанкам для докачки после обрыва.
data class MediaTransferRecord(
    val transferId: String,
    val mediaId: String,
    val totalSizeBytes: Long,
    val totalChunks: Int,
    val receivedChunks: Int,
    val status: MediaStatus,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val direction: TransferDirection = TransferDirection.INCOMING,
    // Пауза оверлея (v6, §Ф5): причина и прогресс на её момент. Статус записи
    // при паузе остаётся RECEIVING — фаза PAUSED в хранилище не выражается.
    val pauseReason: TransferInterrupt? = null,
    val pauseReceivedChunks: Int? = null
)

// Контакт (contacts).
data class ContactRecord(
    val contactKeyHex: String,
    val displayName: String?,
    val addedAtMs: Long
)
