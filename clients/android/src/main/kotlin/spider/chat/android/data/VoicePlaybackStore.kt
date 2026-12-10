package spider.chat.android.data

import java.io.File

// Durable-хранилище позиций воспроизведения голосовых сообщений (робастность Ф6):
// позиция по voice id переживает смену конфигурации и смерть процесса — после
// рестарта воспроизведение продолжается с сохранённой позиции, а не с начала.
// Формат: одна строка "voiceId<TAB>positionMs" на устройство, запись через
// временный файл (как outbox-журнал).
class VoicePlaybackStore(
    private val storeFile: File
) {
    private val positions = mutableMapOf<String, Long>()

    init {
        replay()
    }

    // Сохранить позицию; позиция вне длительности клипа зажимается в [0, durationMs].
    fun savePosition(voiceId: String, positionMs: Long, durationMs: Long) {
        positions[voiceId] = clampPosition(positionMs, durationMs)
        persist()
    }

    // Сохранённая позиция для resume; null — воспроизведение с начала.
    fun positionOf(voiceId: String): Long? = positions[voiceId]

    fun clear(voiceId: String) {
        if (positions.remove(voiceId) != null) persist()
    }

    private fun replay() {
        if (!storeFile.isFile) return
        storeFile.readLines().forEach { line ->
            if (line.isBlank()) return@forEach
            val parts = line.split("\t")
            if (parts.size != 2) return@forEach
            val pos = parts[1].toLongOrNull() ?: return@forEach
            if (pos >= 0) positions[parts[0]] = pos
        }
    }

    private fun persist() {
        val body = positions.entries
            .sortedBy { it.key }
            .joinToString("") { "${it.key}\t${it.value}\n" }
        storeFile.parentFile?.mkdirs()
        val tmp = File(storeFile.parentFile, storeFile.name + ".tmp")
        tmp.writeText(body)
        if (!tmp.renameTo(storeFile)) {
            tmp.copyTo(storeFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val STORE_NAME = "voice-playback.pos"

        fun storeFileIn(dir: File): File = File(dir, STORE_NAME)

        // Позиция resume зажимается в допустимый диапазон клипа.
        fun clampPosition(positionMs: Long, durationMs: Long): Long =
            positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
    }
}
