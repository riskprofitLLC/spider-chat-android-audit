package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import spider.chat.domain.MediaChunkGapPlanner
import java.io.File
import java.nio.file.Files

// Хеш и нарезка вложения для media_ref: final_hash обязан быть настоящим SHA-256
// содержимого, а число чанков — по общим границам MediaChunkGapPlanner (иначе
// получатель запросит WANT по другим индексам).
class AttachmentHasherTest {

    @Test
    fun sha256OfKnownContentMatchesVector() {
        val file = Files.createTempFile("spider-att", ".bin").toFile()
        file.writeBytes("abc".toByteArray(Charsets.UTF_8))
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            AttachmentHasher.sha256Hex(file)
        )
        file.delete()
    }

    @Test
    fun sha256OfLargeStreamedContentMatchesVector() {
        // Поток читается блоками по 64 КБ — сверяем на размере больше блока.
        val file = Files.createTempFile("spider-att-big", ".bin").toFile()
        val bytes = ByteArray(200 * 1024) { (it % 251).toByte() }
        file.writeBytes(bytes)
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, AttachmentHasher.sha256Hex(file))
        file.delete()
    }

    @Test
    fun sha256OfMissingFileIsNullNotStub() {
        val missing = File(System.getProperty("java.io.tmpdir"), "spider-att-absent-${System.nanoTime()}")
        assertNull(AttachmentHasher.sha256Hex(missing))
    }

    @Test
    fun chunkCountFollowsSharedPlannerBounds() {
        val chunk = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toLong()
        assertEquals(0, AttachmentHasher.chunkCount(0L), "пустой файл не даёт чанков")
        assertEquals(0, AttachmentHasher.chunkCount(-5L), "отрицательный размер не даёт чанков")
        assertEquals(1, AttachmentHasher.chunkCount(1L))
        assertEquals(1, AttachmentHasher.chunkCount(chunk))
        assertEquals(2, AttachmentHasher.chunkCount(chunk + 1))
        assertEquals(2, AttachmentHasher.chunkCount(chunk * 2))
        assertEquals(3, AttachmentHasher.chunkCount(chunk * 2 + 1))
    }

    @Test
    fun chunkCountAgreesWithPlannerChunkBoundsSize() {
        // Границы клиента и общий планировщик обязаны совпасть по числу чанков.
        for (size in listOf(0L, 1L, 1000L, 65536L, 65537L, 300000L)) {
            assertEquals(
                MediaChunkGapPlanner.chunkBounds(size.toInt()).size,
                AttachmentHasher.chunkCount(size),
                "расхождение нарезки на размере $size"
            )
        }
    }
}