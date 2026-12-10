package spider.chat.domain

// Явная модель жизненного цикла звонка в домене (Ф5). Надстройка над
// CallSessionState: состояния сессии уже есть (CALLING/RINGING/ACTIVE/ENDED/
// FAILED - setup/ringing/established/ended/failed по спеке Ф5), но переходы
// между ними, причины отказа и состав участников нигде не описаны - клиенты
// вынуждены были догадываться. Контракты не меняются: коды состояний в
// CallSessionCodec заморожены, причины отказа живут только в домене.
//
 // Соответствие спеке Ф5: setup=CALLING, ringing=RINGING,
 // established=ACTIVE, ended=ENDED, failed=FAILED.

// Причина сбоя или завершения звонка. Домен-локальная таксономия: на провод
// не выводится (коды состояний call_signal заморожены контрактом), поэтому
// идентификатор причины - имя варианта, а не байт.
enum class CallFailureReason(val text: String) {
    NO_ANSWER("абонент не ответил"),
    DECLINED("абонент отклонил вызов"),
    BUSY("абонент занят другой сессией"),
    NETWORK("обрыв канала или отсутствие маршрута"),
    MEDIA("сбой медиасессии или кодека"),
    SIGNALLING("ошибка сигналинга"),
    TIMEOUT("таймаут сессии"),
    CANCELLED("отменено пользователем"),
    // Причина не пришла с событием ядра: явная «неизвестна», а не пустота.
    UNKNOWN("причина неизвестна")
}

// Снимок сессии с явной причиной исхода: FAILED без причины и ENDED без
// инициатора - неполная модель, поэтому причина обязательна в снимке.
data class CallSnapshot(
    val sessionIdHex: String,
    val state: CallSessionState,
    val participants: List<String>,
    val reason: CallFailureReason? = null,
    val updatedAtMs: Long = 0L
) {
    // Сессия в терминальной фазе: дальнейшие переходы запрещены.
    val isTerminal: Boolean
        get() = state == CallSessionState.ENDED || state == CallSessionState.FAILED
}

object CallLifecycle {

    // Явная таблица переходов сессии. Вперёд по лестнице
    // CALLING -> RINGING -> ACTIVE, из любой активной фазы в терминальную
    // (ENDED/FAILED), пропуск звонка (CALLING -> ACTIVE) допустим как ответ
    // без отдельного события звонка. Повтор того же состояния - идемпотентный
    // дубль события (аналог дедупа C1). Всё остальное - регресс или попытка
    // переиграть терминальную сессию.
    fun canTransition(from: CallSessionState, to: CallSessionState): Boolean {
        if (from == to) return true
        return when (from) {
            CallSessionState.CALLING ->
                to == CallSessionState.RINGING ||
                    to == CallSessionState.ACTIVE ||
                    to == CallSessionState.ENDED ||
                    to == CallSessionState.FAILED
            CallSessionState.RINGING ->
                to == CallSessionState.ACTIVE ||
                    to == CallSessionState.ENDED ||
                    to == CallSessionState.FAILED
            CallSessionState.ACTIVE ->
                to == CallSessionState.ENDED ||
                    to == CallSessionState.FAILED
            // Терминальные фазы не переигрываются.
            CallSessionState.ENDED, CallSessionState.FAILED -> false
        }
    }

    // Переход с явным отказом на нарушение таблицы.
    fun transition(from: CallSessionState, to: CallSessionState): DomainResult<Unit> =
        if (canTransition(from, to)) {
            DomainResult.Success(Unit)
        } else {
            DomainResult.Error(
                CoreError.Protocol.BadEnvelope(
                    "недопустимый переход звонка $from -> $to"
                )
            )
        }

    // Изменение состава участников между наборами. Событие ядра несёт полный
    // набор участников, поэтому дельта - разность множеств; дедуп по ключу
    // входит в саму форму набора (повторный join не дублируется).
    fun rosterDelta(previous: List<String>, next: List<String>): CallRosterDelta {
        val prev = previous.toSet()
        val newSet = next.toSet()
        return CallRosterDelta(
            joined = next.filter { it !in prev }.distinct(),
            left = previous.filter { it !in newSet }.distinct()
        )
    }

    // Сборка снимка из события ядра. Недопустимый переход (регресс состояния
    // или попытка переиграть терминальную сессию) не отбрасывается молча:
    // состояние события применяется - транспорт знает правду - но аномалия
    // возвращается вызывающему явно. FAILED без причины получает UNKNOWN:
    // сбой без объяснения недопустим.
    fun applyEvent(
        previous: CallSnapshot?,
        event: CoreEvent.CallSessionStateChanged,
        reason: CallFailureReason? = null
    ): CallApplyOutcome {
        val participants = if (event.participants.isNotEmpty()) {
            event.participants.distinct()
        } else {
            previous?.participants ?: emptyList()
        }
        val anomaly = if (previous != null && !canTransition(previous.state, event.state)) {
            "переход ${previous.state} -> ${event.state} не по таблице"
        } else {
            null
        }
        val effectiveReason = when (event.state) {
            CallSessionState.FAILED -> reason ?: CallFailureReason.UNKNOWN
            else -> null
        }
        return CallApplyOutcome(
            snapshot = CallSnapshot(
                sessionIdHex = event.sessionId,
                state = event.state,
                participants = participants,
                reason = effectiveReason,
                updatedAtMs = event.updatedAtMs
            ),
            anomaly = anomaly
        )
    }
}

// Дельта состава участников между двумя наборами событий.
data class CallRosterDelta(
    val joined: List<String>,
    val left: List<String>
)

// Результат применения события: снимок плюс явная аномалия перехода (null -
// переход по таблице).
data class CallApplyOutcome(
    val snapshot: CallSnapshot,
    val anomaly: String?
)
