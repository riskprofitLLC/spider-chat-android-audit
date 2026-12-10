package spider.chat.domain

// Состояние UI звонка, выведенное из домена (сессии CallSessionStore + входящий
// offer). Клиенты не держат собственных копий логики «идёт ли звонок» —
// фаза вычисляется одной чистой функцией, тестируемой без UI.
enum class CallUiPhase {
    // Звонка нет: ни входящего offer, ни живой сессии.
    IDLE,
    // Исходящий вызов или ожидание ответа (CALLING/RINGING).
    OUTGOING,
    // Входящий offer без нашего ответа.
    INCOMING,
    // Разговор установлен (ACTIVE).
    ACTIVE
}

// Снимок для экрана звонка. sessionIdHex == null только в IDLE.
data class CallUiState(
    val phase: CallUiPhase,
    val sessionIdHex: String?,
    // Момент перехода в текущую фазу (для таймера разговора); для IDLE — nowMs.
    val startedAtMs: Long,
    val participants: List<String>
) {
    val isActive: Boolean get() = phase != CallUiPhase.IDLE
}

object CallUiStateDeriver {

    // Приоритет: входящий offer важнее исходящей сессии (пользователь должен
    // увидеть входящий вызов), живая сессия важнее отсутствия звонка.
    // Терминальные сессии (ENDED/FAILED) игнорируются.
    // locallyEnded — сессии, завершённые локально; remoteEnded — сессии, по
    // которым пришёл кадр bye/decline от пира (C3 v2.2): обе группы не должны
    // всплывать ни как входящий offer, ни как активный звонок.
    fun derive(
        sessions: List<CallSession>,
        pendingOffer: CallSignalOp?,
        nowMs: Long,
        locallyEnded: Set<String> = emptySet(),
        remoteEnded: Set<String> = emptySet()
    ): CallUiState {
        val ended = locallyEnded + remoteEnded
        if (pendingOffer != null && pendingOffer.sessionIdHex !in ended) {
            return CallUiState(
                phase = CallUiPhase.INCOMING,
                sessionIdHex = pendingOffer.sessionIdHex,
                startedAtMs = nowMs,
                participants = emptyList()
            )
        }
        val live = sessions
            .filter { it.state != CallSessionState.ENDED && it.state != CallSessionState.FAILED }
            .filter { RoomOpsCodec.bytesToHex(it.sessionId) !in ended }
            .maxByOrNull { it.updatedAtMs }
            ?: return CallUiState(CallUiPhase.IDLE, null, nowMs, emptyList())
        val sessionIdHex = RoomOpsCodec.bytesToHex(live.sessionId)
        return when (live.state) {
            CallSessionState.ACTIVE ->
                CallUiState(CallUiPhase.ACTIVE, sessionIdHex, live.updatedAtMs, live.participants)
            else ->
                CallUiState(CallUiPhase.OUTGOING, sessionIdHex, live.updatedAtMs, live.participants)
        }
    }
}

// Длительность разговора для таймера: mm:ss, при часе и больше — h:mm:ss.
fun formatCallDuration(elapsedMs: Long): String {
    val totalSeconds = (elapsedMs.coerceAtLeast(0L)) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    fun two(n: Long): String = if (n < 10) "0$n" else n.toString()
    return if (hours > 0) {
        "$hours:${two(minutes)}:${two(seconds)}"
    } else {
        "${two(minutes)}:${two(seconds)}"
    }
}
