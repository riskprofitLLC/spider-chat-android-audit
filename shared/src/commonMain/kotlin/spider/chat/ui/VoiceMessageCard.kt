package spider.chat.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import spider.chat.ui.theme.LocalSpiderSpacing

// Карточка голосового сообщения: длительность, размер и состояние воспроизведения.
@Composable
fun VoiceMessageCard(
    message: VoiceMessage,
    onTogglePlayback: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpiderSpacing.current
    val playing = message.state == VoiceMessageState.PLAYING
    val stateText = when (message.state) {
        VoiceMessageState.RECORDED -> "Готово к воспроизведению"
        VoiceMessageState.PLAYING -> "Воспроизведение"
        VoiceMessageState.PLAYED -> "Воспроизведено"
        VoiceMessageState.PLAYBACK_FAILED -> "Не удалось воспроизвести"
    }

    Card(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(spacing.medium),
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "🎤", style = MaterialTheme.typography.bodyLarge)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Голосовое сообщение · ${formatDuration(message.durationMs)}",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "${formatBytes(message.sizeBytes)} · $stateText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            Button(onClick = onTogglePlayback) {
                Text(text = if (playing) "Стоп" else "Слушать")
            }
        }
    }
}
