package spider.chat.android.service

import spider.chat.domain.CallSessionState

// Связка сессий звонка с политикой ожидания (Ф5+Ф6 вместе): пока есть активная
// сессия (CALLING/RINGING/ACTIVE), swarm-FGS «запинена» на ACTIVE — опросы не
// замедляются посреди разговора; после ENDED/FAILED всех сессий политика
// возвращается к обычному выбору по условиям (не остаётся запиненной навсегда).
// Чистая логика над StandbyPolicy — покрывается хост-тестами.
class CallStandbyGuard(
    private val policy: StandbyPolicy
) {
    private val pinnedSessions = mutableSetOf<String>()

    // Состояние, которое держит FGS на высоком приоритете.
    val pinsStandby: (CallSessionState) -> Boolean = { state ->
        state == CallSessionState.CALLING ||
            state == CallSessionState.RINGING ||
            state == CallSessionState.ACTIVE
    }

    // Обновление по смене состояния сессии; возвращает, активен ли сейчас звонок.
    fun onSessionState(sessionIdHex: String, state: CallSessionState): Boolean {
        if (pinsStandby(state)) {
            pinnedSessions.add(sessionIdHex)
        } else {
            pinnedSessions.remove(sessionIdHex)
        }
        // Счётчик пинов = числу активных сессий (повторные события не раздувают его).
        policy.setCallPinCount(pinnedSessions.size)
        return callActive
    }

    // Есть ли сейчас активный звонок (хотя бы одна запиненная сессия).
    val callActive: Boolean
        get() = pinnedSessions.isNotEmpty()
}
