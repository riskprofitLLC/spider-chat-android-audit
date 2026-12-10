package spider.chat.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import spider.chat.ui.components.StatusTone

// Снимок состояния соединения: метки каналов по комнатам и счётчики пиров.
data class ConnectionSnapshot(
    val channelLabels: Map<String, String> = emptyMap(),
    val connectedPeers: Int = 0,
    val relayPeers: Int = 0,
    val dmEstablished: Boolean = false
)

// Собирает состояние контроллера в снимок для UI. События ядра читает только
// RoomController: очередь событий ядра общая (mpsc), второй сборщик украл бы часть
// событий — поэтому снимок строится по его StateFlow, а не по своему коллектору.
@Composable
fun rememberConnectionSnapshot(controller: RoomController): ConnectionSnapshot {
    val peers by controller.connectedPeers.collectAsState()
    val channels by controller.channelStates.collectAsState()
    val dmSessions by controller.dmSessions.collectAsState()
    return ConnectionSnapshot(
        channelLabels = channels,
        connectedPeers = peers.size,
        relayPeers = 0,
        dmEstablished = dmSessions.isNotEmpty()
    )
}

// Тон и подпись чипа соединения для общего компонента SpiderStatusChip:
// пиров нет — офлайн (Warning, смысл дублируется иконкой и текстом, не только цветом).
fun connectionChipState(snapshot: ConnectionSnapshot): Pair<StatusTone, String> =
    if (snapshot.connectedPeers == 0) {
        StatusTone.Warning to "офлайн: пиры не найдены"
    } else {
        StatusTone.Info to peerStatusText(snapshot)
    }

// Строка статуса пиров для экрана.
fun peerStatusText(snapshot: ConnectionSnapshot): String =
    if (snapshot.connectedPeers == 0) {
        "поиск пиров"
    } else {
        val relay = if (snapshot.relayPeers > 0) " (relay ${snapshot.relayPeers})" else ""
        "пиры: ${snapshot.connectedPeers}$relay"
    }

// Метка канала комнаты; до событий канала считаем его закрытым.
fun channelStatusText(snapshot: ConnectionSnapshot, roomIdHex: String): String =
    "канал: " + (snapshot.channelLabels[roomIdHex] ?: "закрыт")

// Статус DM-сессии с пиром: без неё кадры не расшифровываются получателем.
fun dmStatusText(snapshot: ConnectionSnapshot): String =
    if (snapshot.dmEstablished) "dm: сессия установлена" else "dm: сессия не установлена"