package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.CallEndContext
import spider.chat.domain.CallFailureReason
import spider.chat.domain.CallSessionState
import spider.chat.domain.MediaPauseOverlay
import spider.chat.domain.MediaPauseRegistry
import spider.chat.domain.fromContext
import spider.chat.domain.MediaRejection
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.PausedTransfer
import spider.chat.domain.TransferInterrupt
import spider.chat.domain.TransferPhase
import spider.chat.domain.toTransferInterrupt
import spider.chat.domain.toTransferPhaseOrNull

// Применение доменной модели Ф5 (shared) в клиенте Android: вывод передач и
// звонков — чистые функции общей модели, тесты на хосте без компосейблов.
// Локальных копий модели нет: пауза, причины отказа и терминальность — домен.
class F5ModelViewsTest {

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

    @Test
    fun everyPhaseHasDistinctLabel() {
        val labels = TransferPhase.entries.map { transferPhaseLabel(it) }
        assertEquals(TransferPhase.entries.size, labels.toSet().size)
        labels.forEach { assertTrue(it.isNotBlank()) }
        assertEquals("приостановлена", transferPhaseLabel(TransferPhase.PAUSED))
    }

    @Test
    fun inFlightCardShowsProgressWithoutError() {
        val view = transferCardView(record(MediaStatus.RECEIVING, 1, 2))
        assertEquals("в полёте", view.phaseLabel)
        assertEquals(0.5f, view.fraction)
        assertFalse(view.isError)
        assertNull(view.reasonText)
        assertFalse(view.terminal)
    }

    @Test
    fun failedCardShowsDomainReason() {
        val view = transferCardView(
            record(MediaStatus.FAILED, 1, 4),
            TransferInterrupt.HASH_MISMATCH
        )
        assertEquals("ошибка", view.phaseLabel)
        assertTrue(view.isError)
        assertEquals("не сошёлся хеш файла", view.reasonText)
    }

    // Отказ политики приёма (§Ф5): детализированная подпись варианта перечисления
    // важнее общей подписи таксономии — иначе в карточке оставалось только
    // «предел политики приёма» без чисел решения.
    @Test
    fun refusedCardShowsDetailedPolicyReason() {
        val label = policyRefusalLabel(
            PolicyRefusal(
                rejection = MediaRejection.FILE_TOO_LARGE,
                activeCount = 0,
                maxActive = 4,
                maxFileBytes = 64L * 1024 * 1024
            )
        )
        val view = transferCardView(
            record(MediaStatus.FAILED, 0, 2000),
            interrupt = TransferInterrupt.LIMIT_EXCEEDED,
            refusalLabel = label
        )
        assertEquals(label, view.reasonText)
        assertTrue(view.isError)
        assertTrue(view.terminal)
    }

    // Без детализированной подписи карточка падает на общую причину таксономии (§Ф5).
    @Test
    fun refusedCardFallsBackToInterruptText() {
        val view = transferCardView(
            record(MediaStatus.FAILED, 0, 2000),
            interrupt = TransferInterrupt.LIMIT_EXCEEDED
        )
        assertEquals(TransferInterrupt.LIMIT_EXCEEDED.text, view.reasonText)
    }

    @Test
    fun deletedRecordFallsBackToStorageLabel() {
        val view = transferCardView(record(MediaStatus.DELETED, 0, 0))
        // DELETED вне цикла — общего отображения статуса в фазу нет.
        assertNull(record(MediaStatus.DELETED, 0, 0).status.toTransferPhaseOrNull())
       assertTrue(view.isError)
   }

    // Пауза (§Ф5): оверлей домена перекрывает RECEIVING — карточка показывает
    // «приостановлена», а не «в полёте».
    @Test
    fun pausedCardShowsPausedPhaseNotInFlight() {
        val view = transferCardView(
            record(MediaStatus.RECEIVING, 2, 8),
            interrupt = TransferInterrupt.PEER_GONE,
            pause = PausedTransfer(TransferInterrupt.PEER_GONE, receivedAtPause = 2)
        )
        assertEquals("приостановлена", view.phaseLabel)
        assertEquals("отправитель недоступен", view.reasonText)
        assertFalse(view.terminal)
    }

    // Терминальная запись паузу не воскрешает (§Ф5): COMPLETED остаётся завершённой.
    @Test
    fun terminalRecordIsNotResurrectedByPause() {
        val view = transferCardView(
            record(MediaStatus.RECEIVED, 8, 8),
            pause = PausedTransfer(TransferInterrupt.PEER_GONE, receivedAtPause = 2)
        )
        assertEquals("завершена", view.phaseLabel)
        assertTrue(view.terminal)
    }

