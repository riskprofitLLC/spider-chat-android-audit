package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.RoomOpsCodec
import java.io.File
import java.security.MessageDigest

// Шов MediaChunkStore: обе реализации (inline v4 / file-backed v5-seam) проходят один
// контракт — round-trip, hash-проверка, удаление, выживание «смерти процесса».
class MediaChunkStoreTest {

    private fun durableRepo(db: File) =
        StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))

    private fun tempDb(name: String) =
        File(kotlin.io.path.createTempDirectory(prefix = "mcs").toFile(), name)

    private fun stores(): List<Pair<String, MediaChunkStore>> {
        val db = tempDb("s.db")
        val repo = durableRepo(db)
        val dir = File(db.parentFile, "media")
        return listOf(
            "inline" to MediaChunkStoreFactory.inline(repo),
            "file-backed" to MediaChunkStoreFactory.fileBacked(repo, dir)
        )
    }

    // Один контракт для обеих реализаций: save -> chunkOf round-trip.
    @Test
    fun bothImplementationsRoundTripChunks() {
        for ((name, store) in stores()) {
            val data = "chunk-data-$name".toByteArray()
            store.saveChunk("m1", 0, data, 1000L)
            assertArrayEquals(data, store.chunkOf("m1", 0), "$name: round-trip чанка")
            assertNull(store.chunkOf("m1", 1), "$name: чужого чанка нет")
        }
    }

    // File-backed: данные лежат в файле вне БД, в БД — path/size/sha256, dataBytes=null.
    @Test
    fun fileBackedStoresDataInFileWithHashMetadata() {
        val db = tempDb("fb.db")
        val repo = durableRepo(db)
        val dir = File(db.parentFile, "media")
        val store = MediaChunkStoreFactory.fileBacked(repo, dir)
        val data = ByteArray(100) { 0x5A }
        store.saveChunk("m9", 3, data, 1000L)

        val record = repo.mediaChunksOf("m9").single()
        assertNull(record.dataBytes, "file-backed: dataBytes в БД null")
        assertTrue(record.path!!.endsWith("m9/3.bin"), "путь файла по DESIGN §2")
        assertEquals(100, record.sizeBytes)
        assertEquals(
            RoomOpsCodec.bytesToHex(MessageDigest.getInstance("SHA-256").digest(data)),
            record.chunkSha256Hex
        )
        assertTrue(File(record.path!!).isFile, "файл чанка на диске")
        assertArrayEquals(data, store.chunkOf("m9", 3))
    }

    // File-backed: чтение сверяет sha256 — битый файл отклоняется.
    @Test
    fun fileBackedRejectsCorruptedChunkFile() {
        val db = tempDb("corrupt.db")
        val repo = durableRepo(db)
        val dir = File(db.parentFile, "media")
        val store = MediaChunkStoreFactory.fileBacked(repo, dir)
        store.saveChunk("m2", 0, "original".toByteArray(), 1000L)
        val path = repo.mediaChunksOf("m2").single().path!!
        File(path).writeBytes("tampered".toByteArray())
        assertNull(store.chunkOf("m2", 0), "хеш не совпал — чанк отклонён")
    }

    // File-backed переживает «смерть процесса»: новый экземпляр над теми же файлами+БД.
    @Test
    fun fileBackedSurvivesProcessDeath() {
        val db = tempDb("death.db")
        val url = "jdbc:sqlite:${db.absolutePath}"
        val dir = File(db.parentFile, "media")
        val data = "survive".toByteArray()

        MediaChunkStoreFactory.fileBacked(durableRepo(db), dir).saveChunk("m3", 0, data, 1L)

        // «Смерть процесса»: новые repo + store поверх тех же БД и каталога.
        val store2 = MediaChunkStoreFactory.fileBacked(durableRepo(db), dir)
        assertArrayEquals(data, store2.chunkOf("m3", 0), "чанк пережил смерть процесса (файл + метаданные в БД)")
    }

    // deleteMedia чистит и файл, и запись — для обеих реализаций.
    @Test
    fun deleteMediaCleansUp() {
        for ((name, store) in stores()) {
            store.saveChunk("m4", 0, byteArrayOf(1), 1L)
            store.saveChunk("m4", 1, byteArrayOf(2), 1L)
            store.deleteMedia("m4")
            assertNull(store.chunkOf("m4", 0), "$name: чанк удалён")
            assertNull(store.chunkOf("m4", 1), "$name: чанк удалён")
        }
        // file-backed: каталог медиа удалён с диска.
        val db = tempDb("del.db")
        val repo = durableRepo(db)
        val dir = File(db.parentFile, "media")
        val store = MediaChunkStoreFactory.fileBacked(repo, dir)
        store.saveChunk("m5", 0, byteArrayOf(1), 1L)
        store.deleteMedia("m5")
        assertTrue(!File(dir, "m5").exists(), "каталог медиа удалён с диска")
    }
}
