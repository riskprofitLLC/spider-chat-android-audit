package spider.chat.android.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import spider.chat.android.platform.AudioDevice
import spider.chat.android.platform.AudioDeviceKind
import spider.chat.android.platform.AudioDeviceProvider

// Состояние выбора аудио-устройств для звонка (линия Ф5): списки доступных
// входов/выходов и выбранные устройства. Живёт в контроллере отдельно от
// состояния сессий звонка — смена состояния сессии (CALLING -> ACTIVE -> ENDED)
// выбор не сбрасывает. Применение выбора — через платформенный провайдер.
class CallAudioSelection(
    private val provider: AudioDeviceProvider?
) {
    private val _outputs = MutableStateFlow<List<AudioDevice>>(emptyList())
    val outputs: StateFlow<List<AudioDevice>> = _outputs.asStateFlow()

    private val _inputs = MutableStateFlow<List<AudioDevice>>(emptyList())
    val inputs: StateFlow<List<AudioDevice>> = _inputs.asStateFlow()

    private val _selectedOutput = MutableStateFlow<AudioDevice?>(null)
    val selectedOutput: StateFlow<AudioDevice?> = _selectedOutput.asStateFlow()

    private val _selectedInput = MutableStateFlow<AudioDevice?>(null)
    val selectedInput: StateFlow<AudioDevice?> = _selectedInput.asStateFlow()

    // Перечисление устройств у платформы; выбранные подтягиваются из провайдера.
    fun refresh() {
        val p = provider ?: return
        _outputs.value = p.outputDevices()
        _inputs.value = p.inputDevices()
        _selectedOutput.value = p.selectedOutput()
        _selectedInput.value = p.selectedInput()
    }

    fun selectOutput(device: AudioDevice) {
        val p = provider ?: return
        p.selectOutput(device)
        _selectedOutput.value = device
    }

    fun selectInput(device: AudioDevice) {
        val p = provider ?: return
        p.selectInput(device)
        _selectedInput.value = device
    }
}

// Подпись устройства для UI (чистая функция — проверяется хост-тестом).
fun audioDeviceLabel(device: AudioDevice): String {
    val kindLabel = when (device.kind) {
        AudioDeviceKind.EARPIECE -> "телефон"
        AudioDeviceKind.SPEAKER -> "громкая связь"
        AudioDeviceKind.WIRED -> "проводная"
        AudioDeviceKind.BLUETOOTH -> "bluetooth"
        AudioDeviceKind.BUILTIN_MIC -> "встроенный микрофон"
    }
    val direction = if (device.output) "выход" else "вход"
    return "$direction: $kindLabel — ${device.name}"
}
