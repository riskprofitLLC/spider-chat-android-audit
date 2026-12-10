package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.MediaChunkGapPlanner
import spider.chat.domain.MediaStatus
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.TransferInterrupt
import spider.chat.domain.TransferPhase
import java.io.File

// Драйвер передачи ведёт машину переходов общей модели (§Ф5) на пути отправки:
// Start -> Chunk* -> Complete, отказ — только с причиной из таксономии домена.
class FileTransferLifecycleDriverTest {

    private val peer = "aa".repeat(32)
    private val transferId = "bb".repeat(32)

    private class FakeFileGateway(val failAt: Int = -1, val failure: Exception = RuntimeException("io")) :
        CoreFileGateway {
        val sentChunks = mutableListOf<Long>()
        var completed = mutableListOf<CompletedFile>()

        override fun sendChunk(
            peerKeyHex: String,
            transferIdHex: String,
            index: Long,
            total: Long,
            blob: ByteArray,
            chainHash: ByteArray
        ) {
            if (index.toInt() == failAt) throw failure
            sentChunks.add(index)
        }

        override fun takeCompleted(): List<CompletedFile> {
            val out = completed.toList()
            completed.clear()
            return out
        }

        override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) = Unit
    }

    private fun tempDb() = File(kotlin.io.path.createTempDirectory(prefix = "ftl").toFile(), "ftl.db")

    private fun driver(gateway: CoreFileGateway, db: File): FileTransferDriver {
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        return FileTransferDriver(repo, gateway, MediaChunkStoreFactory.inline(repo))
    }

    // Успешная отправка:машина доходит до COMPLETED,причины остановки нет.
    @Test
    fun sendFileDrivesMachineToCompleted() {
        val db = tempDb()
        val d = driver(FakeFileGateway(), db)
        val data = ByteArray(MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt() * 2 + 100) { 0x11 }

        assertTrue(d.sendFile(peer, transferId, data))
        assertEquals(TransferPhase.COMPLETED, d.phaseOf(transferId))
       assertNull(d.interruptOf(transferId))
       assertEquals(MediaStatus.RECEIVED,d.progressOf(transferId)?.status)
   }

   // Обрыв на середине:FAILED с причиной CHANNEL_LOST,не немой отказ.
   @Test
   fun sendFailureFailsWithChannelLost() {
       val db = tempDb()
       val d = driver(FakeFileGateway(failAt = 1), db)

       assertFalse(d.sendFile(peer, transferId, ByteArray(MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt() * 3) { 0x22 }))
       assertEquals(TransferPhase.FAILED,d.phaseOf(transferId))
       assertEquals(TransferInterrupt.CHANNEL_LOST,d.interruptOf(transferId))
       assertEquals(MediaStatus.FAILED,d.progressOf(transferId)?.status)
   }

   // Ошибка протокола (битый hex):причина PROTOCOL,а не обрыв канала.
   @Test
   fun protocolErrorFailsWithProtocolReason() {
       val db = tempDb()
       val d = driver(FakeFileGateway(failAt = 0,NumberFormatException("bad hex")), db)

       assertFalse(d.sendFile(peer, transferId, ByteArray(10)))
       assertEquals(TransferInterrupt.PROTOCOL,d.interruptOf(transferId))
   }

   // Завершение из ядра:машина сверяет полный набор и даёт COMPLETED.
   @Test
   fun completedFromCoreDrivesMachineToCompleted() {
       val db = tempDb()
       val gateway = FakeFileGateway()
       val d = driver(gateway, db)
       gateway.completed.add(
           CompletedFile(transferId, ByteArray(64), RoomOpsCodec.bytesToHex(ByteArray(32) { 0x01 }))
       )

       assertEquals(listOf(transferId), d.pollCompleted())
       assertEquals(TransferPhase.COMPLETED, d.phaseOf(transferId))
       assertEquals(MediaStatus.RECEIVED, d.progressOf(transferId)?.status)
   }
}
