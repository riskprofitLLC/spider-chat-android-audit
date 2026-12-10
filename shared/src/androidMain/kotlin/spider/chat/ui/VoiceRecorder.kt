package spider.chat.ui

// Заглушка реализации VoiceRecorder для Android.
// Реальную реализацию (MediaRecorder) подготовит A4 в своей зоне.
actual class VoiceRecorder {
    actual fun start(): Boolean = false
    actual fun stop(): RecordedVoice? = null
    actual fun cancel() {}
    actual val isRecording: Boolean get() = false
}
