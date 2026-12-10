package spider.chat.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import spider.chat.ui.theme.LocalSpiderSpacing

// Экран передачи файлов: выбор файла и отправка через файловый слой ядра.
// Прогресс здесь НЕ имитируется: байты уходят чанками через ядро, а ход передачи
// виден в диалоге комнаты (раздел «Передачи файлов») по записям media_transfers.
// onPickFile — платформенный выбор файла; onSend — платформенная отправка
// (через RoomController.sendFileViaCore); statusText — честный статус от вызывающего.
@Composable
fun FileTransferScreen(
    onPickFile: () -> PickedFile?,
    onSend: (PickedFile) -> Unit,
    statusText: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpiderSpacing.current
    var picked by remember { mutableStateOf<PickedFile?>(null) }

    Surface(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(spacing.large),
            verticalArrangement = Arrangement.spacedBy(spacing.small)
        ) {
            Text(text = "Передача файлов", style = MaterialTheme.typography.titleLarge)

            Button(onClick = { onPickFile()?.let { picked = it } }) {
                Text(text = "Выбрать файл")
            }

            picked?.let { file ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(spacing.medium),
                        verticalArrangement = Arrangement.spacedBy(spacing.xSmall)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(spacing.small)
                        ) {
                            Text(
                                text = file.name,
                                maxLines = 1,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = formatBytes(file.sizeBytes),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Button(onClick = { onSend(file) }) {
                            Text(text = "Отправить")
                        }
                    }
                }
            }

            if (!statusText.isNullOrBlank()) {
                Text(text = statusText, style = MaterialTheme.typography.bodySmall)
            }

            Text(
                text = "Ход передачи виден в диалоге комнаты, раздел «Передачи файлов».",
                style = MaterialTheme.typography.bodySmall
            )

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}
