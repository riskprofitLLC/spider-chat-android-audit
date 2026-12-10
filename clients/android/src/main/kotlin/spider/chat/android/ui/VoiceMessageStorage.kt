package spider.chat.android.ui

import spider.chat.domain.StorageRepository
import spider.chat.ui.VoiceMessage
import spider.chat.ui.VoiceMessageState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

// Хранилище локальных голосовых по C6: manifest и аудио идут через шов
// MediaChunkStore (по умолчанию inline в media_chunks; при file-backed v5 —
// в файлы, переключение одной строкой в MediaChunkStoreFactory). Путь и
// длительность остаются локальными и не попадают в общий room_state.
class VoiceMessageStorage(
    private val storage: StorageRepository,
    private val chunkStore: spider.chat.android.data.MediaChunkStore =
        spider.chat.android.data.MediaChunkStoreFactory.inline(storage)
) {

    fun save(message: VoiceMessage): VoiceMessage? {
        val file = File(message.path)
        if (!file.isFile || file.length() > MAX_AUDIO_BYTES) return null

        val canonicalFile = try {
            file.canonicalFile
        } catch (_: Exception) {
            return null
        }
        val audioBytes = try {
            canonicalFile.readBytes()
        } catch (_: Exception) {
            return null
        }
        if (audioBytes.size > MAX_AUDIO_BYTES) return null
        val normalized = message.copy(
            path = canonicalFile.path,
            sizeBytes = audioBytes.size.toLong(),
            state = VoiceMessageState.RECORDED
        )
        val manifest = try {
            encodeManifest(normalized)
        } catch (_: Exception) {
            return null
        }

        return try {
            // Manifest пишется последним и служит признаком завершённого сохранения.
            chunkStore.saveChunk(normalized.id, AUDIO_CHUNK_INDEX, audioBytes, normalized.timestampMs)
            chunkStore.saveChunk(normalized.id, MANIFEST_CHUNK_INDEX, manifest, normalized.timestampMs)
            if (!appendToRoomIndex(normalized.roomIdHex, normalized.id, normalized.timestampMs)) {
                return null
            }
            normalized
        } catch (_: Exception) {
            null
        }
    }

    fun messages(roomIdHex: String): List<VoiceMessage> =
        readRoomIndex(roomIdHex).mapNotNull { load(it) }

    fun load(mediaId: String): VoiceMessage? {
        val manifest = chunkStore.chunkOf(mediaId, MANIFEST_CHUNK_INDEX) ?: return null
        val message = decodeManifest(mediaId, manifest) ?: return null
        val file = File(message.path)

        if (!file.isFile) {
            val audioBytes = chunkStore.chunkOf(mediaId, AUDIO_CHUNK_INDEX) ?: return null
            if (audioBytes.size > MAX_AUDIO_BYTES) return null
            try {
                file.parentFile?.mkdirs()
                file.writeBytes(audioBytes)
            } catch (_: Exception) {
                return null
            }
        }
        return message.copy(sizeBytes = file.length())
    }

    private fun appendToRoomIndex(
        roomIdHex: String,
        mediaId: String,
        timestampMs: Long
    ): Boolean {
        val ids = readRoomIndex(roomIdHex).toMutableList()
        if (mediaId !in ids) ids.add(mediaId)
        val index = encodeRoomIndex(ids)
        chunkStore.saveChunk(roomIndexMediaId(roomIdHex), MANIFEST_CHUNK_INDEX, index, timestampMs)
        return true
    }

    private fun readRoomIndex(roomIdHex: String): List<String> {
        val chunk = chunkStore.chunkOf(roomIndexMediaId(roomIdHex), MANIFEST_CHUNK_INDEX)
            ?: return emptyList()
        return decodeRoomIndex(chunk).orEmpty()
    }

    private fun encodeRoomIndex(ids: List<String>): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { stream ->
            stream.write(ROOM_INDEX_MAGIC)
            stream.writeInt(MANIFEST_VERSION)
            stream.writeInt(ids.size)
            ids.forEach { stream.writeString(it, MAX_MEDIA_ID_BYTES) }
        }
        return output.toByteArray()
    }

    private fun decodeRoomIndex(bytes: ByteArray): List<String>? =
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { stream ->
                if (!stream.readNBytes(ROOM_INDEX_MAGIC.size).contentEquals(ROOM_INDEX_MAGIC)) {
                    return null
                }
                if (stream.readInt() != MANIFEST_VERSION) return null
                val count = stream.readInt()
                if (count < 0 || count > MAX_ROOM_MESSAGES) return null
                buildList {
                    repeat(count) {
                        val id = stream.readString(MAX_MEDIA_ID_BYTES) ?: return null
                        add(id)
                    }
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun encodeManifest(message: VoiceMessage): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { stream ->
            stream.write(MANIFEST_MAGIC)
            stream.writeInt(MANIFEST_VERSION)
            stream.writeString(message.roomIdHex, MAX_ROOM_ID_BYTES)
            stream.writeString(message.path, MAX_PATH_BYTES)
            stream.writeLong(message.durationMs)
            stream.writeLong(message.sizeBytes)
            stream.writeLong(message.timestampMs)
        }
        return output.toByteArray()
    }

    private fun decodeManifest(mediaId: String, bytes: ByteArray): VoiceMessage? =
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { stream ->
                if (!stream.readNBytes(MANIFEST_MAGIC.size).contentEquals(MANIFEST_MAGIC)) {
                    return null
                }
                if (stream.readInt() != MANIFEST_VERSION) return null
                val roomId = stream.readString(MAX_ROOM_ID_BYTES) ?: return null
                val path = stream.readString(MAX_PATH_BYTES) ?: return null
                val durationMs = stream.readLong()
                val sizeBytes = stream.readLong()
                val timestampMs = stream.readLong()
                VoiceMessage(
                    id = mediaId,
                    roomIdHex = roomId,
                    path = path,
                    durationMs = durationMs,
                    sizeBytes = sizeBytes,
                    timestampMs = timestampMs
                )
            }
        } catch (_: Exception) {
            null
        }

    private fun DataOutputStream.writeString(value: String, maxBytes: Int) {
        val encoded = value.toByteArray(StandardCharsets.UTF_8)
        require(encoded.size <= maxBytes) { "voice metadata string is too long" }
        writeInt(encoded.size)
        write(encoded)
    }

    private fun DataInputStream.readString(maxBytes: Int): String? {
        val length = readInt()
        if (length < 0 || length > maxBytes) return null
        val encoded = readNBytes(length)
        if (encoded.size != length) return null
        return String(encoded, StandardCharsets.UTF_8)
    }

    companion object {
        private const val MANIFEST_CHUNK_INDEX = 0
        private const val AUDIO_CHUNK_INDEX = 1
        private const val MANIFEST_VERSION = 1
        private const val MAX_ROOM_ID_BYTES = 1024
        private const val MAX_MEDIA_ID_BYTES = 1024
        private const val MAX_ROOM_MESSAGES = 10_000
        private const val MAX_PATH_BYTES = 8192
        private const val MAX_AUDIO_BYTES = 64 * 1024 * 1024
        private val MANIFEST_MAGIC = "SPVOICE".toByteArray(StandardCharsets.UTF_8)
        private val ROOM_INDEX_MAGIC = "SPVOICEIDX".toByteArray(StandardCharsets.UTF_8)

        private fun roomIndexMediaId(roomIdHex: String): String = "voice-room:$roomIdHex"
    }
}
