package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.OutboxEntry
import spider.chat.domain.OutboxState
import java.io.File

// Журнал WAL отправки (§6): outbox живёт в памяти процесса, поэтому без журнала
// после убийства процесса ОС или перезагрузки неотправленные конверты терялись —
// гейт Ф6 «выживание без потери сообщений» не выполнялся.
class DurableOutboxStorageTest {

    // Нетерминальные записи переживают «смерть процесса»: новое хранилище над тем
    // же файлом возвращает их с состоянием и байтами конверта.
    @Test
    fun pendingAndSendingEntriesSurviveProcessDeath() {
        val file = journalFile()
        val raw = ByteArray(48) { it.toByte() }
        val storage = DurableOutboxStorage(freshRepo(), file)
        storage.enqueueOutbox("aa".repeat(32), raw, 1000L)
        val sendingId = storage.enqueueOutbox("bb".repeat(32), raw, 2000L)
        storage.updateOutboxState(sendingId, OutboxState.SENDING, 3000L)

        val restored = DurableOutboxStorage(freshRepo(), file)
        val pending = restored.outboxByState(OutboxState.PENDING).single()
        assertEquals("aa".repeat(32), pending.roomIdHex)
        assertTrue(raw.contentEquals(pending.envelopeRaw))
        assertEquals(1000L, pending.createdAtMs)

        val sending = restored.outboxByState(OutboxState.SENDING).single()
        assertEquals("bb".repeat(32), sending.roomIdHex)
        assertTrue(raw.contentEquals(sending.envelopeRaw))
    }

    // Терминальное sent в журнал не пишется: после рестарта доставленное не
    // возвращается в очередь и не уходит вторым разом (дубля доставки нет).
    @Test
    fun sentEntriesAreNotRestoredAfterRestart() {
        val file = journalFile()
        val storage = DurableOutboxStorage(freshRepo(), file)
        val id = storage.enqueueOutbox("cc".repeat(32), ByteArray(8) { 1 }, 100L)
        storage.updateOutboxState(id, OutboxState.SENT, 200L)

        val restored = DurableOutboxStorage(freshRepo(), file)
        assertTrue(
            OutboxState.entries.flatMap { restored.outboxByState(it) }.isEmpty(),
            "журнал не должен держать терминальные записи"
        )
    }

    // failed сохраняется с attempts: после рестарта backoff повторов не сбрасывается,
    // а requeueFailed (F-z101) возвращает запись в очередь как живую.
    @Test
    fun failedEntryKeepsAttemptsAndCanBeRequeuedAfterRestart() {
        val file = journalFile()
        val storage = DurableOutboxStorage(freshRepo(), file)
        val id = storage.enqueueOutbox("dd".repeat(32), ByteArray(8) { 2 }, 100L)
        repeat(3) { storage.bumpOutboxAttempts(id, 200L) }
        storage.updateOutboxState(id, OutboxState.FAILED, 300L)

        val restored = DurableOutboxStorage(freshRepo(), file)
        val failed = restored.outboxByState(OutboxState.FAILED).single()
        assertEquals(3, failed.attempts)
        assertTrue(
            restored.requeueFailed(failed.id, 400L),
            "возврат failed в очередь обязан работать после рестарта"
        )
        assertEquals(
            1,
            restored.outboxByState(OutboxState.PENDING).size,
            "после requeueFailed запись снова в очереди"
        )
    }

    private fun freshRepo(): InMemoryStorageRepository =
        InMemoryStorageRepository().also { it.open() }

    private fun journalFile(): File =
        File.createTempFile("outbox-journal", ".tsv").also { it.deleteOnExit() }
}