package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.CallSignalBody
import spider.chat.domain.CallSignalKind
import spider.chat.domain.CallSignalOp
import spider.chat.domain.CallSessionState

// Экран звонков: подписи состояний сессий и кадров сигналинга (C3 0x09).
// Медиа-стека в клиенте нет (F-z55), экран честно показывает ход сигналинга.
class CallScreenTest {

    @Test
    fun callStateLabelsCoverEveryState() {
        assertEquals("исходящий вызов", callStateLabel(CallSessionState.CALLING))
        assertEquals("звонок", callStateLabel(CallSessionState.RINGING))
        assertEquals("разговор", callStateLabel(CallSessionState.ACTIVE))
        assertEquals("завершён", callStateLabel(CallSessionState.ENDED))
        assertEquals("сбой", callStateLabel(CallSessionState.FAILED))
    }

    @Test
    fun callSignalLabelNamesKindSeqAndSession() {
        val op = CallSignalOp(
            version = 1,
            kind = CallSignalKind.OFFER,
            sessionIdHex = "ab".repeat(32),
            seq = 5L,
            body = CallSignalBody.Offer("v=0")
        )
        val label = callSignalLabel(op)
        assertTrue(label.startsWith("offer"), label)
        assertTrue(label.contains("seq 5"), label)
        assertTrue(label.contains("сессия " + "ab".repeat(6)), label)
    }

    @Test
    fun callSignalLabelDistinguishesAnswerAndIce() {
        val answer = CallSignalOp(
            1, CallSignalKind.ANSWER, "cd".repeat(32), 1L, CallSignalBody.Answer("v=0")
        )
        val ice = CallSignalOp(
            1,
            CallSignalKind.ICE_CANDIDATE,
            "ef".repeat(32),
            2L,
            CallSignalBody.IceCandidate("candidate:1", "audio", 0)
        )
        assertTrue(callSignalLabel(answer).startsWith("answer"))
        assertTrue(callSignalLabel(ice).startsWith("ice-candidate"))
    }
}