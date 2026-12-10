package spider.chat.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

// Активные сессии звонка, собранные из сигнальных событий ядра.
// Домен не парсит payload call_signal: id сессии, участники и состояние приходят
// в событии CallSessionStateChanged готовыми.
class CallSessionStore {

    private val sessions = mutableMapOf<String, CallSession>()

    // Переходы состояний не по таблице CallLifecycle (регресс сессии, попытка
    // переиграть терминальную фазу). Состояние события применяется — транспорт
    // знает правду — но аномалия не исчезает молча: её видит вызывающий.
    private val anomalies = mutableListOf<String>()

    // Одно событие — одна пересборка модели сессии. Чистая функция события,
    // легко тестируется без корутин.
    fun onEvent(event: CoreEvent) {
        if (event !is CoreEvent.CallSessionStateChanged) return

        val sessionIdHex = event.sessionId
        val existing = sessions[sessionIdHex]
        // Снимок предыдущего состояния — вход таблицы переходов CallLifecycle.
        val previousSnapshot = existing?.let {
            CallSnapshot(sessionIdHex, it.state, it.participants, null, it.updatedAtMs)
        }
        val outcome = CallLifecycle.applyEvent(previousSnapshot, event)
        outcome.anomaly?.let { anomalies += "$sessionIdHex: $it" }
        sessions[sessionIdHex] = CallSession(
            sessionId = RoomOpsCodec.hexToBytes(sessionIdHex),
            participants = outcome.snapshot.participants,
            state = outcome.snapshot.state,
            createdAtMs = existing?.createdAtMs ?: event.updatedAtMs,
            updatedAtMs = event.updatedAtMs
        )
    }

    // Зафиксированные аномалии переходов (пусто — все события по таблице).
    fun lastAnomalies(): List<String> = anomalies.toList()

    fun session(sessionIdHex: String): CallSession? = sessions[sessionIdHex]

    fun sessions(): List<CallSession> = sessions.values.toList()

    // Подписка на поток событий ядра.
    fun start(scope: CoroutineScope, events: Flow<CoreEvent>): Job =
        scope.launch { events.collect { onEvent(it) } }
}
