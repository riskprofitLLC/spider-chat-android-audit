package spider.chat.android.data

import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StorageRepository
import java.io.File

// Фейковый durable StorageRepository для тестов шва F-26: как будущая реализация A3,
// сам хранит outbox в файле (нетерминальные записи) и восстанавливает их при создании —
// поверх in-memory делегата, чтобы не дублировать всю схему хранилища.
class FakeDurableStorageRepository(
    private val backingFile: File,
    private val delegate: InMemoryStorageRepository = InMemoryStorageRepository().also { it.open() }
) : StorageRepository by delegate {

    init {
        // replay: durable-репозиторий восстанавливает outbox сам при старте.
        if (backingFile.isFile) {
            backingFile.readLines().forEach { line ->
                if (line.isBlank()) return@forEach
                val p = line.split("\t")
                if (p.size != 6) return@forEach
                val state = OutboxState.entries.firstOrNull { it.name == p[2] } ?: return@forEach
                if (state == OutboxState.SENT) return@forEach
                val raw = RoomOpsCodec.hexToBytes(p[5]) ?: return@forEach
                val id = delegate.enqueueOutbox(p[1], raw, p[4].toLong())
                repeat(p[3].toInt()) { delegate.bumpOutboxAttempts(id, p[4].toLong()) }
                if (state != OutboxState.PENDING) delegate.updateOutboxState(id, state, p[4].toLong())
            }
        }
    }

    private fun persist() {
        val body = OutboxState.entries
            .filter { it != OutboxState.SENT }
            .flatMap { delegate.outboxByState(it) }
            .sortedBy { it.id }
            .joinToString("") { e ->
                listOf(
                    e.id.toString(), e.roomIdHex, e.state.name,
                    e.attempts.toString(), e.updatedAtMs.toString(),
                    RoomOpsCodec.bytesToHex(e.envelopeRaw)
                ).joinToString("\t") + "\n"
            }
        backingFile.writeText(body)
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

    override fun restoreInterrupted(id: Long): Boolean {
        val ok = delegate.restoreInterrupted(id)
        if (ok) persist()
        return ok
    }

    override fun requeueFailed(id: Long, nowMs: Long): Boolean {
        val ok = delegate.requeueFailed(id, nowMs)
        if (ok) persist()
        return ok
    }
}
