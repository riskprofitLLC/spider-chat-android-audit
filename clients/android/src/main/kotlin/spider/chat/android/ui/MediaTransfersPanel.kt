package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import spider.chat.android.data.OutgoingResumeEntry
import spider.chat.domain.MediaTransferRecord
import spider.chat.domain.PausedTransfer
import spider.chat.domain.TransferInterrupt

// Доля принятых чанков для индикатора прогресса: нулевой total не делится на
// ноль, значение зажимается в 0..1 — лишние чанки не ломают полосу.
internal fun transferFraction(receivedChunks: Int, totalChunks: Int): Float =
    if (totalChunks <= 0) {
        0f
    } else {
        (receivedChunks.toFloat() / totalChunks.toFloat()).coerceIn(0f, 1f)
    }

// Подпись возобновления исходящей передачи (§Ф5 durable-resume): чистая функция —
// точка продолжения проверяется на хосте, а не только глазом на экране. null —
// возобновлять нечего (передача либо новая, либо уже доправлена).
internal fun resumeLabelOf(resume: OutgoingResumeEntry?): String? =
    if (resume != null && resume.isIncomplete && resume.resumeFromChunk > 0) {
        "продолжено с чанка " + (resume.resumeFromChunk + 1) + " из " + resume.totalChunks
    } else {
        null
    }

// Панель передач медиа: настоящие записи media_transfers из событий ядра, а не
// имитация прогресса. Экран общий (shared) править нельзя — один писатель на
// каталог, поэтому панель живёт в зоне Android и показывает состояние приёма.
@Composable
fun MediaTransfersPanel(
    transfers: List<MediaTransferRecord>,
    modifier: Modifier = Modifier,
    // Причины остановки передач в таксономии домена (§Ф5): пауза и отказ без
    // причины запрещены — молчаливой потери передачи не бывает.
    interrupts: Map<String, TransferInterrupt> = emptyMap(),
    // Оверлей пауз общей модели (§Ф5): без него приостановленная передача
    // показывалась бы «в полёте» — статус хранения паузу не выражает.
    pauses: Map<String, PausedTransfer> = emptyMap(),
    // Детализированные причины отказов политики приёма (§Ф5): подпись варианта
    // перечисления с пределами решения — без неё в карточке оставалась только
    // общая подпись таксономии («предел политики приёма»).
    rejections: Map<String, String> = emptyMap(),
    // Возобновление исходящих передач (§Ф5 durable-resume): пользователь видит,
    // с какого чанка передача продолжена, а не что она начата заново.
    resumes: Map<String, OutgoingResumeEntry> = emptyMap(),
    // Отказ возобновления по повреждённой durable-записи (§Ф5): причина видна.
    resumeRefusals: Map<String, String> = emptyMap()
) {
    Column(modifier = modifier.fillMaxWidth().padding(UiSpec.CardPadding)) {
        Text("Передачи медиа", style = LocalSpiderTypography.current.headline)
        if (transfers.isEmpty()) {
            EmptyStateText(text="Передач пока нет")
            return@Column
        }
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing),
            modifier=Modifier.padding(top=UiSpec.SectionSpacing)
        ) {
            items(transfers) { transfer ->
                MediaTransferCard(
                    transfer,
                    interrupts[transfer.transferId],
                    pauses[transfer.transferId],
                    rejections[transfer.transferId],
                    resumes[transfer.transferId],
                    resumeRefusals[transfer.transferId]
                )
            }
        }
    }
}

@Composable
private fun MediaTransferCard(
    transfer:MediaTransferRecord,
    interrupt:TransferInterrupt?=null,
    pause:PausedTransfer?=null,
    refusalLabel:String?=null,
    resume:OutgoingResumeEntry?=null,
    resumeRefusal:String?=null
){
    // Вывод — чистая функция общей модели (§Ф5): фаза цикла с учётом оверлея пауз,
    // доля чанков и причина остановки; локальных статусов здесь нет.
    val view=transferCardView(transfer,interrupt,pause,refusalLabel)
    Card(modifier=Modifier.fillMaxWidth()){
        Column(modifier=Modifier.padding(UiSpec.CardPadding)){
            Text(
                text=transfer.transferId.take(12)+"…",
                style=LocalSpiderTypography.current.body
            )
            Row(
                modifier=Modifier.fillMaxWidth().padding(top=UiSpec.ItemSpacing),
                horizontalArrangement=Arrangement.SpaceBetween
            ){
                Text(
                    text="чанки "+transfer.receivedChunks+"/"+transfer.totalChunks,
                    style=LocalSpiderTypography.current.label,
                    color=LocalSpiderColors.current.onSurfaceVariant
                )
                Text(
                    text=view.phaseLabel,
                    style=LocalSpiderTypography.current.label,
                    // Отказ выделяется цветом ошибки,чтобы не был немым.
                    color=
                        if (view.isError) LocalSpiderColors.current.error
                        else LocalSpiderColors.current.onSurfaceVariant
                )
            }
            LinearProgressIndicator(
                progress={view.fraction.coerceIn(0f,1f)},
                modifier=Modifier.fillMaxWidth().padding(top=UiSpec.SectionSpacing)
            )
            // Возобновление исходящей передачи (§Ф5 durable-resume): точка продолжения
            // называется прямо — «начато заново» после рестарта было бы ложью.
            val resumeLabel=resumeLabelOf(resume)
            if (resumeLabel!=null){
                Text(
                    text=resumeLabel,
                    style=LocalSpiderTypography.current.label,
                    color=LocalSpiderColors.current.onSurfaceVariant,
                    modifier=Modifier.padding(top=UiSpec.ItemSpacing)
                )
            }
            // Отказ возобновления по повреждению (§Ф5): причина в таксономии домена.
            if (resumeRefusal!=null){
                Text(
                    text="возобновление отказало: "+resumeRefusal,
                    style=LocalSpiderTypography.current.label,
                    color=LocalSpiderColors.current.error,
                    modifier=Modifier.padding(top=UiSpec.ItemSpacing)
                )
            }
            // Причина остановки (§Ф5):без неё отказ и пауза немые.
            if (view.reasonText!=null){
                Text(
                    text=view.reasonText,
                    style=LocalSpiderTypography.current.label,
                    color=LocalSpiderColors.current.error,
                    modifier=Modifier.padding(top=UiSpec.ItemSpacing)
                )
            }
        }
    }
}
