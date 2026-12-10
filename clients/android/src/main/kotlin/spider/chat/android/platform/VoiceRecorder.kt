package spider.chat.android.platform

import android.media.MediaRecorder
import spider.chat.ui.RecordedVoice
import java.io.File

// Запись голоса через MediaRecorder: AAC в MPEG_4, 16 кГц, моно, 64 кбит/с.
// Нет микрофона или прав — start() вернёт false, UI покажет отказ без падения.
class VoiceRecorder(private val outputDirectory: File) {

    @Volatile
    private var recorder: MediaRecorder? = null

    @Volatile
    private var recordFile: File? = null

    @Volatile
    private var startTimeMs: Long = 0

    val isRecording: Boolean
        get() = recorder != null

    // Открывает источник звука и начинает запись в файл; false при отказе ОС.
    @Synchronized
    fun start(): Boolean {
        if (isRecording) return false
        var file: File? = null
        return try {
            outputDirectory.mkdirs()
            file = File(outputDirectory, "voice-${System.currentTimeMillis()}.m4a")
            recorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(16_000)
                setAudioChannels(1)
                setAudioEncodingBitRate(64_000)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            recordFile = file
            startTimeMs = System.currentTimeMillis()
            true
        } catch (_: Exception) {
            cleanup()
            file?.takeIf { it.exists() }?.delete()
            false
        }
    }

    // Останавливает запись и возвращает результат; null если записи нет или она пуста.
    @Synchronized
    fun stop(): RecordedVoice? {
        val rec = recorder ?: return null
        val file = recordFile ?: return null
        val durationMs = System.currentTimeMillis() - startTimeMs
        try {
            rec.stop()
        } catch (_: Exception) {
            // Ошибка остановки не должна мешать забрать уже записанные байты.
        }
        try {
            rec.release()
        } catch (_: Exception) {
            // Ресурсы уже могли освободиться.
        }
        cleanup()
        if (!file.isFile || file.length() == 0L) {
            file.delete()
            return null
        }
        return RecordedVoice(file.absolutePath, durationMs, file.length(), SAMPLE_RATE_HZ)
    }

    // Прерывание записи (звонок/экран/место/права): решает через чистую политику —
    // завершает частичную запись, если байты уже есть, иначе отказ (null) и файл удалён.
    @Synchronized
    fun interrupt(interruption: RecordingInterruption): RecordingOutcome {
        val rec = recorder
        val file = recordFile
        val elapsedMs = if (startTimeMs > 0) System.currentTimeMillis() - startTimeMs else 0L
        val hasBytes = file?.isFile == true && file.length() > 0L
        return when (decideRecordingOutcome(interruption, elapsedMs, hasBytes)) {
            is RecordingOutcome.Completed -> {
                // Частичное завершение: забираем уже записанные байты как обычный stop.
                val recorded = stop()
                if (recorded != null) {
                    RecordingOutcome.Completed(recorded.durationMs, recorded.sizeBytes, partial = true)
                } else {
                    RecordingOutcome.Failed(reasonLabel(interruption))
                }
            }
            is RecordingOutcome.Failed -> {
                cancel()
                RecordingOutcome.Failed(reasonLabel(interruption))
            }
        }
    }

    // Отменяет запись без сохранения файла.
    @Synchronized
    fun cancel() {
        val rec = recorder ?: return
        val file = recordFile
        try {
            rec.stop()
        } catch (_: Exception) {
            // Линия уже остановлена.
        }
        try {
            rec.release()
        } catch (_: Exception) {
            // Ресурсы уже освобождены.
        }
        cleanup()
        file?.takeIf { it.exists() }?.delete()
    }

    private fun cleanup() {
        recorder = null
        recordFile = null
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
    }
}
