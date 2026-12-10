package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.MediaChunkGapPlanner
import spider.chat.domain.MediaStatus
import spider.chat.domain.RoomOpsCodec
import java.io.File

// Драйвер передачи файлов поверх файлового слоя ядра (F-z55): через фейковый
// CoreFileGateway доказываем complete / resume после прерывания / прогресс из
// core state (запись хранилища, обновляемая событиями ядра).
class FileTransferDriverTest {

    private val peer = "aa".repeat(32)
    private val transferId = "bb".repeat(32)

    private class FakeFileGateway : CoreFileGateway {
        val sentChunks = mutableListOf<Triple<Long, Long, ByteArray>>() // index, total, blob
        val wantCalls = mutableListOf<List<Long>>()
        var completed = mutableListOf<CompletedFile>()

        override fun sendChunk(
            peerKeyHex: String, transferIdHex: String, index: Long, total: Long,
            blob: ByteArray, chainHash: ByteArray
        ) {
            sentChunks.add(Triple(index, total, blob))
        }

        override fun takeCompleted(): List<CompletedFile> {
            val out = completed.toList()
            completed.clear()
            return out
        }

        override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) {
            wantCalls.add(indices)
        }
    }

    private fun driver(gateway: CoreFileGateway, db: File): Pair<FileTransferDriver, MediaChunkStore> {
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val store = MediaChunkStoreFactory.inline(repo)
        return FileTransferDriver(repo, gateway, store) to store
    }

    private fun tempDb() =
        File(kotlin.io.path.createTempDirectory(prefix = "ftd").toFile(), "ft.db")

    // Полная передача через ядро: все чанки ушли fileSendChunk, запись RECEIVED,
    // прогресс из core state записи хранилища.
    @Test
    fun transferThroughCoreCompletes() {
        val gateway = FakeFileGateway()
        val db = tempDb()
        val (driver, _) = driver(gateway, db)
        val data = ByteArray(MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt() * 2 + 100) { 0x11 }

        assertTrue(driver.sendFile(peer, transferId, data))
        val total = 3
        assertEquals(total, gateway.sentChunks.size, "чанки ушли через core fileSendChunk")
        assertEquals(total.toLong(), gateway.sentChunks.first().second)
        // Чанки склеиваются в исходные данные.
        val reassembled = gateway.sentChunks.sortedBy { it.first }.flatMap { it.third.toList() }.toByteArray()
        assertArrayEquals(data, reassembled)

        // Прогресс — из записи хранилища (core state), не из локальных догадок.
        val progress = driver.progressOf(transferId)
        assertEquals(MediaStatus.RECEIVED, progress?.status)
        assertEquals(total, progress?.receivedChunks)
    }

    // Завершённая сборка из ядра складывается через шов и помечается RECEIVED.
    @Test
    fun completedFromCoreIsStoredViaSeam() {
        val gateway = FakeFileGateway()
        val db = tempDb()
        val (driver, store) = driver(gateway, db)
        val payload = "file-body".toByteArray()
        gateway.completed.add(
            CompletedFile(transferId, payload, RoomOpsCodec.bytesToHex(ByteArray(32) { 0x01 }))
        )

        assertEquals(listOf(transferId), driver.pollCompleted())
        assertArrayEquals(payload, store.chunkOf(transferId, 0), "данные — через шов MediaChunkStore")
        assertEquals(MediaStatus.RECEIVED, driver.progressOf(transferId)?.status)
    }

    // Прерывание (смерть процесса): have=4 из 10 -> wantChunks ровно по недостающим [4..9].
    @Test
    fun resumeAfterInterruptionWantsExactlyMissingChunks() {
        val gateway = FakeFileGateway()
        val db = tempDb()
        val (driver, _) = driver(gateway, db)

        driver.resumeMissing(peer, transferId, have = (0 until 4).toSet(), total = 10)
        assertEquals(listOf(listOf(4L, 5L, 6L, 7L, 8L, 9L)), gateway.wantCalls,
            "докачка ровно по недостающим индексам, из core state")

        // Ничего не потеряно — want не зовём.
        driver.resumeMissing(peer, transferId, have = (0 until 10).toSet(), total = 10)
        assertEquals(1, gateway.wantCalls.size, "при полной записи want не вызывается")
    }

    // Без шлюза (тесты без нативной библиотеки) драйвер — no-op, не падает.
    @Test
    fun withoutGatewayDriverIsNoOp() {
        val db = tempDb()
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val driver = FileTransferDriver(repo, null, MediaChunkStoreFactory.inline(repo))
        assertTrue(!driver.sendFile(peer, transferId, byteArrayOf(1)))
        assertTrue(driver.pollCompleted().isEmpty())
        driver.resumeMissing(peer, transferId, emptySet(), 5) // не падает
    }
}
