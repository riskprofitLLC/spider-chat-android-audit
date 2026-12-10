package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderShapes
import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import spider.chat.android.data.CorePairingGateway
import spider.chat.android.data.PairingOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Экран экспорта резервной копии личности (C2/F14): seed-фраза и её отпечаток берутся
// из ядра напрямую — пользователю не нужно ничего переписывать с других экранов, а
// клиент не держит свою копию секрета.
@Composable
fun IdentityBackupScreen(
    // Шлюз крипто-API ядра; null — среда без нативной библиотеки (тесты, хостовый запуск).
    pairingGatewayProvider: () -> CorePairingGateway?,
    onBack: () -> Unit,
    // Часы для отметки времени показа: тесты подменяют, чтобы текст был детерминирован.
    nowMs: () -> Long = { System.currentTimeMillis() }
) {
    var confirmVisible by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf(false) }
    var words by remember { mutableStateOf<List<String>?>(null) }
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Загрузка фразы и отпечатка из ядра вне главного потока: оба значения читаются
    // подряд одним шагом, чтобы отпечаток всегда соответствовал показанной фразе.
    fun loadBackup() {
        val gateway = pairingGatewayProvider()
        if (gateway == null) {
            status = "резервная копия недоступна: ядро не инициализировано в этом процессе"
            statusIsError = true
            return
        }
        scope.launch {
            val outcome = withContext(Dispatchers.Default) {
                val loaded = when (val v = gateway.identitySeedWords()) {
                    is PairingOutcome.Done -> v.value
                    is PairingOutcome.Refused ->
                        return@withContext statusPair("фраза не получена: " + v.reason, true)
                }
                val print = when (val v = gateway.identityFingerprint()) {
                    is PairingOutcome.Done -> v.value
                    is PairingOutcome.Refused ->
                        return@withContext statusPair("отпечаток не получен: " + v.reason, true)
                }
                words = loaded
                fingerprint = print
                revealed = true
                statusPair("резервная копия загружена из ядра", false)
            }
            status = outcome.first
            statusIsError = outcome.second
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .padding(UiSpec.ScreenPadding)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Резервная копия личности", style = LocalSpiderTypography.current.headline)

            Text(
                text = backupSourceNotice(),
                style = LocalSpiderTypography.current.body,
                color = LocalSpiderColors.current.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )

            Button(onClick = { confirmVisible = true }) {
                Text(text = "Показать резервную копию")
            }

            val loadedWords = words
            val loadedPrint = fingerprint
            if (loadedWords != null && loadedPrint != null) {
                Button(onClick = { revealed = !revealed }) {
                    Text(text = if (revealed) "Скрыть фразу" else "Показать фразу")
                }
                if (revealed) {
                    Surface(
                        color = LocalSpiderColors.current.surfaceVariant,
                        shape = LocalSpiderShapes.current.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = seedWordsGridText(loadedWords),
                            style = LocalSpiderTypography.current.monospace,
                            modifier = Modifier.padding(UiSpec.CardPadding)
                        )
                    }
                }
                Text(
                    text = fingerprintCaption(loadedPrint),
                    style = LocalSpiderTypography.current.monospace,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = backupShownNotice(nowMs()),
                    style = LocalSpiderTypography.current.label,
                    color = LocalSpiderColors.current.onSurfaceVariant
                )
            }

            if (status.isNotEmpty()) {
                StatusText(text = status, isError = statusIsError)
            }

            Button(onClick = onBack) { Text(text = "Назад") }
        }
    }

    // Предупреждение до показа секрета: фраза даёт полный контроль над личностью.
    if (confirmVisible) {
        AlertDialog(
            onDismissRequest = { confirmVisible = false },
            title = { Text(text = "Показать seed-фразу?") },
            text = { Text(text = backupWarningNotice()) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmVisible = false
                        loadBackup()
                    }
                ) { Text(text = "Показать") }
            },
            dismissButton = {
                TextButton(onClick = { confirmVisible = false }) {
                    Text(text = "Отмена")
                }
            }
        )
    }
}

// Фраза и отпечаток приходят из ядра: клиент не хранит свою копию секрета и не
// собирает фразу из полей экрана.
internal fun backupSourceNotice(): String =
    "Seed-фраза (24 слова) и её отпечаток берутся из ядра напрямую. Переписывать их с " +
        "других экранов не нужно — здесь единственный источник резервной копии."

// Предупреждение о ценности секрета: зафиксировано до показа, а не после.
internal fun backupWarningNotice(): String =
    "Seed-фраза восстанавливает личность полностью: любой, кто её увидит, получает те же " +
        "ключи. Показывайте фразу только там, где её не могут подсмотреть."

// Нумерация слов для перезаписи на бумагу: 24 слова по 6 в строке.
internal fun seedWordsGridText(words: List<String>): String =
    words.mapIndexed { index, word -> "${index + 1}. $word" }
        .chunked(6)
        .joinToString("\n") { line -> line.joinToString("   ") }

// Отпечаток — тот же канон, что в shared (IdentityBackup.seedFingerprint): одна и та
// же фраза даёт одно значение на обеих платформах.
internal fun fingerprintCaption(fingerprint: String): String =
    "отпечаток личности (SHA-256-hex канона фразы): $fingerprint"

// Отметка времени показа: пользователю видно, когда экран был открыт.
internal fun backupShownNotice(atMs: Long): String =
    "показано: " + bubbleTimeText(atMs)
