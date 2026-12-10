package spider.chat.ui

// Состояние локального голосового сообщения и его воспроизведения.
enum class VoiceMessageState {
    RECORDED,
    PLAYING,
    PLAYED,
    PLAYBACK_FAILED
}

// Голосовое сообщение диалога: локальный путь записи, длительность и размер.
data class VoiceMessage(
    val id: String,
    val roomIdHex: String,
    val path: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val timestampMs: Long,
    val state: VoiceMessageState = VoiceMessageState.RECORDED
) {
    init {
        require(id.isNotBlank()) { "voice message id must not be blank" }
        require(roomIdHex.isNotBlank()) { "room id must not be blank" }
        require(path.isNotBlank()) { "voice message path must not be blank" }
        require(durationMs >= 0L) { "voice message duration must not be negative" }
        require(sizeBytes >= 0L) { "voice message size must not be negative" }
        require(timestampMs >= 0L) { "voice message timestamp must not be negative" }
    }
}

// Результат остановки записи: файл, длительность и размер записи.
data class RecordedVoice(
    val path: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val sampleRateHz: Int
)

// Длительность в mm:ss без платформенного форматирования.
fun formatDuration(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0L) / 1000L
    val seconds = (totalSeconds % 60L).toString().padStart(2, '0')
    return "${totalSeconds / 60L}:$seconds"
}
