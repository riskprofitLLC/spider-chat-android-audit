package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import spider.chat.ui.components.SpiderStatusChip
import spider.chat.ui.components.StatusTone

// Строка списка комнат: имя, последнее сообщение и счётчик непрочитанных.
data class RoomListItem(
    val roomIdHex: String,
    val name: String,
    val lastMessageText: String?,
    val lastMessageAtMs: Long?,
    val unreadCount: Int
)

// Экран списка комнат: данные через RoomController (хранилище + транспорт),
// тап открывает диалог комнаты.
@Composable
fun RoomListScreen(
    controller: RoomController,
    readState: RoomReadState,
    connection: ConnectionSnapshot,
    onOpenRoom: (String) -> Unit,
    onBack: () -> Unit
) {
    // Список перечитывается на каждый входящий конверт (токен обновления RoomController):
    // иначе последнее сообщение комнаты и счётчик непрочитанных застывали до повторного
    // входа — тот же дефект, что был в диалоге.
    val refreshToken by controller.messagesRefresh.collectAsState()
    var rooms by remember(refreshToken) { mutableStateOf(controller.rooms(readState)) }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Комнаты", style = LocalSpiderTypography.current.headline)
            // Состояние соединения общим чипом: офлайн — явное предупреждение, не молчаливое.
            val (tone, chipText) = connectionChipState(connection)
            SpiderStatusChip(
                tone = tone,
                icon = if (tone == StatusTone.Warning) "⚠" else "◉",
                text = chipText
            )

            if (rooms.isEmpty()) {
                EmptyStateText(text = "Комнат пока нет")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)
                ) {
                    items(rooms, key = { it.roomIdHex }) { room ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenRoom(room.roomIdHex) }
                        ) {
                            Row(
                                modifier = Modifier.padding(UiSpec.CardPadding),
                                horizontalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    // Имя комнаты — роль title, подписи под ним — label:
                                    // иерархия заголовок → подпись читается без цвета.
                                    Text(text = room.name, style = LocalSpiderTypography.current.title)
                                    Text(
                                        text = room.lastMessageText ?: "Сообщений пока нет",
                                        style = LocalSpiderTypography.current.label,
                                        color = LocalSpiderColors.current.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = channelStatusText(connection, room.roomIdHex),
                                        style = LocalSpiderTypography.current.label,
                                        color = LocalSpiderColors.current.onSurfaceVariant
                                    )
                                }
                                if (room.unreadCount > 0) {
                                    Badge(
                                        containerColor = LocalSpiderColors.current.primary,
                                        contentColor = LocalSpiderColors.current.onPrimary
                                    ) {
                                        Text(text = unreadBadgeText(room.unreadCount))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}
