package spider.chat.android.platform

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

// Выбор аудио-устройств ввода/вывода для звонка (линия Ф5): динамик / гарнитура /
// проводная / bluetooth там, где платформа их отдаёт. Чистая классификация типов
// вынесена отдельно — константы AudioDeviceInfo compile-time, поэтому функции
// работают и в хост-тестах без android runtime.

enum class AudioDeviceKind { EARPIECE, SPEAKER, WIRED, BLUETOOTH, BUILTIN_MIC }

// Аудио-устройство: id — строковый идентификатор платформы, output=true — выход
// (куда слышно), false — вход (микрофон).
data class AudioDevice(
    val id: String,
    val kind: AudioDeviceKind,
    val name: String,
    val output: Boolean
)

// Классификация типа ВЫХОДНОГО устройства по AudioDeviceInfo.type.
fun classifyOutputDeviceType(type: Int): AudioDeviceKind? = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioDeviceKind.EARPIECE
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioDeviceKind.SPEAKER
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE -> AudioDeviceKind.WIRED
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> AudioDeviceKind.BLUETOOTH
    else -> null
}

// Классификация типа ВХОДНОГО устройства (микрофоны).
fun classifyInputDeviceType(type: Int): AudioDeviceKind? = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> AudioDeviceKind.BUILTIN_MIC
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE -> AudioDeviceKind.WIRED
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioDeviceKind.BLUETOOTH
    else -> null
}

// Провайдер устройств: платформенная часть за интерфейсом, чтобы хост-тесты
// подставляли фейк, а не android runtime.
interface AudioDeviceProvider {
    fun outputDevices(): List<AudioDevice>
    fun inputDevices(): List<AudioDevice>
    fun selectOutput(device: AudioDevice)
    fun selectInput(device: AudioDevice)
    fun selectedOutput(): AudioDevice?
    fun selectedInput(): AudioDevice?
}

// Реальный провайдер поверх AudioManager: перечисление через getDevices, выбор —
// через setCommunicationDevice на API 31+ и legacy-флаги (speakerphone/bt-sco)
// на младших. Все вызовы обёрнуты: отказ устройства не роняет звонок.
class AudioManagerDeviceProvider(context: Context) : AudioDeviceProvider {

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override fun outputDevices(): List<AudioDevice> =
        devices(AudioManager.GET_DEVICES_OUTPUTS, output = true)

    override fun inputDevices(): List<AudioDevice> =
        devices(AudioManager.GET_DEVICES_INPUTS, output = false)

    private fun devices(direction: Int, output: Boolean): List<AudioDevice> {
        val infos = try {
            audioManager.getDevices(direction)
        } catch (e: Exception) {
            emptyArray()
        }
        return infos.mapNotNull { info ->
            val kind = if (output) classifyOutputDeviceType(info.type)
            else classifyInputDeviceType(info.type)
            kind ?: return@mapNotNull null
            AudioDevice(
                id = info.id.toString(),
                kind = kind,
                name = info.productName?.toString()?.takeIf { it.isNotBlank() }
                    ?: defaultName(kind, output),
                output = output
            )
        }
    }

    override fun selectOutput(device: AudioDevice) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val info = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.id.toString() == device.id }
                if (info != null) audioManager.setCommunicationDevice(info)
            } else {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                when (device.kind) {
                    AudioDeviceKind.SPEAKER -> {
                        audioManager.isSpeakerphoneOn = true
                        audioManager.isBluetoothScoOn = false
                    }
                    AudioDeviceKind.BLUETOOTH -> {
                        audioManager.isBluetoothScoOn = true
                        audioManager.isSpeakerphoneOn = false
                    }
                    else -> {
                        audioManager.isSpeakerphoneOn = false
                        audioManager.isBluetoothScoOn = false
                    }
                }
            }
        } catch (e: Exception) {
            // Устройство отвалилось между перечислением и выбором — не роняем вызов.
        }
    }

    override fun selectInput(device: AudioDevice) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val info = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.id.toString() == device.id }
                if (info != null) audioManager.setCommunicationDevice(info)
            }
            // На младших API вход переключается вместе с communication device.
        } catch (e: Exception) {
            // см. selectOutput
        }
    }

    override fun selectedOutput(): AudioDevice? {
        val info = try {
            if (android.os.Build.VERSION.SDK_INT >= 31) audioManager.communicationDevice
            else null
        } catch (e: Exception) {
            null
        } ?: return fallbackSelectedOutput()
        val kind = classifyOutputDeviceType(info.type) ?: return null
        return AudioDevice(info.id.toString(), kind, info.productName?.toString() ?: "", true)
    }

    override fun selectedInput(): AudioDevice? = null

    // Legacy-фолбэк: по флагам AudioManager восстанавливаем выбранный выход.
    private fun fallbackSelectedOutput(): AudioDevice? = when {
        audioManager.isBluetoothScoOn -> AudioDevice("bt-sco", AudioDeviceKind.BLUETOOTH, "Bluetooth", true)
        audioManager.isSpeakerphoneOn -> AudioDevice("speaker", AudioDeviceKind.SPEAKER, "Динамик", true)
        else -> AudioDevice("earpiece", AudioDeviceKind.EARPIECE, "Динамик телефона", true)
    }

    private fun defaultName(kind: AudioDeviceKind, output: Boolean): String =
        if (output) {
            when (kind) {
                AudioDeviceKind.EARPIECE -> "Динамик телефона"
                AudioDeviceKind.SPEAKER -> "Громкая связь"
                AudioDeviceKind.WIRED -> "Проводная гарнитура"
                AudioDeviceKind.BLUETOOTH -> "Bluetooth"
                AudioDeviceKind.BUILTIN_MIC -> "Микрофон"
            }
        } else {
            when (kind) {
                AudioDeviceKind.BUILTIN_MIC -> "Встроенный микрофон"
                AudioDeviceKind.WIRED -> "Микрофон гарнитуры"
                AudioDeviceKind.BLUETOOTH -> "Микрофон Bluetooth"
                else -> "Микрофон"
            }
        }
}
