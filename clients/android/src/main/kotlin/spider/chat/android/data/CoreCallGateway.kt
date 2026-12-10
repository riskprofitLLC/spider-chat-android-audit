package spider.chat.android.data

import spider.chat.domain.CallSignalBody
import spider.chat.domain.CallSignalKind
import spider.chat.domain.CallSignalOp
import spider.chat.domain.RoomOpsCodec

// Шлюз call-сигналинга ядра (F-z55, uniffi-экспорт A1): callSignalEncode/Decode +
// callEnvelopeBuild. Маппинг доменных типов <-> uniffi-записей — чистые функции,
// тесты CoreCallSignallingTest. Интерфейс в зоне (CoreGateway в shared не расширяется).
interface CoreCallGateway {
    // Закодировать кадр сигналинга в wire payload (ядро — единый кодек провода).
    fun encodeSignal(op: CallSignalOp): ByteArray
    // Разобрать payload; мусор — исключение (BadEnvelope и т.п. по C7), не молчит.
    fun decodeSignal(payload: ByteArray): CallSignalOp
}

// Доменный CallSignalOp -> uniffi CallSignalRecord (чистая функция).
fun toCallSignalRecord(op: CallSignalOp): uniffi.spider_core.CallSignalRecord {
    val kind = when (op.kind) {
        CallSignalKind.OFFER -> uniffi.spider_core.CallKindRecord.OFFER
        CallSignalKind.ANSWER -> uniffi.spider_core.CallKindRecord.ANSWER
        CallSignalKind.ICE_CANDIDATE -> uniffi.spider_core.CallKindRecord.ICE_CANDIDATE
        CallSignalKind.BYE -> uniffi.spider_core.CallKindRecord.BYE
        CallSignalKind.DECLINE -> uniffi.spider_core.CallKindRecord.DECLINE
    }
    val body = when (val b = op.body) {
        is CallSignalBody.Offer -> uniffi.spider_core.CallBodyRecord.Sdp(b.sdp)
        is CallSignalBody.Answer -> uniffi.spider_core.CallBodyRecord.Sdp(b.sdp)
        is CallSignalBody.IceCandidate -> uniffi.spider_core.CallBodyRecord.Ice(
            uniffi.spider_core.IceCandidateRecord(b.candidate, b.sdpMid, b.sdpMLineIndex.toUInt())
        )
        CallSignalBody.Empty -> uniffi.spider_core.CallBodyRecord.Empty
    }
    return uniffi.spider_core.CallSignalRecord(
        kind = kind,
        sessionId = RoomOpsCodec.hexToBytes(op.sessionIdHex),
        seq = op.seq.toULong(),
        body = body
    )
}

// uniffi CallSignalRecord -> доменный CallSignalOp (чистая функция).
fun fromCallSignalRecord(rec: uniffi.spider_core.CallSignalRecord): CallSignalOp {
    val kind = when (rec.kind) {
        uniffi.spider_core.CallKindRecord.OFFER -> CallSignalKind.OFFER
        uniffi.spider_core.CallKindRecord.ANSWER -> CallSignalKind.ANSWER
        uniffi.spider_core.CallKindRecord.ICE_CANDIDATE -> CallSignalKind.ICE_CANDIDATE
        uniffi.spider_core.CallKindRecord.BYE -> CallSignalKind.BYE
        uniffi.spider_core.CallKindRecord.DECLINE -> CallSignalKind.DECLINE
    }
    val body = when (val b = rec.body) {
        is uniffi.spider_core.CallBodyRecord.Sdp ->
            if (kind == CallSignalKind.ANSWER) CallSignalBody.Answer(b.v1) else CallSignalBody.Offer(b.v1)
        is uniffi.spider_core.CallBodyRecord.Ice ->
            CallSignalBody.IceCandidate(b.v1.candidate, b.v1.sdpMid, b.v1.sdpMlineIndex.toInt())
        uniffi.spider_core.CallBodyRecord.Empty -> CallSignalBody.Empty
    }
    return CallSignalOp(
        version = 1,
        kind = kind,
        sessionIdHex = RoomOpsCodec.bytesToHex(rec.sessionId),
        seq = rec.seq.toLong(),
        body = body
    )
}

// Реальный шлюз поверх uniffi-экспорта spider-core.
class UniffiCoreCallGateway : CoreCallGateway {
    override fun encodeSignal(op: CallSignalOp): ByteArray =
        uniffi.spider_core.callSignalEncode(toCallSignalRecord(op))

    override fun decodeSignal(payload: ByteArray): CallSignalOp =
        fromCallSignalRecord(uniffi.spider_core.callSignalDecode(payload))
}
