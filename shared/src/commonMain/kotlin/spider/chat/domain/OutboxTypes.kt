package spider.chat.domain

// Состояния записи outbox (storage-schema section 2).
enum class OutboxState { PENDING, SENDING, SENT, FAILED }

// Запись WAL отправки: каноничные байты конверта до подтверждения доставки.
data class OutboxEntry(
    val id: Long,
    val roomIdHex: String,
    val envelopeRaw: ByteArray,
    val state: OutboxState,
    val attempts: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

// Исход неудачной попытки отправки: повторить через delayMs либо сдаться.
sealed interface RetryDecision {
    data class Retry(val delayMs: Long) : RetryDecision
    data object GiveUp : RetryDecision
}

// Политика ретраев outbox: attempts+1 и экспоненциальный backoff с потолком.
object OutboxBackoff {
    const val BASE_MS = 1000L
    const val MAX_MS = 60 * 1000L
    const val CAP_SHIFT = 16
    const val MAX_ATTEMPTS = 8

    // Задержка перед очередной попыткой: база * 2^(attempts-1), не выше потолка.
    fun delayMs(attempts: Int): Long {
        if (attempts <= 1) return BASE_MS
        var shift = attempts - 1
        if (shift > CAP_SHIFT) shift = CAP_SHIFT
        return minOf(MAX_MS, BASE_MS shl shift)
    }
}
