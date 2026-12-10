package spider.chat.android.data

import spider.chat.domain.MediaChunkRecord
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StorageRepository
import java.io.File
import java.security.MessageDigest

// Шов хранения чанков медиа (подготовка к file-backed v5, DESIGN-file-backed-media.md):
// сегодня — inline в БД (v4, media_chunks.data), после v5 — файлы files/media/<id>/<chunk>.bin
// с path/size/sha256 в БД. Переключение — одна строка в фабрике ниже, контракт и тесты
// (MediaChunkStoreTest) общие для обеих реализаций.
interface MediaChunkStore {
    // Атомарная запись чанка (tmp + rename для file-backed).
    fun saveChunk(mediaId: String, chunkIndex: Int, data: ByteArray, receivedAtMs: Long)
    // Чтение чанка; file-backed сверяет sha256 с записью в БД. null — чанка нет или хеш не совпал.
    fun chunkOf(mediaId: String, chunkIndex: Int): ByteArray?
    // Удаление всех чанков медиа (wipe/удаление сообщения).
    fun deleteMedia(mediaId: String)
}

object MediaChunkStoreFactory {
    // Текущая реализация: inline-чанки в БД (v4).
    fun inline(storage: StorageRepository): MediaChunkStore = InlineMediaChunkStore(storage)

    // File-backed (v5): чанк — файл files/media/<mediaId>/<chunkIndex>.bin, в БД —
    // path/sizeBytes/chunkSha256Hex (dataBytes=null). Работает уже на текущей схеме v4.
    fun fileBacked(storage: StorageRepository, mediaDir: File): MediaChunkStore =
        FileMediaChunkStore(storage, mediaDir)
}

// Inline-вариант: как сейчас, media_chunks.data в БД.
class InlineMediaChunkStore(
    private val storage: StorageRepository
) : MediaChunkStore {
    override fun saveChunk(mediaId: String, chunkIndex: Int, data: ByteArray, receivedAtMs: Long) {
        storage.saveMediaChunk(
            MediaChunkRecord(
                mediaId = mediaId, chunkIndex = chunkIndex, dataBytes = data,
                receivedAtMs = receivedAtMs
            )
        )
    }

    override fun chunkOf(mediaId: String, chunkIndex: Int): ByteArray? =
        storage.mediaChunksOf(mediaId).firstOrNull { it.chunkIndex == chunkIndex }?.dataBytes

    override fun deleteMedia(mediaId: String) {
        // v4 inline: чанки удаляются вместе с записью через saveMediaChunk с пустыми данными
        // — точнее, удаляем запись медиа целиком по mediaId.
        for (chunk in storage.mediaChunksOf(mediaId)) {
            storage.saveMediaChunk(
                MediaChunkRecord(
                    mediaId = mediaId, chunkIndex = chunk.chunkIndex,
                    dataBytes = null, receivedAtMs = chunk.receivedAtMs,
                    path = null, sizeBytes = 0, chunkSha256Hex = null
                )
            )
        }
    }
}

// File-backed вариант по DESIGN §2: данные — в файле, в БД только метаданные + хеш.
class FileMediaChunkStore(
    private val storage: StorageRepository,
    private val mediaDir: File
) : MediaChunkStore {

    override fun saveChunk(mediaId: String, chunkIndex: Int, data: ByteArray, receivedAtMs: Long) {
        val dir = File(mediaDir, mediaId).apply { mkdirs() }
        val finalFile = File(dir, "$chunkIndex.bin")
        val tmp = File(dir, "$chunkIndex.bin.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(finalFile)) {
            tmp.copyTo(finalFile, overwrite = true)
            tmp.delete()
        }
        val sha = RoomOpsCodec.bytesToHex(MessageDigest.getInstance("SHA-256").digest(data))
        storage.saveMediaChunk(
            MediaChunkRecord(
                mediaId = mediaId, chunkIndex = chunkIndex, dataBytes = null,
                receivedAtMs = receivedAtMs,
                path = finalFile.absolutePath,
                sizeBytes = data.size,
                chunkSha256Hex = sha
            )
        )
    }

    override fun chunkOf(mediaId: String, chunkIndex: Int): ByteArray? {
        val record = storage.mediaChunksOf(mediaId).firstOrNull { it.chunkIndex == chunkIndex }
            ?: return null
        val path = record.path ?: return record.dataBytes // fallback на inline (миграция v4->v5)
        val file = File(path)
        if (!file.isFile) return null
        val data = file.readBytes()
        // Integrity: хеш из БД сверяется с прочитанным файлом (DESIGN §2).
        val expected = record.chunkSha256Hex
        if (expected != null) {
            val actual = RoomOpsCodec.bytesToHex(MessageDigest.getInstance("SHA-256").digest(data))
            if (actual != expected) return null
        }
        return data
    }

    override fun deleteMedia(mediaId: String) {
        for (chunk in storage.mediaChunksOf(mediaId)) {
            chunk.path?.let { File(it).delete() }
            storage.saveMediaChunk(
                MediaChunkRecord(
                    mediaId = mediaId, chunkIndex = chunk.chunkIndex,
                    dataBytes = null, receivedAtMs = chunk.receivedAtMs,
                    path = null, sizeBytes = 0, chunkSha256Hex = null
                )
            )
        }
        File(mediaDir, mediaId).deleteRecursively()
    }
}
