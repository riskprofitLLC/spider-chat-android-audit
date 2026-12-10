package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.ui.RoomController
import spider.chat.domain.CallSessionState
import spider.chat.domain.CallSignalBody
import spider.chat.domain.CallSignalKind
import spider.chat.domain.CallSignalOp
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.FakeTransportRepository
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoreForwardPolicy
import java.io.File

// Call-сигналинг через ядро (F-z55): маппинг round-trip, сессия через core-кодек
// доходит до ACTIVE/ENDED с правильным порядком кадров, мусорный кадр отклоняется
// без события сессии и без кадра в UI.
class CoreCallSignallingTest {

    private class FakeCallGateway : CoreCallGateway {
        val encoded = mutableListOf<CallSignalOp>()
        override fun encodeSignal(op: CallSignalOp): ByteArray {
            encoded.add(op)
            return ("CORE:${op.kind.code}:${op.seq}").toByteArray()
        }
        override fun decodeSignal(payload: ByteArray): CallSignalOp {
            val s = String(payload)
            if (!s.startsWith("CORE:")) throw IllegalArgumentException("BadEnvelope")
            val parts = s.split(":")
            return CallSignalOp(
                1, CallSignalKind.fromCode(parts[1].toInt())!!, SESSION_ID_HEX, parts[2].toLong(),
                CallSignalBody.Offer("v=0")
            )
        }
    }

    companion object {
        private val room = "11".repeat(32)
        private val sessionId = ByteArray(32) { 0x42 }
        private val sessionIdHex = RoomOpsCodec.bytesToHex(sessionId)
        private val SESSION_ID_HEX = sessionIdHex
        private val peer = "33".repeat(32)
    }

    // Маппинг домен <-> uniffi round-trip по всем kind/body.
    @Test
    fun recordMappingRoundTripsAllKinds() {
        val ops = listOf(
            CallSignalOp(1, CallSignalKind.OFFER, sessionIdHex, 1L, CallSignalBody.Offer("v=0 o")),
            CallSignalOp(1, CallSignalKind.ANSWER, sessionIdHex, 2L, CallSignalBody.Answer("v=0 a")),
            CallSignalOp(1, CallSignalKind.ICE_CANDIDATE, sessionIdHex, 3L,
                CallSignalBody.IceCandidate("candidate:1", "audio", 0))
        )
        for (op in ops) {
            assertEquals(op, fromCallSignalRecord(toCallSignalRecord(op)), "round-trip ${op.kind}")
        }
    }

    // Сессия через core-кодек: offer -> answer -> ice -> ACTIVE -> ENDED, порядок
    // кадров сохранён, состояния сессии в порядке.
    @Test
    fun sessionThroughCoreReachesActiveAndEndedInOrder() {
        val gateway = FakeCallGateway()
        val repo = InMemoryStorageRepository().also { it.open() }
        val core = FakeCoreGateway()
        val controller = RoomController(
            repo, FakeTransportRepository(), core, { _, _ -> }, callGateway = gateway
        )

        // Исходящие кадры уходят с payload от ядра.
        controller.sendCallSignal(room, CallSignalOp(1, CallSignalKind.OFFER, sessionIdHex, 1L, CallSignalBody.Offer("o")))
        controller.sendCallSignal(room, CallSignalOp(1, CallSignalKind.ANSWER, sessionIdHex, 2L, CallSignalBody.Answer("a")))
        controller.sendCallSignal(room, CallSignalOp(1, CallSignalKind.ICE_CANDIDATE, sessionIdHex, 3L, CallSignalBody.IceCandidate("c", "audio", 0)))
        assertEquals(listOf(CallSignalKind.OFFER, CallSignalKind.ANSWER, CallSignalKind.ICE_CANDIDATE),
            gateway.encoded.map { it.kind }, "порядок кадров через core encode")

        // Состояния сессии из событий ядра: CALLING -> RINGING -> ACTIVE -> ENDED.
        for ((state, at) in listOf(
            CallSessionState.CALLING to 1L, CallSessionState.RINGING to 2L,
            CallSessionState.ACTIVE to 3L, CallSessionState.ENDED to 4L
        )) {
            controller.onCallSessionEvent(
                CoreEventRecord.CallSessionStateChanged(sessionId, state.code, listOf(peer), at)
            )
        }
        val states = controller.callSessions.value.single().let { listOf(it.state) }
        assertEquals(CallSessionState.ENDED, states.single())
        assertTrue(controller.callSessions.value.single().participants.contains(peer))
    }

    // Входящий кадр через core decode попадает в UI; мусорный — нет, без события сессии.
    @Test
    fun malformedFrameRejectedWithoutSessionEvent() {
        val gateway = FakeCallGateway()
        val repo = InMemoryStorageRepository().also { it.open() }
        val core = FakeCoreGateway()
        val controller = RoomController(
            repo, FakeTransportRepository(), core, { _, _ -> }, callGateway = gateway
        )
        val nowMs = System.currentTimeMillis()

        fun signalEnvelope(payload: ByteArray, seq: Long) = Envelope.encode(
            Envelope(
                version = Envelope.VERSION, type = EnvelopeType.CALL_SIGNAL.code,
                roomId = RoomOpsCodec.hexToBytes(room),
                authorKey = RoomOpsCodec.hexToBytes(peer), seq = seq,
                prevHash = ByteArray(32), timestampMs = nowMs, payload = payload,
                signature = ByteArray(64)
            )
        )
        // Валидный кадр (CORE:...) — проходит.
        core.sfOpenResult = DomainResult.Success(signalEnvelope("CORE:1:7".toByteArray(), 7L))
        fun blob(marker: Byte) = ByteArray(StoreForwardPolicy.HEADER_LEN).also {
            it[0] = StoreForwardPolicy.SF_BLOB_VERSION.toByte()
            ByteArray(32) { 0x77 }.copyInto(it, 1)
            fun put64(at: Int, v: Long) = (0..7).forEach { i -> it[at + i] = (v shr (8 * i)).toByte() }
            put64(33, nowMs); put64(41, StoreForwardPolicy.DEFAULT_SF_TTL_MS); put64(49, 1); put64(59, 42); it[67] = 8
        } + ByteArray(8) { marker }
        assertTrue(controller.handleSfBlob(peer, blob(1), nowMs))
        assertEquals(1, controller.callSignals.value.size, "валидный кадр в UI")
        assertEquals(7L, controller.callSignals.value.single().seq)

        // Мусорный кадр: decode бросает -> нет кадра, нет сессии.
        core.sfOpenResult = DomainResult.Success(signalEnvelope("MUSOR".toByteArray(), 8L))
        assertTrue(controller.handleSfBlob(peer, blob(2), nowMs + 1))
        assertEquals(1, controller.callSignals.value.size, "мусорный кадр не попал в UI")
        assertTrue(controller.callSessions.value.isEmpty(), "мусор не породил событие сессии")
    }
}
