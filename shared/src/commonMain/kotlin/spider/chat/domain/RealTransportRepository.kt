package spider.chat.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

// Реальная реализация TransportRepository поверх ядра spider-core (C5 v2).
// Вызовы ядра идут через CoreGateway — тонкий интерфейс, повторяющий uniffi-экспорт;
// адаптер над сгенерированными биндингами добавляется одним файлом, когда артефакты
// крейта подключатся к Gradle (запрос A1 в operator/inbox/A3.md).

class RealTransportRepository(
    private val gateway: CoreGateway,
    // Таймаут опроса EventStream.next и пауза при отсутствии событий.
    private val pollTimeoutMs: Int = 100,
    // Верификатор подписи автора на пути ядро->домен (C1): подпись проверяется
    // до эмиссии CoreEvent.EnvelopeReceived. Обязателен — «доверять ядру» без
    // собственной проверки нельзя (остаток F-01/F-25).
    private val verifier: SignatureVerifier
) : TransportRepository {

    override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> {
        if (roomId.size != Envelope.ROOM_ID_SIZE) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("room_id must be 32 bytes, got ${roomId.size}")
            )
        }
        return when (val result = gateway.channelOpen(roomId)) {
            is DomainResult.Error -> result
            is DomainResult.Success ->
                DomainResult.Success(ChannelHandle(RoomOpsCodec.bytesToHex(roomId)))
        }
    }

    override fun sendEnvelope(
        channel: ChannelHandle,
        envelopeBytes: ByteArray
    ): DomainResult<Unit> {
        val roomId = RoomOpsCodec.hexToBytes(channel.id)
        return gateway.channelSend(ChannelHandleRecord(roomId), envelopeBytes)
    }

    // C5 v2 не имеет channel_close: канал закрывается остановкой ядра либо
    // переходом в состояние closed событиями ChannelStateChanged.
    override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
        DomainResult.Success(Unit)

    // События ядра: pull-интерфейс C5 v2 превращаем в Flow опросом с паузой.
    override fun events(): Flow<CoreEvent> = flow {
        val puller = gateway.events()
        while (currentCoroutineContext().isActive) {
            val record = puller.next(pollTimeoutMs)
            if (record != null) {
                val mapped = record.toDomainEvent()
                if (mapped != null) emit(mapped)
            } else {
                // next() уже ждал pollTimeoutMs; пауза отдаёт поток диспетчеру и
                // даёт виртуальное время в тестах.
                delay(pollTimeoutMs.toLong())
            }
        }
    }

    // --- маппинг событий ядра в домен (C7 / core-taxonomy §3) ---
    private fun CoreEventRecord.toDomainEvent(): CoreEvent? = when (this) {
        is CoreEventRecord.PeerConnected ->
            // viaRelay в экспорте нет (запрос A1 п.4): ретрансляция видна только
            // через RelayFallback, поэтому false.
            CoreEvent.PeerConnected(RoomOpsCodec.bytesToHex(keyBytes32), viaRelay = false)

        is CoreEventRecord.PeerDisconnected ->
            // Причины в экспорте нет (запрос A1 п.4).
            CoreEvent.PeerDisconnected(RoomOpsCodec.bytesToHex(keyBytes32), reason = "")

        is CoreEventRecord.EnvelopeReceived -> envelopeReceived(envelopeBytes, verifier)

        is CoreEventRecord.DeliveryAckReceived ->
            // author_key в экспорте нет (запрос A1 п.4): запись outbox наша,
            // ключ автора знает слой выше, здесь — пустая строка.
            CoreEvent.DeliveryAckReceived(
                roomId = RoomOpsCodec.bytesToHex(roomIdBytes32),
                authorKey = "",
                seq = seqU64
            )

        is CoreEventRecord.ChannelStateChanged ->
            CoreEvent.ChannelStateChanged(
                roomId = RoomOpsCodec.bytesToHex(roomIdBytes32),
                state = stateString
            )

        is CoreEventRecord.FileTransferProgress -> {
            // Событие ядра (Фаза 5) несёт transfer_id и счётчики чанков, но не
            // media_id: домен берёт его из конверта media_ref, трекер передач
            // ключует по transfer_id и дотаскивает media_id из своей записи.
            // Набор строк заморожён контрактом C5; общая точка маппинга —
            // MediaStatus.fromCoreState, ею же пользуются клиенты.
            val status = MediaStatus.fromCoreState(stateString) ?: return null
            // Счётчики события — беззнаковые; у значения >= 2^63 Long-перевод
            // даёт отрицательное число, поэтому диапазон зажимается с двух сторон.
            CoreEvent.MediaTransferProgress(
                transferId = RoomOpsCodec.bytesToHex(transferIdBytes32),
                mediaId = "",
                receivedChunks = indexU64.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                totalChunks = totalU64.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                status = status
            )
        }

        is CoreEventRecord.MediaTransferProgress ->
            // Статус из события ядра; домен конверт не парсит — progress несёт
            // готовое состояние передачи (события медиа ядра, core-taxonomy).
            CoreEvent.MediaTransferProgress(
                transferId = RoomOpsCodec.bytesToHex(transferIdBytes32),
                mediaId = RoomOpsCodec.bytesToHex(mediaIdBytes32),
                receivedChunks = receivedChunks,
                totalChunks = totalChunks,
                status = MediaStatus.fromName(statusString) ?: MediaStatus.FAILED
            )

        is CoreEventRecord.CallSessionStateChanged ->
            // Состояние сессии звонка из сигнального события ядра; параметры
            // сессии — в самом событии, разбор payload call_signal не требуется.
            CoreEvent.CallSessionStateChanged(
                sessionId = RoomOpsCodec.bytesToHex(sessionIdBytes32),
                state = CallSessionState.fromCode(stateCode) ?: CallSessionState.FAILED,
                participants = participants,
                updatedAtMs = updatedAtMs
            )
    }

    // Доменное событие EnvelopeReceived несёт author_key, seq и type, а экспорт —
    // только байты конверта: поля берём разбором (подпись проверяет ядро, C1).
    private fun envelopeReceived(
        envelopeBytes: ByteArray,
        verifier: SignatureVerifier
    ): CoreEvent? =
        when (val parsed = EnvelopeCodec.parse(envelopeBytes, verifier)) {
            is EnvelopeCodec.ParseResult.Invalid -> null
            is EnvelopeCodec.ParseResult.Valid -> CoreEvent.EnvelopeReceived(
                roomId = RoomOpsCodec.bytesToHex(parsed.envelope.roomId),
                authorKey = RoomOpsCodec.bytesToHex(parsed.envelope.authorKey),
                seq = parsed.envelope.seq,
                type = parsed.envelope.type,
                rawBytes = envelopeBytes
            )
        }
}
