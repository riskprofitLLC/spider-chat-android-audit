package spider.chat.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Общий цикл дренажа outbox для клиентов (storage-schema §6): восстановление
// прерванных отправок на старте ядра и периодический дренаж по тику. Android и
// desktop поднимают один и тот же цикл вместо своих копий (F-36).
class OutboxRetryLoop(
    private val recoverInterrupted: (Long) -> Unit,
    private val drainOnce: (Long) -> DrainReport,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val tickMs: Long = DEFAULT_TICK_MS,
    // Бросивший проход не убивает цикл (Fz77): отказ уходит сюда, клиент
    // связывает свой лог. Отмена корутинки пробрасывается всегда.
    private val onPassError: (Throwable) -> Unit = {}
) {

    // Один полный проход «сейчас»: восстановление прерванных + дренаж очереди.
    fun runOnce(): DrainReport {
        val now = nowMs()
        recoverInterrupted(now)
        return drainOnce(now)
    }

    // Проход с защитой от исключения (Fz77): WAL §6 требует продолжать повторы,
    // один бросивший проход не оставляет запись застрявшей до перезапуска.
    // Отмена корутинки не проглатывается — иначе цикл перестаёт останавливаться.
    private fun passGuarded(block: () -> Unit) {
        try {
            block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            onPassError(error)
        }
    }

    // Цикл в scope: первый проход сразу, далее — каждые tickMs до отмены Job.
    // Шаги защищены по отдельности (Fz77): бросившее восстановление не мешает
    // дренажу того же прохода — для WAL §6 дренаж очереди важнее восстановления.
    fun start(scope: CoroutineScope): Job = scope.launch {
        val startNow = nowMs()
        passGuarded { recoverInterrupted(startNow) }
        passGuarded { drainOnce(startNow) }
        while (true) {
            delay(tickMs)
            val tickNow = nowMs()
            passGuarded { drainOnce(tickNow) }
        }
    }

    companion object {
        const val DEFAULT_TICK_MS = 5_000L

        // Фабрика над готовым дренажем: клиенты не дублируют связки лямбд.
        fun of(drainer: OutboxDrainer, tickMs: Long = DEFAULT_TICK_MS): OutboxRetryLoop =
            OutboxRetryLoop(drainer::recoverInterrupted, drainer::drainOnce, tickMs = tickMs)
    }
}