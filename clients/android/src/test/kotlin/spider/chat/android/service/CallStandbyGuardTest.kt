package spider.chat.android.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.ui.callSessionView
import spider.chat.android.ui.mapCallSessionEvent
import spider.chat.domain.CallSessionState
import spider.chat.domain.CallSessionStore
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.RoomOpsCodec

// Взаимодействие FGS-выживания (Ф6) и активного звонка (Ф5): активный звонок
// пинит политику ожидания на ACTIVE (сервис держит высокий приоритет опроса),
// входящий звонок в самом дешёвом режиме всплывает и соединяется, после конца
// звонка политика возвращается к обычному выбору — не остаётся запиненной.
class CallStandbyGuardTest {

    private val sessionId = ByteArray(32) { 0x42 }
    private val sessionIdHex = RoomOpsCodec.bytesToHex(sessionId)
    private val session2Hex = RoomOpsCodec.bytesToHex(ByteArray(32) { 0x43 })

    // Политика в самом дешёвом допустимом режиме: экран выключен, зарядки нет,
    // трафика не было 2 часа.
    private fun policyInIdle(): StandbyPolicy {
        val policy = StandbyPolicy()
        policy.noteTraffic(0)
        policy.update(screenOn = false, isCharging = false, nowMs = 2 * 60 * 60_000)
        assertEquals(StandbyMode.IDLE, policy.mode)
        return policy
    }

    private fun event(state: CallSessionState, sessionHex: String = sessionIdHex, atMs: Long = 1000L) =
        mapCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(
                sessionIdBytes32 = RoomOpsCodec.hexToBytes(sessionHex),
                stateCode = state.code,
                participants = listOf("aa".repeat(32)),
                updatedAtMs = atMs
            )
        )

    // Активный звонок держит FGS на высоком приоритете: политика запинена на
    // ACTIVE, профиль — быстрые опросы и короткий watchdog, даже если условия
    // разрешают IDLE.
    @Test
    fun activeCallPinsStandbyPolicyToActive() {
        val policy = policyInIdle()
        val guard = CallStandbyGuard(policy)

        assertTrue(guard.onSessionState(sessionIdHex, CallSessionState.ACTIVE))
        assertTrue(policy.callPinned)
        assertEquals(StandbyMode.ACTIVE, policy.mode, "во время звонка режим принудительно ACTIVE")
        assertEquals(PollProfile.ACTIVE, policy.profile, "FGS держит быстрые интервалы опроса")

        // Условия ухудшились (экран выключен, трафика нет) — пин это перекрывает.
        policy.noteTraffic(0)
        policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000)
        assertEquals(StandbyMode.ACTIVE, policy.mode, "пин звонка не даёт уйти в IDLE посреди разговора")
        assertEquals(PollProfile.ACTIVE.watchdogMs, policy.profile.watchdogMs)
    }

    // Смена режима ожидания не роняет сессию звонка: состояние в общей модели
    // не меняется от standby-переходов, пока звонок активен.
    @Test
    fun standbyTransitionsDoNotDropActiveCallSession() {
        val policy = policyInIdle()
        val guard = CallStandbyGuard(policy)
        val store = CallSessionStore()

        store.onEvent(event(CallSessionState.RINGING, atMs = 1000L))
        guard.onSessionState(sessionIdHex, CallSessionState.RINGING)
        store.onEvent(event(CallSessionState.ACTIVE, atMs = 2000L))
        guard.onSessionState(sessionIdHex, CallSessionState.ACTIVE)

        // «Переход в дешёвый режим» по условиям — сессия в модели не тронута.
        policy.noteTraffic(0)
        policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000)
        val session = store.session(sessionIdHex)
        assertNotNull(session)
        assertEquals(CallSessionState.ACTIVE, session?.state, "сессия не отброшена standby-переходом")
        assertEquals("разговор", callSessionView(session!!).stateLabel, "UI видит активный разговор")
        assertTrue(policy.callPinned)
    }

    // Входящий звонок в самом дешёвом режиме (IDLE) всплывает пользователю и
    // соединяется: RINGING приходит в модель, политика пинится, затем ACTIVE.
    @Test
    fun incomingCallInIdleModeSurfacesAndConnects() {
        val policy = policyInIdle()
        val guard = CallStandbyGuard(policy)
        val store = CallSessionStore()

        // Событие входящего звонка обрабатывается даже в IDLE (опрос конечный).
        store.onEvent(event(CallSessionState.RINGING, atMs = 5_000_000))
        guard.onSessionState(sessionIdHex, CallSessionState.RINGING)

        val ringing = store.session(sessionIdHex)
        assertNotNull(ringing, "входящий звонок всплыл в модели (UI увидит RINGING)")
        assertEquals(CallSessionState.RINGING, ringing?.state)
        assertTrue(policy.callPinned, "звонок запинил FGS на ACTIVE")
        assertEquals(StandbyMode.ACTIVE, policy.mode)

        // Трубку сняли — соединение установлено.
        store.onEvent(event(CallSessionState.ACTIVE, atMs = 5_100_000))
        guard.onSessionState(sessionIdHex, CallSessionState.ACTIVE)
        assertEquals(CallSessionState.ACTIVE, store.session(sessionIdHex)?.state)
    }

    // Звонок завершился — сервис возвращается к обычной standby-политике, а не
    // остаётся запиненным навсегда.
    @Test
    fun callEndReturnsToNormalStandbyPolicy() {
        val policy = policyInIdle()
        val guard = CallStandbyGuard(policy)

        guard.onSessionState(sessionIdHex, CallSessionState.ACTIVE)
        assertTrue(policy.callPinned)

        guard.onSessionState(sessionIdHex, CallSessionState.ENDED)
        assertFalse(policy.callPinned, "после ENDED пин снят")
        // Обычная политика по условиям снова выбирает самый дешёвый режим.
        policy.noteTraffic(0)
        assertEquals(
            StandbyMode.IDLE,
            policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000),
            "после звонка сервис вернулся в IDLE по условиям, не остался на ACTIVE"
        )
    }

    // FAILED тоже снимает пин; терминальные состояния не пинят.
    @Test
    fun failedCallUnpinsAndTerminalStatesNeverPin() {
        val policy = policyInIdle()
        val guard = CallStandbyGuard(policy)
        assertFalse(guard.onSessionState(sessionIdHex, CallSessionState.ENDED))
        assertFalse(guard.onSessionState(sessionIdHex, CallSessionState.FAILED))
        assertFalse(policy.callPinned)

        guard.onSessionState(sessionIdHex, CallSessionState.CALLING)
        assertTrue(policy.callPinned)
        guard.onSessionState(sessionIdHex, CallSessionState.FAILED)
        assertFalse(policy.callPinned)
    }

    // Mesh: две активные сессии — одна завершилась, вторая держит пин.
    @Test
    fun multipleSessionsKeepPinUntilAllEnd() {
        val policy = policyInIdle()
        val guard = CallStandbyGuard(policy)
        guard.onSessionState(sessionIdHex, CallSessionState.ACTIVE)
        guard.onSessionState(session2Hex, CallSessionState.ACTIVE)
        guard.onSessionState(sessionIdHex, CallSessionState.ENDED)
        assertTrue(policy.callPinned, "вторая сессия всё ещё держит FGS на ACTIVE")
        assertEquals(StandbyMode.ACTIVE, policy.mode)
        guard.onSessionState(session2Hex, CallSessionState.ENDED)
        assertFalse(policy.callPinned)
        policy.noteTraffic(0)
        assertEquals(StandbyMode.IDLE, policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000))
    }
}
