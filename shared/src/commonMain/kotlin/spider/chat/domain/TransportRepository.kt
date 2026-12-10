package spider.chat.domain

import kotlinx.coroutines.flow.Flow

// Репозиторий транспорта (C5 v2). Абстракция над каналом ядра (uniffi boundary).
// Реализации: FakeTransportRepository (мок, для тестов), потом — реальная поверх uniffi bindings.
interface TransportRepository {

    // Открывает канал комнаты. Возвращает идентификатор канала (opaque handle).
    fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle>

    // Отправляет конверт в канал комнаты.
    fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit>

    // Поток событий ядра (PeerConnected, EnvelopeReceived, …).
    fun events(): kotlinx.coroutines.flow.Flow<CoreEvent>

    // Закрывает канал комнаты.
    fun closeChannel(channel: ChannelHandle): DomainResult<Unit>
}

// Опасный идентификатор канала комнаты (opaque handle, C5 ChannelHandle).
data class ChannelHandle(val id: String)
