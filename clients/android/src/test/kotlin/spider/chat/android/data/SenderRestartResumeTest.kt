package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferRecord
import java.io.File

// Подготовка к resume передачи после РЕСТАРТА ОТПРАВИТЕЛЯ (core A1 в работе).
// Клиентская часть, которую можно доказать сейчас: состояние передачи хранится в
// durable storage, после «рестарта отправителя» (peer снова в сети) клиент
// перезапрашивает ровно недостающие чанки через fileWantChunks, пользователь видит
// ту же запись в RECEIVING с прогрессом, затем RECEIVED.
//
// Ждёт core (A1): персистентность исходящих передач на стороне отправителя и
// событие о переподключении пира с незавершёнными передачами — см. список в DECISIONS.
class SenderRestartResumeTest {

    private val sender = "aa".repeat(32)
    private val transferId = "bb".repeat(32)

    private class FakeFileGateway : CoreFileGateway {
        val sentChunks = mutableListOf<Long>()
        val wantCalls = mutableListOf<List<Long>>()
        var completed = mutableListOf<CompletedFile>()
        override fun sendChunk(
            peerKeyHex: String, transferIdHex: String, index: Long, total: Long,
            blob: ByteArray, chainHash: ByteArray
        ) { sentChunks.add(index) }
        override fun takeCompleted(): List<CompletedFile> {
            val out = completed.toList(); completed.clear(); return out
        }
        override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) {
            wantCalls.add(indices)
        }
    }

    private fun tempDb() =
        File(kotlin.io.path.createTempDirectory(prefix = "srr").toFile(), "srr.db")

    // Сценарий: отправитель умер на 4/10, рестартовал; приёмник видит peer снова в сети
    // и перезапрашивает недостающие чанки; запись всё время в durable storage.
    @Test
    fun senderRestartTriggersWantForMissingChunks() {
        val db = tempDb()
        val url = "jdbc:sqlite:${db.absolutePath}"
        val gateway = FakeFileGateway()

        // До «смерти отправителя»: запись RECEIVING 4/10 в durable БД.
        val repo1 = StorageFactory.durable(JdbcSqliteDriver(url))
        repo1.saveMediaTransfer(
            MediaTransferRecord(
                transferId = transferId, mediaId = "m1", totalSizeBytes = 10_000,
                totalChunks = 10, receivedChunks = 4, status = MediaStatus.RECEIVING,
                createdAtMs = 1000L, updatedAtMs = 1100L
            )
        )

        // «Рестарт процесса приёмника» + отправитель снова в сети: новый драйвер поверх
        // той же БД, onPeerReconnected -> wantChunks по недостающим.
        val repo2 = StorageFactory.durable(JdbcSqliteDriver(url))
        val driver = FileTransferDriver(repo2, gateway, MediaChunkStoreFactory.inline(repo2))
        driver.onPeerReconnected(sender)

        assertEquals(listOf(listOf(4L, 5L, 6L, 7L, 8L, 9L)), gateway.wantCalls,
            "после рестарта отправителя — want ровно по недостающим чанкам")
        val progress = driver.progressOf(transferId)
        assertEquals(MediaStatus.RECEIVING, progress?.status, "пользователь видит ту же запись в приёме")
        assertEquals(4, progress?.receivedChunks)
        assertEquals(10, progress?.totalChunks)

        // Завершение: все чанки дошли -> RECEIVED.
        gateway.completed.add(CompletedFile(transferId, ByteArray(10_000), "cc".repeat(32)))
        assertEquals(listOf(transferId), driver.pollCompleted())
        assertEquals(MediaStatus.RECEIVED, driver.progressOf(transferId)?.status)
    }

    // Без незавершённых передач при переподключении want не зовётся (нет шума).
    @Test
    fun reconnectWithoutPendingTransfersIsSilent() {
        val db = tempDb()
        val gateway = FakeFileGateway()
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        repo.saveMediaTransfer(
            MediaTransferRecord(
                transferId = transferId, mediaId = "m1", totalSizeBytes = 100,
                totalChunks = 1, receivedChunks = 1, status = MediaStatus.RECEIVED,
                createdAtMs = 1L, updatedAtMs = 2L
            )
        )
        val driver = FileTransferDriver(repo, gateway, MediaChunkStoreFactory.inline(repo))
        driver.onPeerReconnected(sender)
        assertTrue(gateway.wantCalls.isEmpty(), "завершённая передача не перезапрашивается")
    }
}
