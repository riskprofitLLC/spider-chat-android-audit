package spider.chat.android.ui

import spider.chat.ui.theme.LocalSpiderTypography
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import spider.chat.android.data.PinController
import spider.chat.ui.components.SpiderButton
import spider.chat.ui.components.SpiderButtonVariant

// PIN-экран (C6.3 option C, UX решением владельца): создание PIN на первом запуске,
// разблокировка запечатанного хранилища, смена PIN, «зabyt PIN» -> wipe.
// Wipe честно показан пользователю: все данные стёрты безвозвратно (duress-решение владельца).
@Composable
fun PinScreen(
    controller: PinController,
    mode: PinMode,
    onUnlocked: () -> Unit,
    onWiped: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null
) {
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var oldPin by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    // Признак ошибки для статусной строки (красный текст).
    var statusIsError by remember { mutableStateOf(false) }
    var showForgotDialog by remember { mutableStateOf(false) }
    var wiped by remember { mutableStateOf(false) }

    fun submit() {
        status = ""
        statusIsError = false
        when (mode) {
            PinMode.CREATE -> when (val r = controller.createPin(pin, confirm)) {
                PinController.PinResult.Created -> onUnlocked()
                is PinController.PinResult.PinTooShort ->
                    status = pinFormatRefusal(pin) ?: "PIN короче ${PinController.MIN_PIN_LENGTH} цифр"
                is PinController.PinResult.PinsDoNotMatch -> status = "PIN не совпадают"
                else -> status = "не удалось создать хранилище"
            }
            PinMode.UNLOCK -> when (val r = controller.unlock(pin)) {
                PinController.PinResult.Unlocked -> onUnlocked()
                is PinController.PinResult.WrongPin ->
                    status = "неверный PIN, осталось попыток: ${r.remaining}"
                PinController.PinResult.Wiped -> {
                    wiped = true
                    status = ""
                    onWiped?.invoke()
                }
                is PinController.PinResult.PinTooShort ->
                    status = pinFormatRefusal(pin) ?: "PIN короче ${PinController.MIN_PIN_LENGTH} цифр"
                else -> status = "хранилище недоступно"
            }
            PinMode.CHANGE -> when (val r = controller.changePin(oldPin, pin, confirm)) {
                PinController.PinResult.Unlocked -> onUnlocked()
                is PinController.PinResult.WrongPin -> status = "неверный текущий PIN"
                is PinController.PinResult.PinTooShort ->
                    status = pinFormatRefusal(pin) ?: "новый PIN короче ${PinController.MIN_PIN_LENGTH} цифр"
                is PinController.PinResult.PinsDoNotMatch -> status = "новые PIN не совпадают"
                else -> status = "не удалось сменить PIN"
            }
        }
        // Любое непустое сообщение об ошибке после submit — красное (успех уходит с экрана).
        statusIsError = status.isNotEmpty()
    }

    if (showForgotDialog) {
        AlertDialog(
            onDismissRequest = { showForgotDialog = false },
            title = { Text(text = "Забыли PIN?") },
            text = {
                Text(
                    text = "Все данные приложения будут БЕЗВОЗВРАТНО стёрты " +
                        "(запечатанное хранилище и медиа). Это защита от подбора PIN. " +
                        "Восстановить данные нельзя — продолжить?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showForgotDialog = false
                    if (controller.forgotPinWipe() is PinController.PinResult.Wiped) {
                        wiped = true
                        pin = ""
                        confirm = ""
                        onWiped?.invoke()
                    }
                }) { Text(text = "Стереть данные") }
            },
            dismissButton = {
                TextButton(onClick = { showForgotDialog = false }) { Text(text = "Отмена") }
            }
        )
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(UiSpec.ScreenPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpec.SectionSpacing)
        ) {
            Text(
                text = when (mode) {
                    PinMode.CREATE -> "Создание PIN"
                    PinMode.UNLOCK -> "Разблокировка"
                    PinMode.CHANGE -> "Смена PIN"
                },
                style = LocalSpiderTypography.current.headline
            )
            if (wiped) {
                // Wipe surfaced честно: потеря данных проговорена явно, дальше — новый PIN.
                Text(
                    text = "PIN был забыт или введён неверно 5 раз: все данные стёрты " +
                        "безвозвратно. Создайте новый PIN — хранилище будет пустым.",
                    style = LocalSpiderTypography.current.body
                )
            }
            Text(
                text = when (mode) {
                    PinMode.CREATE -> "Придумайте PIN (минимум ${PinController.MIN_PIN_LENGTH} цифры, " +
                        "только цифры). Он защищает все данные на устройстве."
                    PinMode.UNLOCK -> "Введите PIN для разблокировки хранилища."
                    PinMode.CHANGE -> "Введите текущий PIN и новый."
                },
                style = LocalSpiderTypography.current.body
            )
            if (mode == PinMode.CHANGE) {
                OutlinedTextField(
                    value = oldPin,
                    onValueChange = { oldPin = it },
                    label = { Text(text = "Текущий PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it },
                label = { Text(text = if (mode == PinMode.CHANGE) "Новый PIN" else "PIN") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth()
            )
            if (mode != PinMode.UNLOCK) {
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it },
                    label = { Text(text = if (mode == PinMode.CHANGE) "Новый PIN ещё раз" else "PIN ещё раз") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Button(
                onClick = { submit() },
                modifier = Modifier.fillMaxWidth().heightIn(min = UiSpec.MinTouchTarget)
            ) {
                Text(text = when (mode) {
                    PinMode.CREATE -> "Создать PIN"
                    PinMode.UNLOCK -> "Разблокировать"
                    PinMode.CHANGE -> "Сменить PIN"
                })
            }
            if (status.isNotEmpty()) {
                StatusText(text = status, isError = statusIsError)
            }
            if (mode == PinMode.UNLOCK && !wiped) {
                // Стереть все данные — деструктивное действие: вариант Destructive,
                // а не текстовая ссылка общего вида.
                SpiderButton(
                    text = "Забыли PIN — стереть все данные",
                    onClick = { showForgotDialog = true },
                    variant = SpiderButtonVariant.Destructive
                )
            }
            if (onBack != null && mode == PinMode.CHANGE) {
                TextButton(onClick = onBack) { Text(text = "Назад") }
            }
        }
    }
}

enum class PinMode { CREATE, UNLOCK, CHANGE }

// Причина отказа формата PIN — исчерпывающая (F12 аудита клиентов): прежний текст
// «PIN короче 4 цифр» не называл второго требования «только цифры», поэтому
// ввод букв выглядел для пользователя необъяснимым отказом. Обе проверки
// валидатора (data/PinController.pinValid) называются всегда.
fun pinFormatRefusal(pin: String, minLength: Int = PinController.MIN_PIN_LENGTH): String? {
    val tooShort = pin.length < minLength
    val notDigits = !pin.all { it in '0'..'9' }
    return when {
        tooShort && notDigits -> "PIN — минимум $minLength цифры, только цифры"
        tooShort -> "PIN короче $minLength цифр"
        notDigits -> "в PIN только цифры"
        else -> null
    }
}
