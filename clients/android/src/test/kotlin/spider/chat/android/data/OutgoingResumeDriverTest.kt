package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.MediaChunkGapPlanner
import spider.chat.domain.MediaStatus
import spider.chat.domain.TransferInterrupt
import spider.chat.domain.TransferPhase
import java.io.File

// Исходящая передача с обрывом и возвратом связи (§Ф5): пауза с причиной,
// докачка по недостающим индексам записи, а не повтор файла с нуля.
class OutgoingResumeDriverTest {

    private val peer = "aa".repeat(32)
    private val otherPeer = "ff".repeat(32)
    private val transferId = "bb".repeat(32)

    // Шлюз с хуком прерывания: на заданном индексе вызывает внешнее воздействие
    // (обрыв канала) и только потом отправляет чанк — имитация обрыва в полёте.
    private class InterruptingGateway : CoreFileGateway {
        var interruptAt: Int = -1
        var onInterrupt: () -> Unit = {}
        val sentChunks = mutableListOf<Long>()

        override fun sendChunk(
            peerKeyHex: String,
            transferIdHex: String,
            index: Long,
            total: Long,
            blob: ByteArray,
            chainHash: ByteArray
        ) {
            // Обрыв на этом чанке: чанк не доходит до провода.
            if (index.toInt() == interruptAt) {
                onInterrupt()
                return
            }
            sentChunks.add(index)
        }

        override fun takeCompleted(): List<CompletedFile> = emptyList()
        override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) = Unit
    }

    private fun tempDb() = File(kotlin.io.path.createTempDirectory(prefix = "out").toFile(), "out.db")

    private fun driver(gateway: CoreFileGateway, db: File): FileTransferDriver {
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        return FileTransferDriver(repo, gateway, MediaChunkStoreFactory.inline(repo))
    }

    private fun data(chunks: Int) =
        ByteArray(MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt() * chunks) { 0x33 }

    // Обрыв на середине: отказ с причиной CHANNEL_LOST, прогресс первых чанков цел.
    @Test
    fun channelLossMidSendFailsWithReason() {
        val gateway = InterruptingGateway().apply {
            interruptAt = 1
            onInterrupt = { throw IllegalStateException("канал оборван") }
        }
        val d = driver(gateway, tempDb())

        assertFalse(d.sendFile(peer, transferId, data(3)))
        assertEquals(listOf(0L), gateway.sentChunks)
        assertEquals(TransferPhase.FAILED, d.phaseOf(transferId))
        assertEquals(TransferInterrupt.CHANNEL_LOST, d.interruptOf(transferId))
        assertEquals(MediaStatus.FAILED, d.progressOf(transferId)?.status)
    }

    // Обрыв посреди передачи (§Ф5): явная пауза с причиной, отправка не продолжается.
    @Test
    fun channelLossInFlightPausesWithReason() {
        val gateway = InterruptingGateway()
        val db = tempDb()
        val d = driver(gateway, db)
        gateway.interruptAt = 1
        gateway.onInterrupt = { d.pauseOutgoingOfPeer(peer) }

        assertFalse(d.sendFile(peer, transferId, data(3)), "передача остановлена паузой")
        assertEquals(listOf(0L), gateway.sentChunks)
        assertEquals(TransferPhase.PAUSED, d.phaseOf(transferId))
        assertEquals(TransferInterrupt.CHANNEL_LOST, d.interruptOf(transferId))
        // Пауза отображается в RECEIVING (§Ф5): durable-запись согласована с фазой.
        assertEquals(MediaStatus.RECEIVING, d.progressOf(transferId)?.status)
    }

    // Возврат связи (§Ф5): докачка по плану — ушедший чанк не повторяется.
    @Test
    fun resumeAfterChannelReturnSendsOnlyMissingChunks() {
        val gateway = InterruptingGateway()
        val db = tempDb()
        val d = driver(gateway, db)
        gateway.interruptAt = 1
        gateway.onInterrupt = { d.pauseOutgoingOfPeer(peer) }
        assertFalse(d.sendFile(peer, transferId, data(3)))

        // Канал вернулся: обрыва больше нет.
        gateway.interruptAt = -1
        gateway.onInterrupt = {}
        assertEquals(listOf(transferId), d.resumeOutgoingOfPeer(peer))
        assertEquals(listOf(0L, 1L, 2L), gateway.sentChunks, "повтора чанка 0 нет")
        assertEquals(TransferPhase.COMPLETED, d.phaseOf(transferId))
    }

    // Докачка после отказа отправки (§Ф5): ушедшие чанки не шлём повторно.
    @Test
    fun failedOutgoingResumesOnlyMissingChunks() {
        val gateway = InterruptingGateway().apply {
            interruptAt = 1
            onInterrupt = { throw IllegalStateException("канал оборван") }
        }
        val db = tempDb()
        val d = driver(gateway, db)

        assertFalse(d.sendFile(peer, transferId, data(3)))
        assertEquals(listOf<Long>(0L), gateway.sentChunks)

        // Канал вернулся: докачка идёт с чанка 1 (§Ф5).
        gateway.interruptAt = -1
        gateway.onInterrupt = {}
        assertEquals(listOf(transferId), d.resumeOutgoingOfPeer(peer))
        assertEquals(listOf<Long>(0L, 1L, 2L), gateway.sentChunks)
    }

    // Пауза без удержанных байтов (§Ф5): передачу не воскрешаем молча — возобновления нет.
    @Test
    fun pauseWithoutRetainedBytesHasNothingToResume() {
        val gateway = InterruptingGateway()
        val db = tempDb()
        val d = driver(gateway, db)
        assertTrue(d.registerOutgoing(transferId, "cc".repeat(32), 100L, 2, peer))
        assertTrue(d.pauseOutgoingOfPeer(otherPeer).isEmpty(), "чужой пир наши передачи не трогает")
        assertEquals(listOf(transferId), d.pauseOutgoingOfPeer(peer))
        assertEquals(TransferPhase.PAUSED, d.phaseOf(transferId))
        assertEquals(TransferInterrupt.CHANNEL_LOST, d.interruptOf(transferId))
        // Байты не удерживались (передача не начиналась): возобновлять нечего.
        assertTrue(d.resumeOutgoingOfPeer(peer).isEmpty())
    }
}
