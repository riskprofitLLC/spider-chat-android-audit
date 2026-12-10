package spider.chat.android.ui

import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.ui.VoiceMessage
import spider.chat.ui.formatDuration
import java.io.File

// Хост-тесты голосовых сообщений Android: модель, формат длительности,
// хранение в media_chunks через StorageRepository (shared jvm-вариант).
// Микрофон и медиа-плеер не задействованы (как на desktop: тесты без железа).
class VoiceMessagesTest {

    private val room = "11".repeat(32)

    @Test
    fun formatDurationMsSs() {
        assertEquals("0:00", formatDuration(0))
        assertEquals("0:05", formatDuration(5_000))
        assertEquals("1:00", formatDuration(60_000))
        assertEquals("1:23", formatDuration(83_400))
        assertEquals("0:00", formatDuration(-100))
    }

    @Test
    fun voiceMessageModelRejectsInvalidFields() {
        assertFailsWith<IllegalArgumentException> { VoiceMessage("", room, "/путь/a.m4a", 1000, 100, 1000) }
        assertFailsWith<IllegalArgumentException> { VoiceMessage("id", "", "/путь/a.m4a", 1000, 100, 1000) }
        assertFailsWith<IllegalArgumentException> { VoiceMessage("id", room, "", 1000, 100, 1000) }
        assertFailsWith<IllegalArgumentException> { VoiceMessage("id", room, "/путь/a.m4a", -1, 100, 1000) }
        assertFailsWith<IllegalArgumentException> { VoiceMessage("id", room, "/путь/a.m4a", 1000, -1, 1000) }
        assertFailsWith<IllegalArgumentException> { VoiceMessage("id", room, "/путь/a.m4a", 1000, 100, -1) }
    }

    @Test
    fun saveWithoutFileRejectsMediaChunksEmpty() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val storage = VoiceMessageStorage(repository)

        val saved = storage.save(
            VoiceMessage("id1", room, "/нет/такого/файла.m4a", 1000, 100, 1000)
        )
        assertNull(saved)
        assertTrue(storage.messages(room).isEmpty())
        assertTrue(repository.mediaChunksOf("id1").isEmpty())
    }

    @Test
    fun voiceSavedInMediaChunksAndRestoredFromThem() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val storage = VoiceMessageStorage(repository)
        val temp = File.createTempFile("spider-test-voice-", ".m4a")
        temp.deleteOnExit()
        temp.writeBytes(byteArrayOf(1, 2, 3, 4, 5))

        val saved = storage.save(
            VoiceMessage("voice-1", room, temp.absolutePath, 1000, 0, System.currentTimeMillis())
        ) ?: error("voice message not saved")

        assertEquals(temp.absolutePath, saved.path)
        assertEquals(5L, saved.sizeBytes)

        val byRoom = storage.messages(room)
        assertEquals(1, byRoom.size)
        val stored = byRoom.single()!!
        assertEquals("voice-1", stored.id)
        assertEquals(1000L, stored.durationMs)

        val chunks = repository.mediaChunksOf("voice-1")
        assertEquals(2, chunks.size) { "аудио-чанк + манифест" }

        // Удалённый локальный файл восстанавливается из media_chunks.
        temp.delete()
        val restored = storage.load("voice-1") ?: error("voice message not loaded")
        assertTrue(File(restored.path).isFile)
        assertEquals(5L, restored.sizeBytes)
    }

    // Повторное сохранение того же голосового не дублирует запись в индексе комнаты.
    @Test
    fun duplicateSaveDoesNotDuplicateRoomIndex() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val storage = VoiceMessageStorage(repository)
        val temp = File.createTempFile("spider-test-voice-dup-", ".m4a")
        temp.deleteOnExit()
        temp.writeBytes(byteArrayOf(9, 9, 9))

        storage.save(VoiceMessage("voice-dup", room, temp.absolutePath, 500, 0, 1_000L))
        storage.save(VoiceMessage("voice-dup", room, temp.absolutePath, 500, 0, 1_000L))

        assertEquals(1, storage.messages(room).size)
    }

    // Испорченный манифест не читается как голосовое — запись из индекса пропускается.
    @Test
    fun corruptedManifestIsSkipped() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val storage = VoiceMessageStorage(repository)
        val temp = File.createTempFile("spider-test-voice-bad-", ".m4a")
        temp.deleteOnExit()
        temp.writeBytes(byteArrayOf(1))

        storage.save(VoiceMessage("voice-bad", room, temp.absolutePath, 500, 0, 1_000L))
        // Портим манифест: магия перестаёт сходиться.
        val manifest = repository.mediaChunksOf("voice-bad").single { it.chunkIndex == 0 }
        repository.saveMediaChunk(manifest.copy(dataBytes = byteArrayOf(0)))

        assertNull(storage.load("voice-bad"))
        assertTrue(storage.messages(room).isEmpty())
    }

    // Файл больше потолка не сохраняется — чанков медиа не появляется.
    @Test
    fun oversizedAudioIsRejected() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val storage = VoiceMessageStorage(repository)
        val big = ByteArray(65 * 1024 * 1024)
        assertNull(
            storage.save(
                VoiceMessage(
                    id = "voice-big",
                    roomIdHex = room,
                    path = "/нет/такого/файла.m4a",
                    durationMs = 1,
                    sizeBytes = big.size.toLong(),
                    timestampMs = 1
                )
            )
        )
    }
}
