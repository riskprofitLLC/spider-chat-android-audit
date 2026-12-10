package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.DomainResult
import spider.chat.domain.MediaPauseRegistry
import spider.chat.domain.MediaRejection
import spider.chat.domain.MediaResumePlanner
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferLimits
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.TransferInterrupt
import spider.chat.domain.toTransferInterrupt
import spider.chat.domain.isTerminalTransfer
import spider.chat.domain.toTransferPhaseOrNull

// Терминальность статуса передачи (§Ф5): нетерминальный статус не виснет —
// у каждого есть причина и путь выхода, терминальность — общее правило домена.
class F5TerminalityTest {

    private fun record(
        status: MediaStatus,
        received: Int,
        total: Int,
        id: String = "aa"
    ): MediaTransferRecord = MediaTransferRecord(
        transferId = id,
        mediaId = "m1",
        totalSizeBytes = 1000L,
        totalChunks = total,
        receivedChunks = received,
        status = status,
        createdAtMs = 1L,
        updatedAtMs = 2L
    )

    // Нетерминальных ровно два статуса, и они помечены общим правилом домена.
    @Test
    fun nonTerminalStatusesAreExactlyPendingAndReceiving() {
        val nonTerminal = MediaStatus.entries.filter { !it.isTerminalTransfer() }
        assertEquals(listOf(MediaStatus.PENDING, MediaStatus.RECEIVING), nonTerminal)
    }

    // Терминальные фазы видны в цикле, удаление политикой — вне цикла.
    @Test
    fun terminalPhasesStayVisibleAndDeletedIsOutsideLifecycle() {
       assertTrue(MediaStatus.RECEIVED.isTerminalTransfer())
       assertTrue(MediaStatus.FAILED.isTerminalTransfer())
       assertNull(MediaStatus.DELETED.toTransferPhaseOrNull())
   }

    // Пауза (§Ф5): нетерминальная передача получает причину и выход —
    // реальный рост чанков либо терминальная фаза снимают паузу.
    @Test
    fun pausedNonTerminalHasReasonAndExit() {
        val registry = MediaPauseRegistry()
        val ids = registry.pauseTransfersOfPeer(
            records = listOf(record(MediaStatus.RECEIVING, 2, 8)),
            senderByTransfer = mapOf("aa" to "peer1"),
            peerKeyHex = "peer1",
            receivedAtPauseOf = { 2 }
        )
        assertEquals(listOf("aa"), ids)
        assertEquals(TransferInterrupt.PEER_GONE, registry.reasonOf("aa"))
        // Выход из паузы: рост принятых чанков сверх сохранённых на момент паузы.
        assertTrue(registry.clearOnProgress("aa", eventReceivedChunks = 3, terminalNow = false))
    }

    // Отказ политики приёма (§Ф5): нетерминальная передача выходит в FAILED
    // с причиной из перечисления домена, а не молчаливым статусом.
    @Test
    fun rejectedNonTerminalFailsLoudlyWithDomainReason() {
        val rejection = MediaTransferLimits.rejection(
            activeCount = 0,
            totalSizeBytes = Long.MAX_VALUE
        ) ?: error("файл вне предела обязан получить отказ политикой приёма")
        assertEquals(MediaRejection.FILE_TOO_LARGE, rejection)
        assertEquals(TransferInterrupt.LIMIT_EXCEEDED, rejection.toTransferInterrupt())
        assertFalse(rejection.toTransferInterrupt() == TransferInterrupt.UNKNOWN)
    }

    // Отказ отправки (§Ф5): причина из таксономии домена по исключению шлюза.
    @Test
    fun interruptedSendFailsWithDomainReason() {
        assertEquals(
            TransferInterrupt.PROTOCOL,
            IllegalArgumentException("bad").toTransferInterrupt()
       )
       assertEquals(
           TransferInterrupt.CHANNEL_LOST,
           IllegalStateException("io").toTransferInterrupt()
       )
   }

    // Возобновление после смерти процесса (§Ф5): план общего планировщика честно
    // помечает допущение префикса и называет недостающие индексы — путь выхода есть.
    @Test
    fun processDeathResumePlanIsExplicitAboutPrefixAssumption() {
        val r = record(MediaStatus.RECEIVING, 4, 10)
        when (val plan = MediaResumePlanner.planFromCounter(r)) {
            is DomainResult.Error -> throw AssertionError(plan.error.message)
            is DomainResult.Success -> {
                assertTrue(plan.value.assumesPrefix)
                assertEquals(listOf(4, 5, 6, 7, 8, 9), plan.value.missingIndices)
                assertTrue(plan.value.autoResumable)
            }
        }
    }

    // Рассогласование прогресса (§Ф5): отказ по классу причины перечислением,
    // а не молчаливый неверный план.
    @Test
    fun progressMismatchRefusesLoudlyByClass() {
        val r = record(MediaStatus.RECEIVING, 4, 10)
        when (val plan = MediaResumePlanner.planFromIndices(r, setOf(0, 1, 2, 3, 10))) {
            is DomainResult.Error -> assertTrue(plan.error.message.isNotBlank())
            is DomainResult.Success ->
                throw AssertionError("индекс вне диапазона обязан отказать возобновление")
        }
    }

    // Завершённая передача не перезапрашивается (§Ф5): терминальный статус —
    // выход без докачки.
    @Test
    fun completedRecordHasNoResumePath() {
        val r = record(MediaStatus.RECEIVED, 10, 10)
        when (val plan = MediaResumePlanner.planFromCounter(r)) {
            is DomainResult.Error -> Unit
            is DomainResult.Success -> assertFalse(plan.value.autoResumable)
        }
    }
}
