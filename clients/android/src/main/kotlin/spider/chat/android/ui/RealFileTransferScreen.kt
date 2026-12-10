package spider.chat.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier

// Экран реальной передачи файла (§Ф5): вместо заглушки с таймером прогресса —
// выбор файла, отправка байтов чанками через файловый слой ядра и прогресс из
// записей media_transfers, которые ведут события ядра. Общий экран shared править
// нельзя (один писатель на каталог), поэтому честный экран живёт в зоне Android.
@Composable
fun RealFileTransferScreen(
    controller: RoomController,
    picked: PickedFile?,
    statusText: String,
    onPickFile: () -> Unit,
    onSend: (PickedFile) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val transfers by controller.mediaTransfersFlow.collectAsState()
    val interrupts = controller.transferInterrupts()
    val pauses = controller.transferPauses()
    val rejections = controller.transferRejections()

    Surface(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Передача файла", style = MaterialTheme.typography.titleLarge)

            Button(onClick = onPickFile) {
                Text(text = "Выбрать файл")
            }

            // Карточка выбранного файла (§Ф5): прогресс — из записи передачи по
            // media_id, фаза и причина остановки — из общей модели домена.
            picked?.let { file ->
                val mediaId = controller.attachmentMediaId(
                    RoomController.DEMO_ROOM_ID_HEX,
                    file.name,
                    file.sizeBytes
                )
                val record = transfers.firstOrNull { it.mediaId == mediaId }
                OutgoingTransferCard(
                    file = file,
                    record = record,
                    interrupt = record?.let { interrupts[it.transferId] },
                    pause = record?.let { pauses[it.transferId] },
                    refusalLabel = record?.let { rejections[it.transferId] },
                    onSend = { onSend(file) }
                )
            }

            if (statusText.isNotEmpty()) {
                Text(text = statusText, style = MaterialTheme.typography.bodySmall)
            }

            Text(text = "Передачи медиа", style = MaterialTheme.typography.titleSmall)
            MediaTransfersPanel(
                transfers = transfers,
                interrupts = interrupts,
                pauses = pauses,
                rejections = rejections,
                resumes = controller.transferResumes(),
                resumeRefusals = controller.transferResumeRefusals()
            )

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}

// Карточка исходящего файла (§Ф5): имя, размер, фактически ушедшие байты из чанков
// записи и фаза цикла с причиной остановки — без локальных статусов и таймера.
@Composable
private fun OutgoingTransferCard(
    file: PickedFile,
    record: spider.chat.domain.MediaTransferRecord?,
    interrupt: spider.chat.domain.TransferInterrupt?,
    pause: spider.chat.domain.PausedTransfer?,
    refusalLabel: String?,
    onSend: () -> Unit
) {
    val view = outgoingTransferView(record, pause, interrupt, refusalLabel)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(UiSpec.CardPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(text = file.name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text =
                        spider.chat.ui.formatBytes(sentBytesOf(record, file.sizeBytes)) + " / " +
                            spider.chat.ui.formatBytes(file.sizeBytes),
                    style = MaterialTheme.typography.labelSmall
                )
            }
            LinearProgressIndicator(
                progress = { view.fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(top = UiSpec.ItemSpacing)
            )
            Text(
                text = view.phaseLabel,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(top = UiSpec.ItemSpacing)
            )
            // Причина остановки (§Ф5): без неё пауза и отказ немые.
            if (view.reasonText != null) {
                Text(
                    text = view.reasonText,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(top = UiSpec.ItemSpacing)
                )
            }
            // Повторная отправка после паузы/отказа — явное действие пользователя
            // (§Ф5): терминальная или приостановленная передача не воскресает сама.
            if (!view.terminal) {
                Button(
                    onClick = onSend,
                    modifier = Modifier.padding(top = UiSpec.ItemSpacing)
                ) {
                    Text(text = if (record == null) "Отправить" else "Повторить")
                }
            }
        }
    }
}
