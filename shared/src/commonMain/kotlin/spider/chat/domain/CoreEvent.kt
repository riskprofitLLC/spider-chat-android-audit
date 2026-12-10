package spider.chat.domain

// События ядра (C7 / C5). Поток events() отдаёт события в порядке возникновения.
sealed interface CoreEvent {
    data class PeerConnected(
        val peerKey: String,    // hex публичного ключа пира
        val viaRelay: Boolean   // true при RelayFallback
    ) : CoreEvent

    data class PeerDisconnected(
        val peerKey: String,
        val reason: String
    ) : CoreEvent

    data class EnvelopeReceived(
        val roomId: String,     // hex room_id
        val authorKey: String,  // hex публичного ключа автора
        val seq: Long,
        val type: Int,          // код C3
        val rawBytes: ByteArray = ByteArray(0) // сырые байты конверта (нужны для записи в лог)
    ) : CoreEvent

    data class DeliveryAckReceived(
        val roomId: String,
        val authorKey: String,
        val seq: Long
    ) : CoreEvent

    data class ChannelStateChanged(
        val roomId: String,
        val state: String       // connecting / open / degraded / closed
    ) : CoreEvent

    // Прогресс передачи медиа (файла/голосового). Приходит от ядра готовым —
    // домен не парсит конверт media_ref (C3 0x08), чтобы получить статус.
    data class MediaTransferProgress(
        val transferId: String,     // hex transfer_id (32 байта)
        val mediaId: String,        // hex media_id
        val receivedChunks: Int,
        val totalChunks: Int,
        val status: MediaStatus     // PENDING / RECEIVING / RECEIVED / FAILED
    ) : CoreEvent

    // Изменение состояния активной сессии звонка. Приходит от ядра по
    // сигнальным событиям (C3 0x09) — домен не разбирает payload call_signal.
    data class CallSessionStateChanged(
        val sessionId: String,      // hex session_id (32 байта)
        val state: CallSessionState,
        val participants: List<String>,   // hex ключи устройств-участников
        val updatedAtMs: Long
    ) : CoreEvent
}
