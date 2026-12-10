package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.ui.FileTransfer
import spider.chat.ui.TransferState
import spider.chat.ui.formatBytes
import spider.chat.ui.nextStep

// Хост-тесты скелета передачи файлов: шаги прогресса и форматирование размера.
// Модели FileTransfer / TransferState / nextStep / formatBytes взяты из shared
// (spider.chat.ui), дубли в clients/android удалены.
class AttachmentTransferTest {

    @Test
    fun nextStepSteadilyDrivesTransferToDone() {
        val transfer = FileTransfer(1, "файл.bin", 1000, 0L, TransferState.IN_PROGRESS)
        var current = transfer
        var i = 0
        while (i < 100 && current.state != TransferState.DONE) {
            current = nextStep(current)
            i++
        }
        assertEquals(TransferState.DONE, current.state)
        assertEquals(1000L, current.sentBytes)
        assertEquals(1f, current.progress, 0.001f)
        assertEquals(100, current.percent)
    }

    @Test
    fun emptyFileIsTransferredImmediately() {
        val transfer = FileTransfer(2, "пустой.txt", 0, 0L, TransferState.IN_PROGRESS)
        val done = nextStep(transfer)
        assertEquals(TransferState.DONE, done.state)
        assertEquals(0L, done.sentBytes)
        assertEquals(1f, done.progress)
    }

    @Test
    fun nextStepDoesNotChangeDoneTransfer() {
        val transfer = FileTransfer(3, "отправлено.pdf", 500, 500L, TransferState.DONE)
        assertEquals(transfer, nextStep(transfer))
    }

    @Test
    fun formatBytes() {
        assertEquals("5 Б", formatBytes(5))
        assertEquals("-1 Б", formatBytes(-1))
        assertEquals("1 КБ", formatBytes(1024))
        assertEquals("1 МБ", formatBytes(1024 * 1024))
        assertEquals("1 ГБ", formatBytes(1024L * 1024 * 1024))
    }
}
