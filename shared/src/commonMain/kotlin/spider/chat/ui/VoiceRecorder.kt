package spider.chat.ui

// Воспроизведение локального файла голосового сообщения.
// Платформенная реализация: MediaPlayer (Android) / javax.sound (Desktop).
expect class VoicePlayer {
    fun play(path: String): Boolean
    fun stop()
    var onCompletion: (() -> Unit)?
}

// Запись голоса. Платформенная реализация: MediaRecorder (Android) / TargetDataLine (Desktop).
// Результат записи — RecordedVoice из общего UI.
expect class VoiceRecorder {
    fun start(): Boolean
    fun stop(): RecordedVoice?
    fun cancel()
    val isRecording: Boolean
}

// Нативный выбор файла через пикер ОС.
// Платформенная реализация: ACTION_OPEN_DOCUMENT (Android) / AWT FileDialog (Desktop).
expect class FilePicker {
    fun pick(): PickedFile?
}
