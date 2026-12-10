package spider.chat.android.ui

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.StorageFactory
import spider.chat.domain.CoreEvent
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferStateTracker
import spider.chat.domain.isTerminalTransfer
import java.io.File

// Робастность передачи медиа: каждое прерывание — complete/resumable/clean-fail
// с состоянием для UI; передача переживает смерть процесса (чанки в durable storage).
class MediaTransferRobustnessTest {

    // Каждое прерывание даёт определённый исход.
    @Test
    fun eachInterruptionHasDefinedOutcome() {
        // Процесс убит на середине — возобновляемо (чанки персистентны).
        val death = decideTransferOutcome(
            TransferInterruption.PROCESS_DEATH, receivedChunks = 3, totalChunks = 10,
            remainingBytes = 1000, storageFreeBytes = 0
        )
        assertTrue(death is TransferOutcome.Resumable)
        assertEquals(3, (death as TransferOutcome.Resumable).receivedChunks)

        // Сеть пропала — возобновляемо.
        assertTrue(
            decideTransferOutcome(
                TransferInterruption.NETWORK_LOST, 5, 10, 500, 0
            ) is TransferOutcome.Resumable
        )

        // Места не хватает на остаток — чистый отказ с цифрами.
        val low = decideTransferOutcome(
            TransferInterruption.LOW_STORAGE, 3, 10, remainingBytes = 10_000_000, storageFreeBytes = 1024
        )
        assertTrue(low is TransferOutcome.Failed)
        assertTrue((low as TransferOutcome.Failed).reason.contains("не хватает места"))

        // Места хватает — продолжаем (resumable).
        assertTrue(
            decideTransferOutcome(
                TransferInterruption.LOW_STORAGE, 3, 10, remainingBytes = 1024, storageFreeBytes = 10_000_000
            ) is TransferOutcome.Resumable
        )

        // Разрешение отозвано — всегда чистый отказ.
        val perm = decideTransferOutcome(
            TransferInterruption.PERMISSION_REVOKED, 9, 10, 0, Long.MAX_VALUE
        )
        assertTrue(perm is TransferOutcome.Failed)
        assertTrue((perm as TransferOutcome.Failed).reason.contains("отозван"))
    }

    // Терминальные статусы для UI.
    @Test
    fun terminalStatusesAreMarked() {
        assertTrue(MediaStatus.RECEIVED.isTerminalTransfer())
        assertTrue(MediaStatus.FAILED.isTerminalTransfer())
        assertTrue(MediaStatus.DELETED.isTerminalTransfer())
        assertTrue(!MediaStatus.RECEIVING.isTerminalTransfer())
        assertTrue(!MediaStatus.PENDING.isTerminalTransfer())
    }

    // Передача переживает смерть процесса: запись RECEIVING с чанками в durable БД,
    // после reopen она на месте и не терминальная — можно продолжить (resumable).
    @Test
    fun transferSurvivesProcessDeathOnDurableStorage() {
        val db = File(kotlin.io.path.createTempDirectory(prefix = "media-it").toFile(), "m.db")
        val url = "jdbc:sqlite:${db.absolutePath}"

        val first = StorageFactory.durable(JdbcSqliteDriver(url))
        val tracker1 = MediaTransferStateTracker(first)
        tracker1.onEvent(
            CoreEvent.MediaTransferProgress(
                transferId = "t1", mediaId = "m1",
                receivedChunks = 4, totalChunks = 10, status = MediaStatus.RECEIVING
            ),
            1000L
        )

        // «Смерть процесса»: новый экземпляр поверх того же файла БД.
        val second = StorageFactory.durable(JdbcSqliteDriver(url))
        val record = second.mediaTransfer("t1")
        assertEquals(MediaStatus.RECEIVING, record?.status)
        assertEquals(4, record?.receivedChunks)
        assertEquals(10, record?.totalChunks)
        assertTrue(!record!!.status.isTerminalTransfer(), "передача не терминальная — возобновляема после смерти процесса")

        // Продолжение после рестарта: следующие чанки обновляют ту же запись.
        val tracker2 = MediaTransferStateTracker(second)
        tracker2.onEvent(
            CoreEvent.MediaTransferProgress(
                transferId = "t1", mediaId = "m1",
                receivedChunks = 10, totalChunks = 10, status = MediaStatus.RECEIVED
            ),
            2000L
        )
        val done = second.mediaTransfer("t1")
        assertEquals(MediaStatus.RECEIVED, done?.status)
        assertEquals(10, done?.receivedChunks)
        assertTrue(done!!.status.isTerminalTransfer())
    }
}
