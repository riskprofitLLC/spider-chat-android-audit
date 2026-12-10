package spider.chat.android.platform

import android.media.MediaPlayer
import java.io.File

// Воспроизведение локального файла голосового сообщения через MediaPlayer.
class VoicePlayer {

    @Volatile
    private var player: MediaPlayer? = null

    var onCompletion: (() -> Unit)? = null

    // Воспроизводит файл; false если файла нет или аудиоподсистема отказала.
    // startAtMs > 0 — resume с сохранённой позиции (переживает рестарт процесса).
    @Synchronized
    fun play(path: String, startAtMs: Int = 0): Boolean {
        stop()
        val file = File(path)
        if (!file.isFile) return false
        var p: MediaPlayer? = null
        return try {
            p = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { onCompletion?.invoke() }
                prepare()
                if (startAtMs > 0) seekTo(startAtMs)
                start()
            }
            player = p
            true
        } catch (_: Exception) {
            p?.release()
            false
        }
    }

    // Текущая позиция воспроизведения (мс); 0 если плеер не запущен.
    @Synchronized
    fun currentPositionMs(): Int {
        val p = player ?: return 0
        return try {
            p.currentPosition
        } catch (_: Exception) {
            0
        }
    }

    @Synchronized
    fun stop() {
        val p = player ?: return
        player = null
        try {
            p.stop()
        } catch (_: Exception) {
            // Клип уже остановился.
        }
        try {
            p.release()
        } catch (_: Exception) {
            // Клип уже закрыт.
        }
    }
}
