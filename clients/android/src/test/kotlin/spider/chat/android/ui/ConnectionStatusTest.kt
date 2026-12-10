package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// ConnectionStatus — чистые функции форматирования статуса соединения
// (наблюдаемость диалога, пункт 1 чанка 7).
class ConnectionStatusTest {

    @Test
    fun peerStatusTextNoPeers() {
        val snapshot = ConnectionSnapshot()
        assertEquals("поиск пиров", peerStatusText(snapshot))
    }

    @Test
    fun peerStatusTextWithPeersWithoutRelay() {
        val snapshot = ConnectionSnapshot(
            channelLabels = mapOf("11".repeat(32) to "started"),
            connectedPeers = 2,
            relayPeers = 0
        )
        assertEquals("пиры: 2", peerStatusText(snapshot))
    }

    @Test
    fun peerStatusTextWithRelayPeers() {
        val snapshot = ConnectionSnapshot(
            connectedPeers = 3,
            relayPeers = 1
        )
        assertEquals("пиры: 3 (relay 1)", peerStatusText(snapshot))
    }

    @Test
    fun channelStatusTextUnknownRoom() {
        val snapshot = ConnectionSnapshot(
            channelLabels = mapOf("11".repeat(32) to "started")
        )
        assertEquals("канал: закрыт", channelStatusText(snapshot, "22".repeat(32)))
    }

    @Test
    fun channelStatusTextKnownRoom() {
        val snapshot = ConnectionSnapshot(
            channelLabels = mapOf("11".repeat(32) to "started")
        )
        assertEquals("канал: started", channelStatusText(snapshot, "11".repeat(32)))
    }
}
