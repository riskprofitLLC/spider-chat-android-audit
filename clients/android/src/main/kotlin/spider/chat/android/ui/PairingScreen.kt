package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderShapes
import spider.chat.ui.theme.LocalSpiderTypography
import spider.chat.ui.theme.LocalSpiderColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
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
import spider.chat.domain.ContactRecord
import spider.chat.domain.RoomOpsCodec
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Роль устройства в сценарии blind-pairing C2: кандидат получает авторизацию от уже
// доверенного устройства личности, trusted выдаёт грант и запечатанный ответ.
internal enum class PairingRole { CANDIDATE, TRUSTED }

// Экран blind-pairing C2 по спеке pairing-scheme.md: сессия из ядра, обмен материалом,
// проверка гранта и открытие ответа настоящими криптооперациями ядра.
@Composable
fun PairingScreen(
    controller: RoomController,
    onBack: () -> Unit,
    // Шлюз крипто-API сопряжения ядра; null — тесты и среда без нативной библиотеки,
    // тогда экран честно называет причину недоступности вместо имитации шагов.
    pairingGatewayProvider: () -> CorePairingGateway? = { controller.pairing() }
) {
    var role by remember { mutableStateOf(PairingRole.CANDIDATE) }
    var showOwnKey by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }

    // Состояние кандидата.
    var sessionBytes by remember { mutableStateOf<ByteArray?>(null) }
    var deviceIndexText by remember { mutableStateOf("1") }
    var offerText by remember { mutableStateOf<String?>(null) }
    var responseInput by remember { mutableStateOf("") }
    var accepted by remember { mutableStateOf<AcceptedPairing?>(null) }
    var contactName by remember { mutableStateOf("") }

    // Состояние доверенного устройства.
    var offerInput by remember { mutableStateOf("") }
    var responseText by remember { mutableStateOf<String?>(null) }
    var confirmIssueVisible by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()

    // Шаг сценария: настоящий вызов ядра вне главного потока, исход — в статус.
    fun runStep(block: () -> Pair<String, Boolean>) {
        val gateway = pairingGatewayProvider()
        if (gateway == null) {
            status = "крипто-API сопряжения недоступно: ядро не инициализировано в этом процессе"
            statusIsError = true
            return
        }
        scope.launch {
            val outcome = withContext(Dispatchers.Default) { block() }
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
            Text(text = "Blind-pairing", style = LocalSpiderTypography.current.headline)

            Text(
                text = pairingExchangeNotice(),
                style = LocalSpiderTypography.current.body,
                color = LocalSpiderColors.current.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )

            Row(horizontalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)) {
                Button(onClick = { role = PairingRole.CANDIDATE }) {
                    Text(text = if (role == PairingRole.CANDIDATE) "• Новое устройство" else "Новое устройство")
                }
                Button(onClick = { role = PairingRole.TRUSTED }) {
                    Text(text = if (role == PairingRole.TRUSTED) "• Доверенное устройство" else "Доверенное устройство")
                }
            }

            Button(onClick = { showOwnKey = !showOwnKey }) {
                Text(text = if (showOwnKey) "Скрыть свой ключ" else "Показать свой ключ")
            }
            if (showOwnKey) {
                OwnKeyBlock(controller.authorKeyHex)
            }

            if (role == PairingRole.CANDIDATE) {
                Text(text = "Новое устройство", style = LocalSpiderTypography.current.title)

                Button(
                    onClick = {
                        runStep {
                            val flow = PairingFlow(pairingGatewayProvider() ?: return@runStep statusPair(
                                "крипто-API сопряжения недоступно: ядро не инициализировано", true
                            ))
                            when (val v = flow.newSession()) {
                                is PairingOutcome.Done -> {
                                    sessionBytes = v.value
                                    offerText = null
                                    accepted = null
                                    statusPair("сессия сопряжения создана ядром (32 байта)", false)
                                }
                                is PairingOutcome.Refused -> statusPair("сессия не создана: " + v.reason, true)
                            }
                        }
                    }
                ) { Text(text = "1. Создать сессию сопряжения") }

                OutlinedTextField(
                    value = deviceIndexText,
                    onValueChange = { deviceIndexText = it.filter { ch -> ch.isDigit() } },
                    label = { Text(text = "Индекс устройства в личности (0 — primary)") },
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    enabled = sessionBytes != null,
                    onClick = {
                        val session = sessionBytes ?: return@Button
                        val index = deviceIndexText.toUIntOrNull()
                        if (index == null) {
                            status = "индекс устройства: ожидается целое число 0..4294967295"
                            statusIsError = true
                            return@Button
                        }
                        runStep {
                            val flow = PairingFlow(pairingGatewayProvider() ?: return@runStep statusPair(
                                "крипто-API сопряжения недоступно: ядро не инициализировано", true
                            ))
                            when (val v = flow.buildOffer(session, index)) {
                                is PairingOutcome.Done -> {
                                    offerText = v.value
                                    accepted = null
                                    statusPair("материал сопряжения собран из ключей ядра", false)
                                }
                                is PairingOutcome.Refused ->
                                    statusPair("материал не собран: " + v.reason, true)
                            }
                        }
                    }
                ) { Text(text = "2. Показать материал для доверенного устройства") }

                if (offerText != null) {
                    MaterialBlock(
                        text = offerText.orEmpty(),
                        caption = "Передайте этот блок доверенному устройству"
                    )
                }

                OutlinedTextField(
                    value = responseInput,
                    onValueChange = { responseInput = it },
                    label = { Text(text = "3. Ответ доверенного устройства (блок материала)") },
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    enabled = sessionBytes != null && offerText != null && responseInput.isNotBlank(),
                    onClick = {
                        val offer = offerText ?: return@Button
                        runStep {
                            val flow = PairingFlow(pairingGatewayProvider() ?: return@runStep statusPair(
                                "крипто-API сопряжения недоступно: ядро не инициализировано", true
                            ))
                            val parsedOffer = when (val v = decodePairingOffer(offer)) {
                                is PairingOutcome.Done -> v.value
                                is PairingOutcome.Refused -> return@runStep statusPair(v.reason, true)
                            }
                            when (val v = flow.acceptResponse(parsedOffer, responseInput)) {
                                is PairingOutcome.Done -> {
                                    accepted = v.value
                                    statusPair(
                                        "сопряжение выполнено: грант проверен, ответ открыт на ключе " +
                                            "этого устройства",
                                        false
                                    )
                                }
                                is PairingOutcome.Refused ->
                                    statusPair("сопряжение не выполнено: " + v.reason, true)
                            }
                        }
                    }
                ) { Text(text = "4. Проверить грант и открыть ответ") }

                val done = accepted
                if (done != null) {
                    Text(
                        text = acceptedPairingSummary(done),
                        style = LocalSpiderTypography.current.body,
                        color = LocalSpiderColors.current.success,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = contactName,
                        onValueChange = { contactName = it },
                        label = { Text(text = "Имя контакта") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            controller.saveContact(
                                ContactRecord(
                                    contactKeyHex = done.contactKeyHex,
                                    displayName = contactName.trim().ifEmpty { "доверенное устройство" },
                                    addedAtMs = System.currentTimeMillis()
                                )
                            )
                            status = contactSavedStatus(done.contactKeyHex)
                            statusIsError = false
                        }
                    ) { Text(text = "5. Сохранить контакт") }
                }
            } else {
                Text(text = "Доверенное устройство", style = LocalSpiderTypography.current.title)

                OutlinedTextField(
                    value = offerInput,
                    onValueChange = { offerInput = it },
                    label = { Text(text = "Материал нового устройства (блок сопряжения)") },
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    enabled = offerInput.isNotBlank(),
                    onClick = { confirmIssueVisible = true }
                ) { Text(text = "Выдать материал сопряжения") }

                val issued = responseText
                if (issued != null) {
                    MaterialBlock(
                        text = issued,
                        caption = "Передайте этот блок новому устройству"
                    )
                }
            }

            if (status.isNotEmpty()) {
                StatusText(text = status, isError = statusIsError)
            }

            Button(onClick = onBack) { Text(text = "Назад") }
        }
    }

    // Выдача материала доверенным устройством: accepted=false — отказ приглашающей
    // стороны, кандидат получит ненулевой код исхода вместо молчания.
    fun issueMaterial(accepted: Boolean) {
        runStep {
            val flow = PairingFlow(pairingGatewayProvider() ?: return@runStep statusPair(
                "крипто-API сопряжения недоступно: ядро не инициализировано", true
            ))
            when (val v = flow.buildResponse(offerInput, accepted)) {
                is PairingOutcome.Done -> {
                    responseText = v.value
                    statusPair(
                        if (accepted) "грант собран и ответ запечатан ядром"
                        else "отказ запечатан ядром: кандидат получит код исхода",
                        false
                    )
                }
                is PairingOutcome.Refused ->
                    statusPair("материал не выдан: " + v.reason, true)
            }
        }
    }

    // Подтверждение выдачи гранта: доверенное устройство видит, КОМУ оно выдаёт
    // авторизацию, до того как ядро подпишет грант и запечатает ответ.
    if (confirmIssueVisible) {
        val parsed = remember(offerInput) { decodePairingOffer(offerInput) }
        AlertDialog(
            onDismissRequest = { confirmIssueVisible = false },
            title = { Text(text = "Выдать авторизацию устройству") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(UiSpec.ItemSpacing)) {
                    when (parsed) {
                        is PairingOutcome.Done -> Text(
                            text = pairingIssueConfirmText(parsed.value)
                        )
                        is PairingOutcome.Refused ->
                            Text(text = "Материал не разобран: " + parsed.reason)
                    }
                    // Отказ — такой же настоящий шаг, как выдача: кандидат получает
                    // ненулевой код исхода, а не молчание.
                    if (parsed is PairingOutcome.Done) {
                        TextButton(
                            onClick = {
                                confirmIssueVisible = false
                                issueMaterial(false)
                            }
                        ) { Text(text = "Отклонить сопряжение") }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = parsed is PairingOutcome.Done,
                    onClick = {
                        confirmIssueVisible = false
                        issueMaterial(true)
                    }
                ) { Text(text = "Выдать") }
            },
            dismissButton = {
                TextButton(onClick = { confirmIssueVisible = false }) {
                    Text(text = "Отмена")
                }
            },
        )
    }

}

