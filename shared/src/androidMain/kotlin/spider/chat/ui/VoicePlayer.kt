package spider.chat.ui

// Заглушка реализации VoicePlayer для Android.
// Реальную реализацию (MediaPlayer) подготовит A4 в своей зоне.
actual class VoicePlayer {
    actual fun play(path: String): Boolean = false
    actual fun stop() {}
    actual var onCompletion: (() -> Unit)? = null
}
