package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.MediaRejection
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferLimits
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.PausedTransfer
import spider.chat.domain.TransferInterrupt

// Честный исход отправки вложения (§Ф5): отказ политики с причиной из перечисления
// домена, раздельные судьбы конверта и байтов, прогресс из фактических чанков.
class AttachmentSendModelTest {

    private fun record(
        status: MediaStatus,
        received: Int,
        total: Int = 4
    ) = MediaTransferRecord(
        transferId = "aa",
        mediaId = "bb",
        totalSizeBytes = 400L,
        totalChunks = total,
        receivedChunks = received,
        status = status,
        createdAtMs = 1L,
        updatedAtMs = 2L
    )

    // Пустое имя и неизвестный размер — отказ до отправки, а не молчаливая посылка.
    @Test
    fun refusalNamesMissingInputs() {
        assertEquals("без имени файла", attachmentRefusalReason("  ", 10L, 0))
        assertEquals("неизвестный размер файла", attachmentRefusalReason("файл", null, 0))
    }

    // Предел размера (§Ф5): причина — вариант перечисления домена с числами решения.
    @Test
    fun refusalNamesFileLimitFromDomainEnumeration() {
        val reason = attachmentRefusalReason(
            "большой.bin",
            MediaTransferLimits.MAX_FILE_BYTES + 1,
            0
        )
        assertTrue(reason!!.startsWith("файл больше предела"), "причина из домена: $reason")
    }

    // Предел числа активных передач (§Ф5): отказ с причиной и счётчиком.
    @Test
    fun refusalNamesActiveLimitFromDomainEnumeration() {
        val reason = attachmentRefusalReason(
            "файл.bin",
            100L,
            MediaTransferLimits.MAX_ACTIVE_TRANSFERS
        )
        assertTrue(reason!!.startsWith("слишком много одновременных передач"), "$reason")
    }

    // В пределах политики — отказа нет.
    @Test
    fun noRefusalWithinPolicy() {
        assertNull(attachmentRefusalReason("файл.bin", 100L, 0))
    }

    // Исход «отправлен» называет transferId и outbox — не немое «отправлено».
    @Test
    fun sentOutcomeLabelNamesTransferAndOutbox() {
        val label = attachmentOutcomeLabel(AttachmentOutcome.Sent(7L, "abcdef1234"))
        assertTrue(label.contains("outbox #7"), label)
        assertTrue(label.contains("abcdef12"), label)
    }

    // Исход «только конверт» честно говорит, что байты не ушли, и называет причину.
    @Test
    fun envelopeOnlyLabelAdmitsBytesDidNotGo() {
        val label = attachmentOutcomeLabel(
            AttachmentOutcome.EnvelopeOnly(3L, TransferInterrupt.PEER_GONE)
        )
        assertTrue(label.contains("байты не ушли"), label)
        assertTrue(label.contains(TransferInterrupt.PEER_GONE.text), label)
    }

    // Отказ политики показывает текст причины домена.
    @Test
    fun refusedLabelCarriesReasonText() {
        val label = attachmentOutcomeLabel(
            AttachmentOutcome.Refused(MediaTransferLimits.rejectionReason(0, Long.MAX_VALUE)!!)
        )
        assertTrue(label.startsWith("вложение не отправлено"), label)
    }

    // Переданные байты — из фактических чанков записи (§Ф5), не из таймера.
    @Test
    fun sentBytesComeFromChunksOfRecord() {
        assertEquals(200L, sentBytesOf(record(MediaStatus.RECEIVING, received = 2), 400L))
        assertEquals(0L, sentBytesOf(null, 400L))
        assertEquals(0L, sentBytesOf(record(MediaStatus.RECEIVING, received = 2, total = 0), 400L))
    }

    // Без записи передача инициирована (§Ф5): нулевой прогресс без локальных догадок.
    @Test
    fun viewWithoutRecordIsInitiated() {
        val view = outgoingTransferView(null)
        assertEquals("инициирована", view.phaseLabel)
        assertEquals(0f, view.fraction)
        assertTrue(!view.terminal)
    }

    // Пауза поверх записи (§Ф5): фаза PAUSED с причиной из оверлея домена.
    @Test
    fun pausedViewShowsPhaseAndReason() {
        val view = outgoingTransferView(
            record = record(MediaStatus.RECEIVING, received = 2),
            pause = PausedTransfer(TransferInterrupt.CHANNEL_LOST, 2)
        )
        assertEquals("приостановлена", view.phaseLabel)
        assertEquals(TransferInterrupt.CHANNEL_LOST.text, view.reasonText)
        assertTrue(!view.terminal)
    }

    // Завершённая передача терминальна (§Ф5): кнопка повтора не воскрешает её.
    @Test
    fun completedViewIsTerminal() {
        val view = outgoingTransferView(record(MediaStatus.RECEIVED, received = 4))
        assertEquals("завершена", view.phaseLabel)
        assertTrue(view.terminal)
    }

    // Отказ политики приёма виден текстом причины (§Ф5), а не немым FAILED.
    @Test
    fun rejectionLabelWinsOverGenericInterrupt() {
        val view = outgoingTransferView(
            record = record(MediaStatus.FAILED, received = 0),
            interrupt = TransferInterrupt.LIMIT_EXCEEDED,
            refusalLabel = "файл больше предела (64 МБ)"
        )
        assertEquals("файл больше предела (64 МБ)", view.reasonText)
        assertTrue(view.isError)
    }
}
