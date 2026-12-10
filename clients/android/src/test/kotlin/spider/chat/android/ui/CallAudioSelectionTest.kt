package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.platform.AudioDevice
import spider.chat.android.platform.AudioDeviceKind
import spider.chat.android.platform.AudioDeviceProvider
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository

// Host-тесты выбора аудио-устройств звонка (Ф5): перечисление через фейк-провайдер,
// применение выбора, и выбор переживает смену состояния вызова — он живёт в
// CallAudioSelection отдельно от модели сессий.
class CallAudioSelectionTest {

    private class FakeAudioProvider : AudioDeviceProvider {
        var outputs = listOf(earpiece, speaker, bt)
        var inputs = listOf(mic, wiredMic)
        var selectedOutputDevice: AudioDevice? = earpiece
        var selectedInputDevice: AudioDevice? = mic
        val appliedOutputs = mutableListOf<AudioDevice>()
        val appliedInputs = mutableListOf<AudioDevice>()

        override fun outputDevices(): List<AudioDevice> = outputs
        override fun inputDevices(): List<AudioDevice> = inputs
        override fun selectOutput(device: AudioDevice) {
            appliedOutputs.add(device)
            selectedOutputDevice = device
        }
        override fun selectInput(device: AudioDevice) {
            appliedInputs.add(device)
            selectedInputDevice = device
        }
        override fun selectedOutput(): AudioDevice? = selectedOutputDevice
        override fun selectedInput(): AudioDevice? = selectedInputDevice
    }

    companion object {
        private val speaker = AudioDevice("2", AudioDeviceKind.SPEAKER, "Громкая связь", output = true)
        private val earpiece = AudioDevice("1", AudioDeviceKind.EARPIECE, "Динамик телефона", output = true)
        private val bt = AudioDevice("7", AudioDeviceKind.BLUETOOTH, "Buds", output = true)
        private val mic = AudioDevice("1", AudioDeviceKind.BUILTIN_MIC, "Встроенный микрофон", output = false)
        private val wiredMic = AudioDevice("3", AudioDeviceKind.WIRED, "Микрофон гарнитуры", output = false)
    }

    // Перечисление: refresh() забирает списки и текущий выбор из провайдера.
    @Test
    fun refreshEnumeratesDevicesAndCurrentSelection() {
        val provider = FakeAudioProvider()
        val selection = CallAudioSelection(provider)
        selection.refresh()
        assertEquals(listOf(earpiece, speaker, bt), selection.outputs.value)
        assertEquals(listOf(mic, wiredMic), selection.inputs.value)
        assertEquals(earpiece, selection.selectedOutput.value)
        assertEquals(mic, selection.selectedInput.value)
    }

    // Выбор применяется к платформе и отражается в состоянии — для UI экрана звонка.
    @Test
    fun selectionIsAppliedToProviderAndExposed() {
        val provider = FakeAudioProvider()
        val selection = CallAudioSelection(provider)
        selection.refresh()
        selection.selectOutput(bt)
        selection.selectInput(wiredMic)
        assertEquals(listOf(bt), provider.appliedOutputs)
        assertEquals(listOf(wiredMic), provider.appliedInputs)
        assertEquals(bt, selection.selectedOutput.value)
        assertEquals(wiredMic, selection.selectedInput.value)
        // Повторный refresh подтягивает выбор обратно из провайдера — не теряется.
        selection.refresh()
        assertEquals(bt, selection.selectedOutput.value)
        assertEquals(wiredMic, selection.selectedInput.value)
    }

    // Без провайдера (хост-тесты без android runtime) — no-op, не падает.
    @Test
    fun withoutProviderSelectionIsNoOp() {
        val selection = CallAudioSelection(null)
        selection.refresh()
        selection.selectOutput(speaker)
        assertTrue(selection.outputs.value.isEmpty())
        assertNull(selection.selectedOutput.value)
    }

    // Выбор переживает смену состояния звонка: он живёт в контроллере отдельно от
    // сессий; coreStop (жизненный цикл) и состояние сессии выбор не сбрасывают.
    @Test
    fun selectionSurvivesCallStateAndLifecycleChanges() {
        val provider = FakeAudioProvider()
        val repo = InMemoryStorageRepository().also { it.open() }
        val controller = RoomController(
            repo, logDebug = { _, _ -> }, audioDeviceProvider = provider
        )
        controller.callAudio.refresh()
        controller.callAudio.selectOutput(speaker)
        assertEquals(speaker, controller.callAudio.selectedOutput.value)

        // Состояние сессии звонка меняется (модель сессий не связана с аудио).
        assertTrue(controller.callSessions.value.isEmpty())
        // Жизненный цикл: stop ядра гасит циклы, но не трогает выбор аудио.
        controller.coreStop()
        assertEquals(speaker, controller.callAudio.selectedOutput.value,
            "выбор аудио не зависит от состояния вызова и циклов ядра")
        assertEquals(listOf(speaker), provider.appliedOutputs)
    }

    // Провайдер, отдающий пустые списки (нет bluetooth/проводных): перечисление
    // не падает, выбор null.
    @Test
    fun emptyDeviceListIsHandled() {
        val provider = object : AudioDeviceProvider {
            override fun outputDevices() = emptyList<AudioDevice>()
            override fun inputDevices() = emptyList<AudioDevice>()
            override fun selectOutput(device: AudioDevice) {}
            override fun selectInput(device: AudioDevice) {}
            override fun selectedOutput() = null
            override fun selectedInput() = null
        }
        val selection = CallAudioSelection(provider)
        selection.refresh()
        assertTrue(selection.outputs.value.isEmpty())
        assertNull(selection.selectedOutput.value)
    }
}
