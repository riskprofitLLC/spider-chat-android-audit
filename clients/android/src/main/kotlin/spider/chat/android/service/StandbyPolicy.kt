package spider.chat.android.service

import java.util.concurrent.TimeUnit

// Режимы ожидания фонового swarm (линия Ф6 «разумная экономия батареи» рядом с
// FGS-выживанием): ACTIVE — экран включён / идёт зарядка / был недавний трафик;
// REDUCED_POLL — трафик был недавно, но экран выключен и зарядки нет; IDLE —
// самый дешёвый режим: долгое отсутствие трафика. Каждый режим задаёт свои
// интервалы опроса; выживание при этом не регрессит — SF-pump и дренаж остаются
// конечными по интервалу, сообщение после часа офлайна уходит/приходит и в IDLE.
enum class StandbyMode { ACTIVE, REDUCED_POLL, IDLE }

// Профиль интервалов опроса для режима: все циклы swarm читают его вместо
// захардкоженных констант, поэтому смена режима меняет частоту пробуждений.
data class PollProfile(
    // Таймаут опроса событий ядра (events().next) и пауза на холостой выдаче.
    val eventPollTimeoutMs: Long,
    val eventPollIdleMs: Long,
    // Интервал цикла дренажа outbox.
    val outboxRetryMs: Long,
    // Интервал повторного анонса ключа в DHT после успеха.
    val announceReintervalMs: Long,
    // Интервал поиска пира в DHT.
    val peerLookupMs: Long,
    // Интервал watchdog- alarma (страховка FGS).
    val watchdogMs: Long
) {
    companion object {
        // ACTIVE — прежние константы циклов (сейчас зелёные гейты держатся на них).
        val ACTIVE = PollProfile(
            eventPollTimeoutMs = 100,
            eventPollIdleMs = 50,
            outboxRetryMs = 3_000,
            announceReintervalMs = 15_000,
            peerLookupMs = 3_000,
            watchdogMs = TimeUnit.MINUTES.toMillis(15)
        )
        // REDUCED_POLL — экран выключен, трафик был в пределах часа.
        val REDUCED_POLL = PollProfile(
            eventPollTimeoutMs = 1_000,
            eventPollIdleMs = 250,
            outboxRetryMs = 15_000,
            announceReintervalMs = 60_000,
            peerLookupMs = 15_000,
            watchdogMs = TimeUnit.MINUTES.toMillis(15)
        )
        // IDLE — самый дешёвый: трафика не было больше часа. Интервалы конечные,
        // поэтому доставка после часа офлайна в этом режиме не регрессит.
        val IDLE = PollProfile(
            eventPollTimeoutMs = 5_000,
            eventPollIdleMs = 1_000,
            outboxRetryMs = 60_000,
            announceReintervalMs = 5 * 60_000,
            peerLookupMs = 60_000,
            watchdogMs = TimeUnit.MINUTES.toMillis(30)
        )
    }
}

// Наблюдаемые условия выбора режима: экран, зарядка, время последнего трафика.
data class StandbyConditions(
    val screenOn: Boolean,
    val isCharging: Boolean,
    val lastTrafficAtMs: Long,
    val nowMs: Long
)

// Чистая функция выбора режима (хост-тесты покрывают переходы):
// зарядка или включённый экран — всегда ACTIVE; трафик в пределах 5 минут —
// ACTIVE; в пределах часа — REDUCED_POLL; дальше — IDLE.
fun standbyModeFor(c: StandbyConditions): StandbyMode {
    if (c.isCharging || c.screenOn) return StandbyMode.ACTIVE
    val sinceTrafficMs = c.nowMs - c.lastTrafficAtMs
    return when {
        sinceTrafficMs <= ACTIVE_TRAFFIC_WINDOW_MS -> StandbyMode.ACTIVE
        sinceTrafficMs <= REDUCED_TRAFFIC_WINDOW_MS -> StandbyMode.REDUCED_POLL
        else -> StandbyMode.IDLE
    }
}

// Окно «недавнего» трафика для ACTIVE и для REDUCED_POLL.
const val ACTIVE_TRAFFIC_WINDOW_MS = 5 * 60_000L
const val REDUCED_TRAFFIC_WINDOW_MS = 60 * 60_000L

// Процесс-широкая политика режима ожидания: хранит последнее известное состояние
// экрана/зарядки и время последнего трафика, пересчитывает режим по условиям.
// Во время активного звонка (Ф5) политика «запинена» — режим всегда ACTIVE,
// чтобы FGS не снижал частоту опроса посреди разговора (Ф6+F5 вместе).
// Потокобезопасно: mode и условия — @Volatile, циклы читают profile без блокировок.
class StandbyPolicy {
    @Volatile
    var mode: StandbyMode = StandbyMode.ACTIVE
        private set

    @Volatile
    var screenOn: Boolean = true
        private set

    @Volatile
    var isCharging: Boolean = false
        private set

    @Volatile
    var lastTrafficAtMs: Long = System.currentTimeMillis()
        private set

    // Число активных «пинов» звонка: пока > 0, режим принудительно ACTIVE.
    private var callPinCount = 0

    // Звонок активен (CALLING/RINGING/ACTIVE) — политика запинена на ACTIVE.
    val callPinned: Boolean
        get() = callPinCount > 0

    // Запинить политику на время звонка (FGS держит высокий приоритет опроса).
    fun pinCall() {
        callPinCount++
        recompute()
    }

    // Снять пин звонка: режим возвращается к обычной политике по условиям.
    fun unpinCall() {
        if (callPinCount > 0) callPinCount--
        recompute()
    }

    // Синхронизация счётчика пинов с числом активных сессий звонка (mesh):
    // вызывается guard'ом, чтобы повторные события не раздували счётчик.
    fun setCallPinCount(count: Int) {
        callPinCount = count.coerceAtLeast(0)
        recompute()
    }

    // Входящий/исходящий конверт или ack — «трафик»: сдвигает окно ACTIVE.
    fun noteTraffic(nowMs: Long) {
        lastTrafficAtMs = nowMs
    }

    // Обновление наблюдаемых условий (null — не менять) и пересчёт режима.
    // Возвращает актуальный режим после обновления.
    fun update(
        screenOn: Boolean? = null,
        isCharging: Boolean? = null,
        nowMs: Long = System.currentTimeMillis()
    ): StandbyMode {
        if (screenOn != null) this.screenOn = screenOn
        if (isCharging != null) this.isCharging = isCharging
        return update(
            StandbyConditions(this.screenOn, this.isCharging, lastTrafficAtMs, nowMs)
        )
    }

    fun update(conditions: StandbyConditions): StandbyMode {
        lastConditions = conditions
        recompute()
        return mode
    }

    private var lastConditions =
        StandbyConditions(screenOn = true, isCharging = false, lastTrafficAtMs, System.currentTimeMillis())

    // Режим = ACTIVE при пине звонка, иначе по условиям (самый дешёвый допустимый).
    private fun recompute() {
        val next = if (callPinned) {
            StandbyMode.ACTIVE
        } else {
            standbyModeFor(lastConditions)
        }
        if (next != mode) mode = next
    }

    // Профиль текущего режима — единая точка чтения интервалов для всех циклов.
    val profile: PollProfile
        get() = when (mode) {
            StandbyMode.ACTIVE -> PollProfile.ACTIVE
            StandbyMode.REDUCED_POLL -> PollProfile.REDUCED_POLL
            StandbyMode.IDLE -> PollProfile.IDLE
        }
}
