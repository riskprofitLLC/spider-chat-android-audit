package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import spider.chat.android.data.CoreIdentity
import spider.chat.android.data.CorePairingGateway
import spider.chat.android.data.IdentityBootstrap
import spider.chat.android.data.PairingOutcome
import spider.chat.android.data.SeedVault
import spider.chat.domain.Mnemonic

// Экран личности (C2): восстановление по seed-фразе из защищённого хранилища.
// Публичный ключ primary — настоящий, из API ядра (F-07): именно его ядро
// проставляет авторским ключом исходящего конверта.
@Composable
fun OnboardingScreen(
    controller: RoomController,
    onBack: () -> Unit,
    // Шлюз крипто-API ядра для канонического отпечатка после восстановления;
    // null — среда без нативной библиотеки, отпечаток тогда не показывается.
    pairingGatewayProvider: () -> CorePairingGateway? = { null }
) {
    var phrase by remember { mutableStateOf("") }
    // Канонический отпечаток личности, восстановленной в этом сеансе (из ядра).
    var restoredFingerprint by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    // Признак ошибки для статусной строки (красный текст).
    var statusIsError by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // Фраза в хранилище -> личность процесса восстановлена (или будет при старте).
    val storedPhrase = remember { SeedVault(context).load() }
    val restored = storedPhrase != null

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(text = "Личность", style = LocalSpiderTypography.current.headline)

            if (restored) {
                Text(text = "Личность восстановлена по seed-фразе")
                Text(
                    text = "ключ primary: " + controller.authorKeyHex,
                    style = LocalSpiderTypography.current.monospace,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text =
                        "Фраза хранится зашифрованной (AndroidKeystore). Замена фразы — " +
                            "ввод новой ниже с перезапуском приложения.",
                    style = LocalSpiderTypography.current.label
                )
            }

            // Фраза — моношрифтным токеном: 24 слова читаются как ключ, не как проза.
            OutlinedTextField(
                value = phrase,
                onValueChange = { phrase = it },
                textStyle = LocalSpiderTypography.current.monospace,
                label = { Text(text = "Seed-фраза (24 слова)") },
                modifier = Modifier.fillMaxWidth()
            )

            val violation = seedPhraseViolation(phrase)
            Text(
                text =
                    if (phrase.isBlank()) {
                        "слов: 0 / 24"
                    } else if (violation == null) {
                        "фраза валидна"
                    } else {
                        violation + " (слов: " + seedPhraseWordCount(phrase) + " / 24)"
                    },
                style = LocalSpiderTypography.current.label,
                color =
                    if (violation != null && phrase.isNotBlank()) LocalSpiderColors.current.error
                    else LocalSpiderColors.current.onSurfaceVariant
            )

            // Генерация новой фразы общим кодом домена (A3 Mnemonic.generate):
            // цикл C2 «создать → показать → сохранить» замыкается на клиенте,
            // без экспорта слов из ядра и без дубля словаря BIP-39.
            Button(
                onClick = {
                    phrase = Mnemonic.generate()
                    status = "новая фраза сгенерирована — сохраните её в надёжном месте"
                    statusIsError = false
                }
            ) {
                Text(text = "Создать новую фразу")
            }

            // Кнопка восстановления неактивна без валидной фразы: причина словами,
            // а не только серым цветом.
            if (violation != null || phrase.isBlank()) {
                Text(
                    text = "Восстановление доступно после ввода валидной фразы из 24 слов",
                    style = LocalSpiderTypography.current.label,
                    color = LocalSpiderColors.current.onSurfaceVariant
                )
            }

            Button(
                enabled = violation == null && phrase.isNotBlank(),
                onClick = {
                    // Сохраняем фразу в хранилище и сразу проверяем, что ядро её
                    // принимает: невалидная фраза не должна тихо стать личностью.
                    val saved = SeedVault(context).save(phrase.trim())
                    val restoredKey =
                        if (saved) CoreIdentity.restore(IdentityBootstrap.wordsOf(phrase)) else null
                    // Канонический отпечаток восстановленной личности — из ядра: тем же
                    // экспортом, что экран резервной копии, значение сверяется с ним.
                    var print: String? = null
                    var printRefusal: String? = null
                    if (restoredKey != null) {
                        when (val v = pairingGatewayProvider()?.identityFingerprint()) {
                            is PairingOutcome.Done -> print = v.value
                            is PairingOutcome.Refused -> printRefusal = v.reason
                            null -> Unit
                        }
                    }
                    restoredFingerprint = print
                    val outcome = restoreStatusText(
                        saved = saved,
                        restoredKeyHex = restoredKey?.let { CoreIdentity.hex(it) },
                        fingerprint = print,
                        fingerprintRefusal = printRefusal
                    )
                    status = outcome.first
                    statusIsError = outcome.second
                }
            ) {
                Text(text = if (restored) "Заменить фразу" else "Восстановить личность")
            }

            // Отпечаток восстановленной личности из ядра: тем же каноном, что экран
            // резервной копии — пользователь сверяет два значения, а не верит на слово.
            val shownPrint = restoredFingerprint
            if (shownPrint != null) {
                Text(
                    text = fingerprintCaption(shownPrint),
                    style = LocalSpiderTypography.current.monospace,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (status.isNotEmpty()) {
                StatusText(text = status, isError = statusIsError)
            }

            Button(onClick = onBack) {
                Text(text = "Назад")
            }
        }
    }
}
