package spider.chat.domain

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

// Фейковая реализация TransportRepository для тестов и разработки.
// Хранит конверты в памяти, эмулирует отправку/приём и генерацию событий.
class FakeTransportRepository : TransportRepository {

    private val channels = mutableMapOf<String, ChannelHandle>()
    private val channelRooms = mutableMapOf<String, String>() // channelId -> room_id hex
    private val sentEnvelopes = mutableMapOf<String, MutableList<ByteArray>>() // channelId -> envelopes
    private val eventChannel = Channel<CoreEvent>(Int.MAX_VALUE)

    override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> {
        val roomIdHex = roomId.joinToString("") { "%02x".format(it) }
        val handle = channels.getOrPut(roomIdHex) {
            ChannelHandle("ch_$roomIdHex")
        }
        channelRooms[handle.id] = roomIdHex
        return DomainResult.Success(handle)
    }

    override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> {
        sentEnvelopes.getOrPut(channel.id) { mutableListOf() }.add(envelopeBytes.copyOf())
        // Эмулируем событие доставки с настоящими комнатой и позицией конверта:
        // потребители сопоставляют ack с записью outbox по паре (комната, seq),
        // поэтому идентификатор канала и seq=-1 не годятся (F-z101-класс).
        val parsed = EnvelopeCodec.parseStructural(envelopeBytes)
        if (parsed is EnvelopeCodec.ParseResult.Valid) {
            try {
                eventChannel.trySend(CoreEvent.DeliveryAckReceived(
                    roomId = channelRooms[channel.id]
                        ?: RoomOpsCodec.bytesToHex(parsed.envelope.roomId),
                    authorKey = RoomOpsCodec.bytesToHex(parsed.envelope.authorKey),
                    seq = parsed.envelope.seq
                ))
            } catch (_: Exception) {
                // Канал событий переполнен — игнорируем
            }
        }
        return DomainResult.Success(Unit)
    }

    override fun events(): Flow<CoreEvent> = flow {
        while (true) {
            val event = eventChannel.receive()
            emit(event)
        }
    }

    override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> {
        val entry = channels.entries.firstOrNull { it.value.id == channel.id }
        val keyToRemove = entry?.key
        if (keyToRemove != null) {
            channels.remove(keyToRemove)
        }
        channelRooms.remove(channel.id)
        sentEnvelopes.remove(channel.id)
        return DomainResult.Success(Unit)
    }

    // Вспомогательно: эмитировать событие (для тестов сценария приёма).
    fun emitEvent(event: CoreEvent) {
        try {
            eventChannel.trySend(event)
        } catch (_: Exception) {
            /* игнорируем */
        }
    }

    // Вспомогательно: список отправленных конвертов канала.
    fun sentForChannel(channel: ChannelHandle): List<ByteArray> {
        return sentEnvelopes[channel.id] ?: emptyList()
    }
}