// Свой публичный ключ primary с QR: контрастная подложка и цвета — из темы.
@Composable
private fun OwnKeyBlock(ownPubKeyHex: String) {
    Text(
        text = ownPubKeyHex,
        style = LocalSpiderTypography.current.monospace,
        modifier = Modifier.fillMaxWidth()
    )
    val matrix = remember(ownPubKeyHex) { qrBitMatrix(ownPubKeyHex, 256) }
    if (matrix != null) {
        Surface(
            color = LocalSpiderColors.current.surface,
            shape = LocalSpiderShapes.current.small,
            modifier = Modifier.padding(vertical = UiSpec.ItemSpacing)
        ) {
            QrImage(
                matrix = matrix,
                modifier = Modifier
                    .size(QR_IMAGE_SIZE)
                    .padding(UiSpec.SectionSpacing)
            )
        }
    }
    Text(text = ownKeyCaption(ownPubKeyHex), style = LocalSpiderTypography.current.label)
}

// Блок материала сопряжения: текст для ручного переноса плюс QR того же текста.
@Composable
private fun MaterialBlock(text: String, caption: String) {
    Text(text = caption, style = LocalSpiderTypography.current.label)
    Surface(
        color = LocalSpiderColors.current.surfaceVariant,
        shape = LocalSpiderShapes.current.small,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = text,
            style = LocalSpiderTypography.current.monospace,
            modifier = Modifier.padding(UiSpec.CardPadding)
        )
    }
    val matrix = remember(text) { qrBitMatrix(text, 512) }
    if (matrix != null) {
        Surface(
            color = LocalSpiderColors.current.surface,
            shape = LocalSpiderShapes.current.small,
            modifier = Modifier.padding(vertical = UiSpec.ItemSpacing)
        ) {
            QrImage(
                matrix = matrix,
                modifier = Modifier
                    .size(QR_IMAGE_SIZE)
                    .padding(UiSpec.SectionSpacing)
            )
        }
    }
}

