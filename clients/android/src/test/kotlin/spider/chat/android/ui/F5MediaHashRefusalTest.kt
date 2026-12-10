package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.AttachmentHasher
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.domain.DomainResult
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.MediaRefOp
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.SendStatus
import spider.chat.ui.RecordedVoice
import java.io.File
import java.security.MessageDigest

// F5 аудита клиентов: медиа-ссылка с нечитаемым содержимым давала finalHashHex=null,
// а кодек домена молча подставлял 32 нулевых байта — получатель никогда не собирал
// файл, отправитель считал сообщение отправленным. Контракт вызывающего восстановлен:
// отказ с причиной ДО кодирования, либо настоящий хеш отправляемого содержимого.
class F5MediaHashRefusalTest {

    private val room = "22".repeat(32)

    // --- 1. Голосовое с нечитаемым файлом: честный отказ, а не нулевой хеш ---

    @Test
    fun voiceWithUnreadableFileIsRefusedWithReasonAndNothingIsQueued() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repository, tempJournal())
        val controller = RoomController(storage, logDebug = { _, _ -> })
        val audio = tempAudio(bytes = ByteArray(2048) { 0x0A }, readable = false)
        try {
            val status = controller.sendVoiceMessage(
                room,
                RecordedVoice(audio.absolutePath, 3_000L, 2048L, 16_000)
            )
            assertTrue(status is SendStatus.Failed, "нечитаемое голосовое не уходит: $status")
            val reason = (status as SendStatus.Failed).message
            assertTrue(reason.contains("недоступен"), "причина называет проблему: $reason")

            // Конверт не создан и локальная запись голосового не оставлена —
            // отказ выдан до сохранения и до кодирования.
            assertEquals(0, repository.envelopesOfRoom(room).size, "конверт MEDIA_REF не уходит")
            assertTrue(controller.voiceMessages(room).isEmpty(), "осиротевшей записи нет")
        } finally {
            audio.setReadable(true)
        }
    }

    @Test
    fun voiceWithReadableFileCarriesRealContentHash() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repository, tempJournal())
        val controller = RoomController(storage, logDebug = { _, _ -> })
        val bytes = ByteArray(4096) { 0x0B }
        val audio = tempAudio(bytes = bytes)
        try {
            val status = controller.sendVoiceMessage(
                room,
                RecordedVoice(audio.absolutePath, 3_000L, bytes.size.toLong(), 16_000)
            )
            assertTrue(status is SendStatus.Queued, "читаемое голосовое уходит: $status")
            val op = mediaRefOf(repository)
            assertEquals(
                AttachmentHasher.sha256Hex(audio),
                op.finalHashHex,
                "final_hash — настоящий SHA-256 содержимого записи"
            )
        } finally {
            audio.delete()
        }
    }

    // --- 2. Реальная отправка байтов: хеш считается от отправляемого содержимого ---

    @Test
    fun attachmentBytesWithoutPickerHashStillCarryRealHash() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val controller = RoomController(repository, logDebug = { _, _ -> })
        val data = ByteArray(1024) { 0x5a }

        // Пикер не прочитал поток (hash == null) — хеш считается от байтов,
        // которые реально уходят чанками.
        controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "отчёт.pdf",
            sizeBytes = data.size.toLong(),
            contentSha256Hex = null,
            data = data,
            peerKeyHex = null
        )
        assertEquals(
            MediaRefSendPolicy.sha256Hex(data),
            mediaRefOf(repository).finalHashHex,
            "хеш считается от отправляемого содержимого"
        )
    }

    @Test
    fun attachmentBytesWithMismatchedDeclaredHashAreRefused() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val controller = RoomController(repository, logDebug = { _, _ -> })
        val data = ByteArray(512) { 0x11 }

        val outcome = controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "файл.bin",
            sizeBytes = data.size.toLong(),
            contentSha256Hex = "ab".repeat(32),
            data = data,
            peerKeyHex = null
        )
        assertTrue(outcome is AttachmentOutcome.Refused, "расхождение хеша — отказ: $outcome")
        assertTrue(
            (outcome as AttachmentOutcome.Refused).reasonText.contains("хеш"),
            outcome.reasonText
        )
        assertEquals(0, repository.envelopesOfRoom(room).size, "конверт с ложным хешем не уходит")
    }

    // --- 3. Вложение без содержимого: отказ вместо нулевого хеша ---

    @Test
    fun attachmentWithoutContentHashIsRefusedForNonEmptyFile() {
        val repository = InMemoryStorageRepository().also { it.open() }
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = controller.sendAttachment(room, "отчёт.pdf", 1234L)

        assertTrue(result is SendStatus.Failed, "без хеша содержимого вложение не уходит: $result")
        assertTrue(
            (result as SendStatus.Failed).message.contains("хеш"),
            result.message
        )
        assertEquals(0, repository.envelopesOfRoom(room).size)
    }

    @Test
    fun emptyFileAttachmentKeepsNoHashContract() {
        // Пустой файл чанков не даёт — сверять нечего, хеш не нужен (прежний контракт).
        val repository = InMemoryStorageRepository().also { it.open() }
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = controller.sendAttachment(room, "пусто.bin", 0L)

        assertTrue(result is SendStatus.Queued)
        assertNull(mediaRefOf(repository).finalHashHex)
    }

    // --- 4. Политика как чистая функция: каждая ветка причины ---

    @Test
    fun hashRefusalCoversEveryBranch() {
        assertNull(MediaRefSendPolicy.hashRefusal("ab".repeat(32), 10L), "корректный хеш проходит")
        assertNull(
            MediaRefSendPolicy.hashRefusal("AB".repeat(32), 10L),
            "hex в верхнем регистре — тот же хеш"
        )
        assertNotNull(
            MediaRefSendPolicy.hashRefusal(null, 10L),
            "непустой файл без хеша — отказ"
        )
        assertNull(
            MediaRefSendPolicy.hashRefusal(null, 0L),
            "пустой файл без хеша допустим"
        )
        assertNotNull(
            MediaRefSendPolicy.hashRefusal("ab".repeat(31), 10L),
            "хеш неверной длины — отказ"
        )
        assertNotNull(
            MediaRefSendPolicy.hashRefusal("zz".repeat(32), 10L),
            "не-hex хеш — отказ"
        )
    }

    @Test
    fun sha256OfBytesMatchesDigest() {
        val data = ByteArray(2048) { it.toByte() }
        val expected =
            RoomOpsCodec.bytesToHex(MessageDigest.getInstance("SHA-256").digest(data))
        assertEquals(expected, MediaRefSendPolicy.sha256Hex(data))
    }

    @Test
    fun mismatchIsOnlyReportedForDifferentHashes() {
         assertNull(MediaRefSendPolicy.mismatchRefusal(null, "ab".repeat(32)))
         assertFalse(
             MediaRefSendPolicy.mismatchRefusal("AB".repeat(32), "ab".repeat(32)) != null,
             "регистр hex не считается расхождением"
         )
         assertNotNull(
             MediaRefSendPolicy.mismatchRefusal("cd".repeat(32), "ab".repeat(32)),
             "разное содержимое — расхождение"
         )
     }

     private fun mediaRefOf(repository: InMemoryStorageRepository): MediaRefOp {
         val payloads =
             repository.envelopesOfRoom(room).filter { it.typeCode == EnvelopeType.MEDIA_REF.code }
         assertEquals(1, payloads.size)
         val decoded =
             RoomOpsCodec.decodeMediaRef(payloads.single().payloadBytes)
         assertTrue(decoded is DomainResult.Success)
         return (decoded as DomainResult.Success).value as MediaRefOp
     }

     private fun tempJournal(): File =
         File.createTempFile("f5-outbox", ".tsv").also { it.deleteOnExit() }

     private fun tempAudio(bytes: ByteArray, readable: Boolean = true): File =
         File.createTempFile("f5-voice", ".m4a").also {
             it.writeBytes(bytes)
             it.setReadable(readable)
             it.deleteOnExit()
         }
}