    // Правило обрыва пира — общая функция домена (§Ф5), клиент её не дублирует.
    @Test
    fun peerGonePausesOnlyHisUnfinishedTransfers() {
        val records = listOf(
            record(MediaStatus.RECEIVING, 2, 8, "t1"),
            record(MediaStatus.RECEIVING, 1, 8, "t2"),
            record(MediaStatus.RECEIVED, 8, 8, "t3")
        )
        val senders = mapOf("t1" to "peer1", "t2" to "peer2", "t3" to "peer1")
        val paused = MediaPauseOverlay.transfersToPauseOnPeerGone(
            records, senders, "peer1", emptySet()
        )
        assertEquals(listOf("t1"), paused)
    }

    // Снятие паузы по потоку прогресса — правило общей модели домена (§Ф5).
    @Test
    fun pauseClearsOnTerminalOrRealProgress() {
        assertTrue(
            MediaPauseOverlay.shouldClearPauseOnProgress(
                receivedAtPause = 3, eventReceivedChunks = 3, terminalNow = true
            )
        )
        assertTrue(
            MediaPauseOverlay.shouldClearPauseOnProgress(
                receivedAtPause = 3, eventReceivedChunks = 4, terminalNow = false
            )
        )
        assertFalse(
            MediaPauseOverlay.shouldClearPauseOnProgress(
                receivedAtPause = 3, eventReceivedChunks = 3, terminalNow = false
            )
       )
   }

    // Реестр пауз домена держит причину и прогресс на момент паузы (§Ф5):
    // оверлей клиента — этот реестр, а не своя копия правил.
    @Test
    fun registryKeepsReasonAndProgressOfPause() {
        val registry = MediaPauseRegistry()
        val ids = registry.pauseTransfersOfPeer(
            records = listOf(record(MediaStatus.RECEIVING, 2, 8)),
            senderByTransfer = mapOf("aa" to "peer1"),
            peerKeyHex = "peer1",
            receivedAtPauseOf = { 2 }
        )
        assertEquals(listOf("aa"), ids)
        assertEquals(TransferInterrupt.PEER_GONE, registry.reasonOf("aa"))
        assertEquals(2, registry.receivedAtPauseOf("aa"))
    }

    // Классификация исключения шлюза отправки — общая функция домена (§Ф5):
    // протокольные ошибки отделяются от обрыва канала причиной в UI.
    @Test
    fun exceptionClassificationComesFromDomain() {
        assertEquals(
            TransferInterrupt.PROTOCOL,
            NumberFormatException("bad hex").toTransferInterrupt()
       )
       assertEquals(
           TransferInterrupt.CHANNEL_LOST,
           RuntimeException("io").toTransferInterrupt()
       )
   }

   // Причина отказа звонка — маппинг общего домена из контекста клиента (§Ф5).
   @Test
   fun callFailureReasonComesFromSharedTaxonomy() {
       assertEquals(
           CallFailureReason.NETWORK,
           CallFailureReason.UNKNOWN.fromContext(CallEndContext.PEER_GONE)
      )
      assertEquals(
          CallFailureReason.CANCELLED,
          CallFailureReason.UNKNOWN.fromContext(CallEndContext.LOCAL_CANCEL)
      )
      assertEquals(
          CallFailureReason.UNKNOWN,
          CallFailureReason.UNKNOWN.fromContext(CallEndContext.UNKNOWN_EVENT)
      )
   }

   @Test
   fun failedCallLabelCarriesReason() {
      val label = callStateLabelWithReason(CallSessionState.FAILED, CallFailureReason.NETWORK)
      assertTrue(label.startsWith("сбой"), label)
      assertTrue(label.contains(CallFailureReason.NETWORK.text), label)
      // ENDED причину не показывает — завершение не отказ.
      assertEquals(
          callStateLabel(CallSessionState.ENDED),
          callStateLabelWithReason(CallSessionState.ENDED, CallFailureReason.NETWORK)
      )
   }

   // Подписи отказов политики приёма (§Ф5): when по вариантам перечисления домена —
   // каждый вариант покрыт явно и несёт числа решения отказа.
   @Test
   fun policyRefusalLabelsCoverEveryRejectionVariant() {
      val tooLarge = policyRefusalLabel(
          PolicyRefusal(
              rejection = MediaRejection.FILE_TOO_LARGE,
              activeCount = 0,
              maxActive = 4,
              maxFileBytes = 64L * 1024 * 1024
          )
      )
      assertTrue(tooLarge.contains("предел"), tooLarge)
      assertTrue(tooLarge.contains("64"), tooLarge)

      val tooMany = policyRefusalLabel(
          PolicyRefusal(
              rejection = MediaRejection.TOO_MANY_ACTIVE,
              activeCount = 4,
              maxActive = 4,
              maxFileBytes = 64L * 1024 * 1024
          )
      )
      assertTrue(tooMany.contains("одновременных передач"), tooMany)
      assertTrue(tooMany.contains("4/4"), tooMany)

      // Исчерпывающий when: новый вариант перечисления ломает сборку теста.
      MediaRejection.entries.forEach { variant ->
          assertTrue(policyRefusalLabel(PolicyRefusal(variant, 1, 4, 1L)).isNotBlank())
      }
   }
}
