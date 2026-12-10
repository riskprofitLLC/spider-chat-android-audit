package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.DomainResult
import spider.chat.domain.SentChunksBitmap
import java.io.File

// Durable-журнал прогресса исходящих передач (§Ф5): прогресс — байты битмапа из
// реестра ядра, возобновление после смерти процесса продолжается с верного чанка,
// повреждение — отказ с причиной.
class OutgoingMediaResumeStoreTest {

    private val transferId = "bb".repeat(32)
    private val mediaId = "cc".repeat(32)
    private val peer = "aa".repeat(32)

    private fun journal(): File {
        val dir = kotlin.io.path.createTempDirectory(prefix = "omrs").toFile()
        return File(dir, OutgoingMediaResumeStore.JOURNAL_NAME)
    }

    // Байты прогресса из «реестра ядра»: битмап с отметками sent из total.
    private fun exportedBytes(total: Int, sent: Set<Int>): ByteArray {
        val bm = SentChunksBitmap.of(total)!!
        sent.forEach { bm.mark(it) }
        return bm.encode()
    }

    // Прогресс переживает «смерть процесса»: новый экземпляр на том же файле
    // помнит ушедшие чанки и называет первую точку возобновления.
    @Test
    fun progressSurvivesProcessDeath() {
        val file = journal()
        val first = OutgoingMediaResumeStore(file)
        assertTrue(first.open(transferId, peer, mediaId, 8, 8000) is DomainResult.Success)
        assertTrue(
            first.recordExported(transferId, exportedBytes(8, setOf(0, 1, 2))) is DomainResult.Success
        )

        val restarted = OutgoingMediaResumeStore(file)
        val entry = restarted.entryOf(transferId)
        assertEquals(setOf(0, 1, 2), entry?.sentIndices)
        assertEquals(3, restarted.resumeFromOf(transferId))
        assertTrue(entry?.isIncomplete == true)
    }

    // Сохранённые байты отдаются наружу для влива в ядро (§Ф5): round-trip
    // журнал -> ядро сохраняет набор ушедших чанков.
    @Test
    fun savedBytesRoundTripForRestore() {
        val store = OutgoingMediaResumeStore(journal())
        store.open(transferId, peer, mediaId, 8, 8000)
        store.recordExported(transferId, exportedBytes(8, setOf(0, 1, 2)))
        val bytes = store.bitmapBytesOf(transferId)!!
        val decoded = SentChunksBitmap.decode(bytes)
        assertTrue(decoded is DomainResult.Success)
        val bm = (decoded as DomainResult.Success).value
        assertEquals(setOf(0, 1, 2), (0 until bm.total).filter { bm.isSent(it) }.toSet())
    }

    // Завершённая передача убирается из журнала: возобновлять нечего.
    @Test
    fun completedTransferLeavesJournal() {
        val store = OutgoingMediaResumeStore(journal())
        store.open(transferId, peer, mediaId, 2, 100)
        store.recordExported(transferId, exportedBytes(2, setOf(0)))
        store.recordExported(transferId, exportedBytes(2, setOf(0, 1)))
        assertTrue(store.entryOf(transferId)?.isIncomplete == false)
        store.close(transferId)
        assertNull(store.entryOf(transferId))
    }

    // Конфликт объёма при открытии — отказ с причиной: тот же transfer_id с другим
    // totalChunks это другая передача, молчаливо перезаписать её нельзя.
    @Test
    fun totalConflictRefusedWithReason() {
        val store = OutgoingMediaResumeStore(journal())
        store.open(transferId, peer, mediaId, 8, 8000)
        val r = store.open(transferId, peer, mediaId, 4, 4000)
        assertTrue(r is DomainResult.Error)
        assertTrue((r as DomainResult.Error).error.message!!.contains("конфликт объёма"))
    }

    // Экспорт ядра с другим объёмом — отказ с причиной (§Ф5): журнал и реестр
    // ядра не могут молча разойтись в числе чанков передачи.
    @Test
    fun exportedTotalConflictRefused() {
        val store = OutgoingMediaResumeStore(journal())
        store.open(transferId, peer, mediaId, 8, 8000)
        val r = store.recordExported(transferId, exportedBytes(4, setOf(0)))
        assertTrue(r is DomainResult.Error)
        assertTrue((r as DomainResult.Error).error.message!!.contains("конфликт объёма"))
    }

    // Неизвестная передача — отказ с причиной, а не молчаливое создание записи.
    @Test
    fun unknownTransferRefused() {
        val store = OutgoingMediaResumeStore(journal())
        val r = store.recordExported("dd".repeat(32), exportedBytes(4, setOf(0)))
        assertTrue(r is DomainResult.Error)
    }

    // Битая строка журнала не молчит: запись пропущена, причина counted.
    @Test
    fun corruptLineCountedNotSilent() {
        val file = journal()
        file.writeText("битая-строка-без-полей\n")
        val store = OutgoingMediaResumeStore(file)
        assertEquals(1, store.corruptLines)
        assertNull(store.entryOf(transferId))
    }

    // Бит base64 вместо байтов прогресса — повреждение с причиной по transfer_id:
    // UI называет её вместо молчаливого старта файла с нуля.
    @Test
    fun badProgressBytesCountedWithReason() {
        val file = journal()
        file.writeText("$transferId|$peer|$mediaId|4|400|%%%не-base64%%%\n")
        val store = OutgoingMediaResumeStore(file)
        assertEquals(1, store.corruptLines)
        assertNull(store.entryOf(transferId))
        assertTrue(store.corruptionReasons().containsKey(transferId))
    }

    // Старый формат журнала (список индексов) переводится в битмап (§Ф5):
    // прогресс пользователя не теряется из-за смены представления.
    @Test
    fun legacyIndexListMigratedToBitmap() {
        val file = journal()
        file.writeText("$transferId|$peer|$mediaId|4|400|0,1,2\n")
        val store = OutgoingMediaResumeStore(file)
        assertEquals(setOf(0, 1, 2), store.sentIndicesOf(transferId))
        assertEquals(3, store.resumeFromOf(transferId))
        assertEquals(0, store.corruptLines)
    }

    // Рассогласование в старом формате — повреждение, а не частичный прогресс.
    @Test
    fun legacyIndexMismatchIsCorruption() {
        val file = journal()
        file.writeText("$transferId|$peer|$mediaId|4|400|0,1,x\n")
        val store = OutgoingMediaResumeStore(file)
        assertEquals(1, store.corruptLines)
        assertNull(store.entryOf(transferId))
    }

    // Нулевой объём при открытии — отказ: возобновлять нечего и слать нечего.
    @Test
    fun zeroTotalRefused() {
        val store = OutgoingMediaResumeStore(journal())
        val r = store.open(transferId, peer, mediaId, 0, 0)
        assertTrue(r is DomainResult.Error)
    }
}
