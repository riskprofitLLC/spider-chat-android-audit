package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.CompletedFile
import spider.chat.android.data.CoreFileGateway
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeTransportRepository
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.MediaChunkGapPlanner
import spider.chat.domain.MediaStatus
import spider.chat.domain.MediaTransferLimits

// Реальная отправка вложения через контроллер (§Ф5): байты уходят чанками в
// файловый слой ядра, отказ политики и отсутствие пира названы причиной.
class RoomControllerFileTransferTest {

    private val room = "11".repeat(32)
    private val peer = "aa".repeat(32)

    // Шлюз с завершённой сборкой на стороне ядра: имитация принятого файла,
    // который ядро отдаёт через fileTakeCompleted.
    private class CompletedFileGateway(val payload: ByteArray) : CoreFileGateway {
        override fun sendChunk(
            peerKeyHex: String,
            transferIdHex: String,
            index: Long,
            total: Long,
            blob: ByteArray,
            chainHash: ByteArray
        ) = Unit

        override fun takeCompleted(): List<CompletedFile> =
            listOf(CompletedFile("bb".repeat(32), payload, "00".repeat(32)))

        override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) = Unit
    }

    private class FakeFileGateway : CoreFileGateway {
        val sentChunks = mutableListOf<Triple<Long, Long, ByteArray>>()
        override fun sendChunk(
            peerKeyHex: String,
            transferIdHex: String,
            index: Long,
            total: Long,
            blob: ByteArray,
            chainHash: ByteArray
        ) {
            sentChunks.add(Triple(index, total, blob))
        }

        override fun takeCompleted(): List<CompletedFile> = emptyList()
        override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) = Unit
    }

    private fun repo() = InMemoryStorageRepository().also { it.open() }

    private fun controller(
        repository: InMemoryStorageRepository,
        fileGateway: CoreFileGateway?
    ) = RoomController(
        repository,
        FakeTransportRepository(),
        null,
        { _, _ -> },
        fileGateway = fileGateway
    )

    // Байты файла уходят чанками (§Ф5): все индексы и полный объём через ядро.
    @Test
    fun attachmentBytesGoThroughCoreAsChunks() {
        val gateway = FakeFileGateway()
        val repository = repo()
        val controller = controller(repository, gateway)
        val data = ByteArray(MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt() * 2 + 7) { 0x5a }

        val outcome = controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "отчёт.pdf",
            sizeBytes = data.size.toLong(),
            contentSha256Hex = null,
            data = data,
            peerKeyHex = peer
        )

        assertTrue(outcome is AttachmentOutcome.Sent, "байты ушли чанками: $outcome")
        assertEquals(3, gateway.sentChunks.size)
        assertEquals(3L, gateway.sentChunks.first().second)
        // Содержимое чанков склеивается в исходный файл.
        val reassembled =
            gateway.sentChunks.sortedBy { it.first }.flatMap { it.third.toList() }.toByteArray()
        assertArrayEquals(data, reassembled)

        // Запись передачи создана с media_id и заявленным объёмом (§Ф5).
        val transferId = (outcome as AttachmentOutcome.Sent).transferIdHex
        val record = controller.fileDriver.progressOf(transferId)
        assertNotNull(record)
        assertEquals(3, record!!.totalChunks)
        assertEquals(MediaStatus.RECEIVED, record.status)
    }

    // Конверт вложения тоже уходит (§Ф5): media_ref в лог комнаты.
    @Test
    fun attachmentEnvelopeIsSubmittedAlongsideBytes() {
        val repository = repo()
        val controller = controller(repository, FakeFileGateway())
        controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "файл.txt",
            sizeBytes = 10L,
            contentSha256Hex = null,
            data = ByteArray(10),
            peerKeyHex = peer
        )
        val types =
            repository.envelopesOfRoom(room).count { it.typeCode == EnvelopeType.MEDIA_REF.code }
        assertEquals(1, types)
    }

    // Без пира на проводе байты не уходят (§Ф5): исход честно говорит «только конверт».
    @Test
    fun withoutPeerBytesStayBehindWithReason() {
        val gateway = FakeFileGateway()
        val controller = controller(repo(), gateway)

        val outcome = controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "файл.txt",
            sizeBytes = 10L,
            contentSha256Hex = null,
            data = ByteArray(10),
            peerKeyHex = null
        )

        assertTrue(outcome is AttachmentOutcome.EnvelopeOnly, "$outcome")
        assertTrue(gateway.sentChunks.isEmpty(), "чанки без пира не уходят")
    }

    // Файловый слой ядра не подключён (§Ф5): отказ назван протокольным.
    @Test
    fun withoutFileGatewayOutcomeIsProtocolRefusal() {
        val controller = controller(repo(), null)
        val outcome = controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "файл.txt",
            sizeBytes = 10L,
            contentSha256Hex = null,
            data = ByteArray(10),
            peerKeyHex = peer
        )
        assertTrue(outcome is AttachmentOutcome.EnvelopeOnly, "$outcome")
        assertEquals(
            spider.chat.domain.TransferInterrupt.PROTOCOL,
            (outcome as AttachmentOutcome.EnvelopeOnly).reason
        )
    }

    // Предел размера (§Ф5): отказ до отправки с причиной из перечисления домена.
    @Test
    fun oversizedFileIsRefusedWithDomainReason() {
        val gateway = FakeFileGateway()
        val controller = controller(repo(), gateway)

        val outcome = controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "большой.bin",
            sizeBytes = MediaTransferLimits.MAX_FILE_BYTES + 1,
            contentSha256Hex = null,
            data = ByteArray(1),
            peerKeyHex = peer
        )

        assertTrue(outcome is AttachmentOutcome.Refused, "$outcome")
        assertTrue(
            (outcome as AttachmentOutcome.Refused).reasonText.startsWith("файл больше предела"),
            outcome.reasonText
        )
        assertTrue(gateway.sentChunks.isEmpty(), "отказ выдан до отправки байтов")
    }

    // Пустое имя — отказ, а не молчаливая посылка (§Ф5).
    @Test
    fun blankNameIsRefused() {
        val controller = controller(repo(), FakeFileGateway())
        val outcome = controller.sendAttachmentBytes(
            roomIdHex = room,
            fileName = "  ",
            sizeBytes = 10L,
            contentSha256Hex = null,
            data = ByteArray(10),
            peerKeyHex = peer
        )
        assertTrue(outcome is AttachmentOutcome.Refused, "$outcome")
    }

    // Принятый файл забирается из ядра (§Ф5): байты складываются через шов, запись
    // передачи становится терминальной — получатель действительно имеет содержимое.
    @Test
    fun completedFileFromCoreIsDrainedIntoStore() {
        val payload = "содержимое файла".toByteArray()
        val controller = controller(repo(), CompletedFileGateway(payload))

        val drained = controller.drainCompletedFiles()

        assertEquals(listOf("bb".repeat(32)), drained)
        val record = controller.fileDriver.progressOf("bb".repeat(32))
        assertEquals(MediaStatus.RECEIVED, record?.status)
    }
}
