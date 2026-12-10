package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import spider.chat.android.data.OutgoingResumeEntry
import spider.chat.domain.SentChunksBitmap

// Логика индикатора передач медиа: доля принятых чанков — чистая функция,
// поэтому проверяется на хосте (UI-компосейбл остаётся непокрытым by design).

// Запись возобновления из битмапа прогресса (§Ф5): ушедшие чанки живут
// битмапом реестра ядра, тест строит запись тем же представлением.
private fun resumeEntryOf(total: Int, sent: Set<Int>): OutgoingResumeEntry {
    val bitmap = SentChunksBitmap.of(total)!!
    sent.forEach { bitmap.mark(it) }
    return OutgoingResumeEntry(
        transferIdHex = "bb".repeat(32),
        peerKeyHex = "aa".repeat(32),
        mediaIdHex = "cc".repeat(32),
        totalChunks = total,
        totalSizeBytes = total * 1000L,
        bitmap = bitmap
    )
}

class MediaTransfersLogicTest {

    @Test
    fun zeroTotalGivesZeroFraction() {
        assertEquals(0f, transferFraction(0, 0))
        assertEquals(0f, transferFraction(5, 0))
    }

    @Test
    fun fractionOfReceivedChunks() {
        assertEquals(0.5f, transferFraction(1, 2))
        assertEquals(1f, transferFraction(3, 3))
    }

    @Test
    fun fractionClampedToUnit() {
        assertEquals(1f, transferFraction(7, 3))
        assertEquals(0f, transferFraction(-2, 4))
    }

    // Возобновление исходящей передачи (§Ф5 durable-resume): подпись называет чанк,
    // с которого передача продолжена — не «начато заново».
    @Test
    fun resumeLabelNamesContinuationPoint() {
        val entry = resumeEntryOf(8, setOf(0, 1, 2))
        assertEquals("продолжено с чанка 4 из 8", resumeLabelOf(entry))
    }

    // Новая передача и доправленная не получают подписи: возобновлять нечего.
    @Test
    fun resumeLabelAbsentWhenNothingToResume() {
        assertNull(resumeLabelOf(null))
        val fresh = resumeEntryOf(4, emptySet())
        assertNull(resumeLabelOf(fresh))
        val done = resumeEntryOf(4, setOf(0, 1, 2, 3))
        assertNull(resumeLabelOf(done))
    }
}
