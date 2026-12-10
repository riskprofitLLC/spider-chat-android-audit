package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.CallSession
import spider.chat.domain.CallSessionState
import spider.chat.domain.CallSessionStore
import spider.chat.domain.CallSignalBody
import spider.chat.domain.CallSignalKind
import spider.chat.domain.CallSignalOp
import spider.chat.domain.CoreEvent
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.RoomOpsCodec

// Паритет CallScreen Android с общей моделью звонков (Ф5): вывод UI — чистая
// функция shared-модели CallSession/CallSessionStore/CallSignalOp, все состояния
// и сигналы достижимы, неизвестные коды ядра не изобретают локальных состояний.
class CallScreenParityTest {

    private val sessionId = ByteArray(32) { 0x42 }
    private val sessionIdHex = RoomOpsCodec.bytesToHex(sessionId)

    // Каждое состояние общей модели имеет непустую и уникальную подпись на экране.
    @Test
    fun everySessionStateHasDistinctUiLabel() {
        val labels = CallSessionState.entries.map { callStateLabel(it) }
        assertEquals(CallSessionState.entries.size, labels.toSet().size, "подписи не пересекаются")
        labels.forEach { assertTrue(it.isNotBlank()) }
    }

    // Вывод сессии — чистая функция модели: один и тот же CallSession даёт один
    // и тот же view; терминальные состояния помечены.
    @Test
    fun sessionViewIsPureFunctionOfSharedModel() {
        for (state in CallSessionState.entries) {
            val session = CallSession(sessionId, listOf("aa".repeat(32), "bb".repeat(32)), state, 1000L, 2000L)
            val view = callSessionView(session)
            assertEquals(sessionIdHex, view.sessionIdHex)
            assertEquals(callStateLabel(state), view.stateLabel)
            assertEquals(2, view.participantsCount)
            assertEquals(state == CallSessionState.ENDED || state == CallSessionState.FAILED, view.terminal)
            // Детерминизм: повторный вызов — тот же view.
            assertEquals(view, callSessionView(session))
        }
        assertTrue(callSessionView(CallSession(sessionId, emptyList(), CallSessionState.ENDED, 0, 1)).terminal)
        assertFalse(callSessionView(CallSession(sessionId, emptyList(), CallSessionState.ACTIVE, 0, 1)).terminal)
    }

    // Маппинг кода состояния ядра: все известные коды — сами себя, неизвестный —
    // FAILED (фолбэк, а не новое локальное состояние).
    @Test
    fun stateCodeMappingCoversAllCodesAndFallsBackToFailed() {
        for (state in CallSessionState.entries) {
            assertEquals(state, callSessionStateOrFailed(state.code))
        }
        assertEquals(CallSessionState.FAILED, callSessionStateOrFailed(0x7F))
        assertEquals(CallSessionState.FAILED, callSessionStateOrFailed(0x00))
    }

    // Событие ядра (C5-форма) маппится в доменное 1:1 — id сессии round-trip в hex.
    @Test
    fun coreEventMappingIsOneToOneWithSharedModel() {
        val record = CoreEventRecord.CallSessionStateChanged(
            sessionIdBytes32 = sessionId,
            stateCode = CallSessionState.ACTIVE.code,
            participants = listOf("cc".repeat(32)),
            updatedAtMs = 5000L
        )
        val event = mapCallSessionEvent(record)
        assertEquals(sessionIdHex, event.sessionId)
        assertEquals(CallSessionState.ACTIVE, event.state)
        assertEquals(listOf("cc".repeat(32)), event.participants)
        assertEquals(5000L, event.updatedAtMs)
        // Неизвестный код в событии ядра -> FAILED в модели.
        val unknown = mapCallSessionEvent(record.copy(stateCode = 0x7F.toByte()))
        assertEquals(CallSessionState.FAILED, unknown.state)
    }

    // Сквозной путь: событие ядра -> store -> view; ростер не обнуляется пустым
    // событием, id сессии round-trip.
    @Test
    fun eventToStoreToViewRoundTrip() {
        val store = CallSessionStore()
        store.onEvent(mapCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(sessionId, CallSessionState.CALLING.code, listOf("aa".repeat(32)), 1000L)
        ))
        store.onEvent(mapCallSessionEvent(
            CoreEventRecord.CallSessionStateChanged(sessionId, CallSessionState.ACTIVE.code, emptyList(), 2000L)
        ))
        val session = store.session(sessionIdHex)!!
        assertEquals(CallSessionState.ACTIVE, session.state)
        assertEquals(listOf("aa".repeat(32)), session.participants, "пустое событие не обнуляет ростер")
        assertEquals(1000L, session.createdAtMs, "createdAt берётся из первого события")
        val view = callSessionView(session)
        assertEquals(sessionIdHex, view.sessionIdHex)
        assertEquals(1, view.participantsCount)
        assertFalse(view.terminal)
    }

    // Каждый kind сигнала C3 0x09 имеет подпись на экране; кодек round-trip по всем
    // kind'ам — клиент и ядро не разойдутся в wire-представлении.
    @Test
    fun everySignalKindIsRenderedAndCodecRoundTrips() {
        val bodies = mapOf(
            CallSignalKind.OFFER to CallSignalBody.Offer("v=0 offer"),
            CallSignalKind.ANSWER to CallSignalBody.Answer("v=0 answer"),
            CallSignalKind.ICE_CANDIDATE to CallSignalBody.IceCandidate("candidate:1", "audio", 0),
            CallSignalKind.BYE to CallSignalBody.Empty,
            CallSignalKind.DECLINE to CallSignalBody.Empty
        )
        for (kind in CallSignalKind.entries) {
            val body = bodies[kind]!!
            val op = CallSignalOp(1, kind, sessionIdHex, 7L, body)
            val label = callSignalLabel(op)
            assertTrue(label.isNotBlank(), "kind $kind имеет подпись")
            assertTrue(label.contains("seq 7"), label)
            // Кодек: encode -> decode даёт тот же op (паритет с ядром по wire-формату).
            val decoded = RoomOpsCodec.decodeCallSignal(RoomOpsCodec.encodeCallSignal(op))
            assertTrue(decoded is spider.chat.domain.DomainResult.Success)
            val back = (decoded as spider.chat.domain.DomainResult.Success).value
            assertEquals(op.kind, back.kind)
            assertEquals(op.sessionIdHex, back.sessionIdHex)
            assertEquals(op.seq, back.seq)
        }
        // Все kind различаются в подписи.
        val labels = CallSignalKind.entries.map { kind ->
            callSignalLabel(CallSignalOp(1, kind, sessionIdHex, 1L, bodies[kind]!!)).substringBefore(" ·")
        }
        assertEquals(CallSignalKind.entries.size, labels.toSet().size)
    }

    // Состояния, которых нет в общей модели, не придуманы локально: view строится
    // только из CallSessionState.entries.
    @Test
    fun noInventedStatesBeyondSharedModel() {
        val modelStates = CallSessionState.entries.toSet()
        for (state in modelStates) {
            val view = callSessionView(CallSession(sessionId, emptyList(), state, 0, 0))
            assertEquals(callStateLabel(state), view.stateLabel)
        }
        // Подписи покрывают ровно модель — нет «лишних» label'ов.
        assertEquals(modelStates.size, modelStates.map { callStateLabel(it) }.toSet().size)
        assertNotEquals(callStateLabel(CallSessionState.CALLING), callStateLabel(CallSessionState.FAILED))
    }
}
