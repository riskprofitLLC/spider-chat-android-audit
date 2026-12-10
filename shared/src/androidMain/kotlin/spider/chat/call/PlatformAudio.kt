package spider.chat.call

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import kotlin.concurrent.thread

// Android-бэкенд аудио звонка: AudioRecord (захват) + AudioTrack (воспроизведение),
// 16 кГц моно PCM16, блоки по 20 мс.
actual class PlatformAudio actual constructor() : AudioBackend {
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    @Volatile private var capturing = false
    private var captureThread: Thread? = null

    override fun startCapture(onFrame: (ShortArray) -> Unit): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(
            CallAudioEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false
        val bufSize = maxOf(minBuf, CallAudioEngine.FRAME_SAMPLES * 2 * 4)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                CallAudioEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
        } catch (_: SecurityException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }
        record = rec
        capturing = true
        rec.startRecording()
        captureThread = thread(name = "call-audio-capture", isDaemon = true) {
            val buf = ShortArray(CallAudioEngine.FRAME_SAMPLES)
            while (capturing) {
                var read = 0
                while (read < buf.size && capturing) {
                    val n = rec.read(buf, read, buf.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == buf.size) onFrame(buf.copyOf())
            }
        }
        return true
    }

    override fun stopCapture() {
        capturing = false
        captureThread?.join(500)
        captureThread = null
        record?.let {
            try { it.stop() } catch (_: IllegalStateException) {}
            it.release()
        }
        record = null
    }

    override fun startPlayback(): Boolean {
        val minBuf = AudioTrack.getMinBufferSize(
            CallAudioEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false
        val bufSize = maxOf(minBuf, CallAudioEngine.FRAME_SAMPLES * 2 * 4)
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(CallAudioEngine.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            return false
        }
        track = t
        t.play()
        return true
    }

    override fun writePlayback(samples: ShortArray) {
        track?.write(samples, 0, samples.size)
    }

    override fun stopPlayback() {
        track?.let {
            try { it.stop() } catch (_: IllegalStateException) {}
            it.release()
        }
        track = null
    }

    override fun release() {
        stopCapture()
        stopPlayback()
    }
}
