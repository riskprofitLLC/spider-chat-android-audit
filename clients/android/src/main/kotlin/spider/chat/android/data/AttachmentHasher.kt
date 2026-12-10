package spider.chat.android.data

import spider.chat.domain.MediaChunkGapPlanner
import spider.chat.domain.RoomOpsCodec
import java.io.File
import java.security.MessageDigest

// Хеш содержимого вложения для media_ref (final_hash): медиа-слой ядра сверяет
// им собранный файл, поэтому в конверте должен идти настоящий SHA-256 байтов,
// а не заглушка. Чистая функция над файлом — проверяется хостовым тестом.
object AttachmentHasher {

    // SHA-256 файла в нижнем регистре hex; null — файл недоступен (пикер отозван,
    // кэш вычистили), вызывающий обязан дать отказ, а не подписать заглушкой.
    fun sha256Hex(file: File): String? {
        if (!file.isFile || !file.canRead()) return null
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            // hex через общий RoomOpsCodec, а не своей копией формата.
            RoomOpsCodec.bytesToHex(digest.digest())
        } catch (e: Exception) {
            null
        }
    }

    // Число чанков нарезки по размеру файла — границы берём у общего
    // MediaChunkGapPlanner, иначе клиент и ядро разойдутся в WANT (F-32/F-36).
    fun chunkCount(sizeBytes: Long): Int {
        if (sizeBytes <= 0L) return 0
        val chunkSize = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toLong()
        return ((sizeBytes + chunkSize - 1) / chunkSize).toInt()
    }
}