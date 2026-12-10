package spider.chat.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import spider.chat.domain.RoomOpsCodec
import uniffi.spider_core.AudioFrameRecord
import uniffi.spider_core.callAudioDecode
import uniffi.spider_core.callAudioEncode
import uniffi.spider_core.callAudioIsAudio

// Аудио-движок звонка (Ф5, F-z55): захват → кадр 20 мс → payload 0x09/0x04 →
// отправка через переданный send; приём → джиттер-буфер → воспроизведение.
// Кадры НЕ пишутся в лог комнаты: seq берётся из отдельного диапазона
// AUDIO_SEQ_BASE, чтобы не пересекаться с seq текстовых конвертов.
// Платформенный захват/воспроизведение — expect/actual PlatformAudio.

// Бэкенд аудио: захват микрофона и вывод на динамик.
// Реализации: androidMain (AudioRecord/AudioTrack), jvmMain (javax.sound.sampled).
interface AudioBackend {
    // Захват: onFrame вызывается из потока захвата блоками по FRAME_SAMPLES сэмплов.
    // false — микрофон недоступен (нет разрешения/устройства).
    fun startCapture(onFrame: (ShortArray) -> Unit): Boolean
    fun stopCapture()
    // Воспроизведение: блокирующая запись блока в линию вывода.
    fun startPlayback(): Boolean
    fun writePlayback(samples: ShortArray)
    fun stopPlayback()
    fun release()
}

expect class PlatformAudio() : AudioBackend

class CallAudioEngine(
    private val platform: AudioBackend = PlatformAudio(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val FRAME_SAMPLES = 320 // 20 мс при 16 кГц
        // Аудиокадры живут в своём диапазоне seq: лог комнаты их не хранит,
        // пересечения с seq текстовых конвертов быть не должно.
        const val AUDIO_SEQ_BASE = 1L shl 62
        private const val JITTER_TARGET = 3
        private const val JITTER_MAX = 8
        private const val FRAME_MS = 20L
    }

    @Volatile
    var isActive: Boolean = false
        private set

    // Счётчики для диагностики (видны в логах клиента).
    @Volatile var framesSent: Long = 0; private set
    @Volatile var framesReceived: Long = 0; private set
    @Volatile var framesDropped: Long = 0; private set

    private var sessionId: ByteArray? = null
    private var seq: Long = 0
    private var sendPayload: ((ByteArray) -> Unit)? = null
    // Джиттер-буфер с упорядочиванием по seq кадра: сеть может доставить кадры
    // не по порядку, воспроизводим строго по возрастанию seq.
    private val jitter = sortedMapOf<Long, ShortArray>()
    private var nextPlaySeq: Long = 0
    private var primed = false
    private var playbackJob: Job? = null

    // Старт медиа-пути сессии. sendPayload — отправка payload конверта 0x09.
    // false — платформа не дала микрофон/динамик; сигналинг при этом не трогаем.
    fun start(sessionIdHex: String, sendPayload: (ByteArray) -> Unit): Boolean {
        if (isActive) return true
        val sid = try {
            RoomOpsCodec.hexToBytes(sessionIdHex)
        } catch (_: Exception) {
            return false
        }
        if (sid.size != 32) return false
        if (!platform.startPlayback()) return false
        val captureOk = platform.startCapture { block -> onCaptured(block) }
        if (!captureOk) {
            platform.stopPlayback()
            return false
        }
        sessionId = sid
        seq = 0
        framesSent = 0
        framesReceived = 0
        framesDropped = 0
        jitter.clear()
        nextPlaySeq = 0
        primed = false
        this.sendPayload = sendPayload
        isActive = true
        playbackJob = scope.launch { playbackLoop() }
        return true
    }

    fun stop() {
        if (!isActive && sessionId == null) return
        isActive = false
        playbackJob?.cancel()
        playbackJob = null
        platform.stopCapture()
        platform.stopPlayback()
        platform.release()
        sessionId = null
        sendPayload = null
        jitter.clear()
        nextPlaySeq = 0
        primed = false
    }

    // Входящий payload конверта 0x09: аудиокадр → джиттер-буфер.
    // Не аудио (сигналинг) — false, вызывающий код обрабатывает как раньше.
    fun onIncomingPayload(payload: ByteArray): Boolean {
        if (!callAudioIsAudio(payload)) return false
        val frame = try {
            callAudioDecode(payload)
        } catch (_: Exception) {
            return true // это аудиокадр, но битый — молча роняем, не пускаем в сигналинг
        }
        if (!isActive) return true
        val sid = sessionId ?: return true
        if (!frame.sessionId.contentEquals(sid)) return true // чужая сессия
        framesReceived++
        val frameSeq = frame.seq.toLong()
        val samples = ShortArray(frame.samples.size) { frame.samples[it] }
        synchronized(jitter) {
            if (frameSeq < nextPlaySeq) {
                framesDropped++ // опоздавший кадр — уже не нужен
                return true
            }
            if (jitter.size >= JITTER_MAX) {
                // Буфер полон: вытесняем самый старый (наименьший seq).
                val oldest = jitter.firstKey()
                jitter.remove(oldest)
                framesDropped++
            }
            jitter[frameSeq] = samples
        }
        return true
    }

    private fun onCaptured(block: ShortArray) {
        val sid = sessionId ?: return
        val sender = sendPayload ?: return
        val frame = AudioFrameRecord(
            sessionId = sid,
            seq = seq.toULong(),
            captureTsMs = System.currentTimeMillis(),
            sampleRate = SAMPLE_RATE.toUInt(),
            channels = CHANNELS.toUByte(),
            samples = block.toList(),
        )
        seq += 1
        val payload = try {
            callAudioEncode(frame)
        } catch (_: Exception) {
            return
        }
        framesSent++
        try {
            sender(payload)
        } catch (_: Exception) {
            // Кадр потерян — для живого аудио это нормально, ретрансляции нет.
        }
    }

    private suspend fun playbackLoop() {
        val silence = ShortArray(FRAME_SAMPLES)
        while (isActive) {
            val block: ShortArray = synchronized(jitter) {
                if (!primed) {
                    if (jitter.size >= JITTER_TARGET) {
                        primed = true
                    } else {
                        null
                    }
                }
                if (primed) {
                    val next = jitter.remove(nextPlaySeq)
                    if (next != null) {
                        nextPlaySeq += 1
                        next
                    } else {
                        // Дырка в потоке: пропускаем seq вперёд, чтобы не встать навсегда.
                        if (jitter.isNotEmpty() && jitter.firstKey() > nextPlaySeq) {
                            val first = jitter.firstKey()
                            nextPlaySeq = first
                            val b = jitter.remove(first)
                            nextPlaySeq += 1
                            b
                        } else {
                            null
                        }
                    }
                } else {
                    null
                }
            } ?: silence
            platform.writePlayback(block)
            delay(FRAME_MS)
        }
    }
}
