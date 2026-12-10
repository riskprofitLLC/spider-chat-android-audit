package spider.chat.android.data

import spider.chat.domain.OutboxEntry
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StorageRepository
import java.io.File

// Журнал WAL отправки (storage-schema §6): outbox живёт в памяти процесса, поэтому
// после убийства процесса ОС или перезагрузки неотправленные конверты терялись —
// гейт Ф6 «выживание без потери сообщений» не выполнялся. Журнал держит
// нетерминальные записи (pending/sending/failed) в файле приложения; sent —
// терминальное состояние, в журнал не пишется и после рестарта не возвращается.
// Делегат — по интерфейсу StorageRepository (шов F-26): обёртка работает и поверх
// in-memory, и (в тестах hazard'а) поверх durable-реализации.
class DurableOutboxStorage(
    private val delegate: StorageRepository,
    private val journalFile: File
) : StorageRepository by delegate {

    init {
        replay()
    }

    override fun enqueueOutbox(roomIdHex: String, envelopeRaw: ByteArray, nowMs: Long): Long {
        val id = delegate.enqueueOutbox(roomIdHex, envelopeRaw, nowMs)
        persist()
        return id
    }

    override fun updateOutboxState(id: Long, state: OutboxState, nowMs: Long) {
        delegate.updateOutboxState(id, state, nowMs)
        persist()
    }

    override fun bumpOutboxAttempts(id: Long, nowMs: Long) {
        delegate.bumpOutboxAttempts(id, nowMs)
        persist()
    }

    // Явный повтор после терминального failed (F-z101): attempts обнуляются,
    // запись снова в очереди — persisted-состояние обязано это увидеть.
    override fun requeueFailed(id: Long, nowMs: Long): Boolean {
        val requeued = delegate.requeueFailed(id, nowMs)
        if (requeued) persist()
        return requeued
    }

    // Перезапись журнала текущим набором нетерминальных записей делегата.
    private fun persist() {
        val entries = OutboxState.entries
            .filter { it != OutboxState.SENT }
            .flatMap { delegate.outboxByState(it) }
            .sortedBy { it.id }
        val body = entries.joinToString("") { entry -> encode(entry) + "\n" }
        journalFile.parentFile?.mkdirs()
        // Запись через временный файл: обрыв на середине не оставляет битый журнал.
        val tmp = File(journalFile.parentFile, journalFile.name + ".tmp")
        tmp.writeText(body)
        if (!tmp.renameTo(journalFile)) {
            tmp.copyTo(journalFile, overwrite = true)
            tmp.delete()
        }
    }

    // Восстановление после смерти процесса/перезагрузки: записи возвращаются в
    // новое хранилище с сохранением состояния и attempts; идентификаторы назначает
    // делегат заново (UI-подпись «outbox #id» косметическая).
    private fun replay() {
        if (!journalFile.isFile) return
        journalFile.readLines().forEach { line ->
            if (line.isBlank()) return@forEach
            val parts = line.split("\t")
            if (parts.size != FIELDS) return@forEach
            val state = OutboxState.entries.firstOrNull { it.name == parts[2] } ?: return@forEach
            if (state == OutboxState.SENT) return@forEach
            val attempts = parts[3].toIntOrNull() ?: 0
            val createdAtMs = parts[4].toLongOrNull() ?: 0L
            val updatedAtMs = parts[5].toLongOrNull() ?: createdAtMs
            val raw = hexToBytes(parts[6]) ?: return@forEach
            val id = delegate.enqueueOutbox(parts[1], raw, createdAtMs)
            repeat(attempts.coerceAtLeast(0)) { delegate.bumpOutboxAttempts(id, updatedAtMs) }
            if (state != OutboxState.PENDING) {
                delegate.updateOutboxState(id, state, updatedAtMs)
            }
        }
    }

    private fun encode(entry: OutboxEntry): String = listOf(
        entry.id.toString(),
        entry.roomIdHex,
        entry.state.name,
        entry.attempts.toString(),
        entry.createdAtMs.toString(),
        entry.updatedAtMs.toString(),
        RoomOpsCodec.bytesToHex(entry.envelopeRaw)
    ).joinToString("\t")

    // Битая строка журнала не должна ронять восстановление: пропускаем её.
    private fun hexToBytes(hex: String): ByteArray? = try {
        RoomOpsCodec.hexToBytes(hex)
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: NumberFormatException) {
        null
    }

    companion object {
        // Имя файла журнала в каталоге приложения.
        const val JOURNAL_NAME = "outbox-journal.tsv"

        // Полей в строке журнала.
        const val FIELDS = 7

        // Файл журнала для каталога приложения — единственная точка пути.
        fun journalFileIn(filesDir: File): File = File(filesDir, JOURNAL_NAME)
    }
}