package spider.chat.android.platform

import android.media.AudioDeviceInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.ui.audioDeviceLabel

// Host-тесты классификации аудио-устройств (Ф5): константы AudioDeviceInfo —
// compile-time, поэтому чистые функции работают на JVM без android runtime.
class AudioDevicesTest {

    @Test
    fun outputDeviceTypesClassifyToKinds() {
        assertEquals(AudioDeviceKind.EARPIECE, classifyOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        assertEquals(AudioDeviceKind.SPEAKER, classifyOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(AudioDeviceKind.WIRED, classifyOutputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(AudioDeviceKind.WIRED, classifyOutputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(AudioDeviceKind.WIRED, classifyOutputDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(AudioDeviceKind.BLUETOOTH, classifyOutputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(AudioDeviceKind.BLUETOOTH, classifyOutputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
    }

    @Test
    fun inputDeviceTypesClassifyToKinds() {
        assertEquals(AudioDeviceKind.BUILTIN_MIC, classifyInputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertEquals(AudioDeviceKind.WIRED, classifyInputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(AudioDeviceKind.BLUETOOTH, classifyInputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
    }

    @Test
    fun unknownDeviceTypesAreSkipped() {
        // Неизвестный/неподдерживаемый тип (например, HDMI или AUX) не даёт устройство.
        assertNull(classifyOutputDeviceType(AudioDeviceInfo.TYPE_HDMI))
        assertNull(classifyOutputDeviceType(AudioDeviceInfo.TYPE_AUX_LINE))
        assertNull(classifyOutputDeviceType(9999))
        assertNull(classifyInputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
    }

    @Test
    fun audioDeviceLabelShowsDirectionKindAndName() {
        val speaker = AudioDevice("2", AudioDeviceKind.SPEAKER, "Громкая связь", output = true)
        val mic = AudioDevice("1", AudioDeviceKind.BUILTIN_MIC, "Встроенный микрофон", output = false)
        val bt = AudioDevice("7", AudioDeviceKind.BLUETOOTH, "Buds", output = true)
        val speakerLabel = audioDeviceLabel(speaker)
        assertTrue(speakerLabel.contains("выход"), speakerLabel)
        assertTrue(speakerLabel.contains("громкая связь"), speakerLabel)
        assertTrue(speakerLabel.contains("Громкая связь"), speakerLabel)
        val micLabel = audioDeviceLabel(mic)
        assertTrue(micLabel.contains("вход"), micLabel)
        assertTrue(micLabel.contains("встроенный микрофон"), micLabel)
        assertTrue(audioDeviceLabel(bt).contains("bluetooth"))
    }
}