// Размеры QR-компонентов не на сетке отступов shared — локальные константы экрана.
private val QR_IMAGE_SIZE = 200.dp

// Пара «текст статуса / признак ошибки» для шагов сценария.
internal fun statusPair(text: String, isError: Boolean): Pair<String, Boolean> = text to isError

// Обмен материалом идёт вручную: транспорт вне спеки ядра, сканер QR в этой сборке
// не реализован — экран называет это прямо, а не имитирует превью камеры.
internal fun pairingExchangeNotice(): String =
    "Обмен материалом идёт вручную: покажите блок доверенному устройству (QR или текст) " +
        "и вставьте его ответ. Сканер QR в этой сборке не реализован."

// Что доверенное устройство подписывает: ключ и индекс кандидата усечённо, сессия —
    // префиксом, чтобы подтверждение было осмысленным.
internal fun pairingIssueConfirmText(offer: PairingOffer): String = buildString {
    append("Выдать авторизацию устройству:\n")
    append("ключ устройства: " + RoomOpsCodec.bytesToHex(offer.deviceKeyBytes32).take(16) + "…\n")
    append("индекс в личности: " + offer.deviceIndex + "\n")
    append("сессия: " + RoomOpsCodec.bytesToHex(offer.sessionBytes32).take(16) + "…\n")
    append("После выдачи грант подпишет primary этой личности, а ответ будет запечатан " +
        "на X25519-ключ кандидата.")
}

// Итог выполненного сопряжения: что именно проверено и какому ключу доверяем.
internal fun acceptedPairingSummary(accepted: AcceptedPairing): String = buildString {
    append("✓ сопряжение выполнено\n")
    append("доверенный primary: " + accepted.contactKeyHex.take(16) + "…\n")
    append("его X25519-адрес: " + accepted.trustedX25519Hex.take(16) + "…\n")
    append("индекс устройства: " + accepted.deviceIndex)
}

// Итог сохранения контакта после НАСТОЯЩЕГО сопряжения: названо, что проверено.
internal fun contactSavedStatus(keyHex: String): String =
    "контакт сохранён после проверки гранта и открытия ответа: " + keyHex.take(16)

// Ключ устройства для сопряжения: 64 hex-символа (32 байта, C2).
fun isDeviceKeyHex(value: String): Boolean =
    value.length == 64 && isHexDigits(value)

// Подпись под своим ключом на экране сопряжения (F-z52 аудита): прежний текст
// «Демо-ключ заглушки» висел над НАСТОЯЩИМ ключом ядра и вводил в заблуждение —
// идентичность подключена (F-07). Демо-ключ остаётся только в среде без .so.
internal fun ownKeyCaption(authorKeyHex: String): String =
    if (authorKeyHex == RoomController.DEMO_AUTHOR_KEY_HEX) {
        "Демо-ключ: ядро недоступно, идентичность не подключена"
    } else {
        "Публичный ключ primary-устройства из ядра (C2)"
    }
