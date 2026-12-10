package spider.chat.android.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.CoreError
import spider.chat.domain.CoreGateway
import spider.chat.domain.DomainResult
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.MediaChunkGapPlanner
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.SentChunksBitmap
import java.io.File
import java.security.MessageDigest

// Клиентская половина durable-resume медиа (§Ф5) поверх ЭКСПОРТА ядра: передача,
// прерванная смертью процесса, продолжается с верного чанка, а не слается заново.
// Прогресс отправки живёт в реестре ядра — шлюз-имитация повторяет его контракт
// (export/restore/resume_from_chunk) и сверяет цепь хешей, как приёмная сторона.
class OutgoingDurableResumeDriverTest {

    private val peer = "aa".repeat(32)
    private val transferId = "bb".repeat(32)
    private val mediaId = "cc".repeat(32)

    // Шлюз-имитация реестра прогресса ядра (§Ф5): файловый слой зовётся hex-адресами
    // (контракт клиентского шлюза), прогресс отправки — байтами доменного шлюза;
    // один экземпляр драйвер получает и как файловый шлюз, и как доменный.
    // carryChainFrom моделирует живого приёмника: его сборщик переживает рестарт
    // отправителя и ждёт непрерывную цепь, а реестр отправки умирает с процессом.
    private class CoreLikeGateway(
        private val failAt: Int = -1,
        carryChainFrom: CoreLikeGateway? = null
    ) : CoreFileGateway, CoreGateway by FakeCoreGateway() {
        val registry = mutableMapOf<String, SentChunksBitmap>()
        val expectedPrev = mutableMapOf<String, ByteArray>()

        val sentChunks = mutableListOf<Long>()
        val events = mutableListOf<String>()
        var refuseRestore = false

        init {
            // Цепь живого приёмника (§Ф5): сборщик приёмной стороны переживает
            // рестарт отправителя и ждёт непрерывную цепь хешей.
            carryChainFrom?.expectedPrev?.forEach { (k, v) -> expectedPrev[k] = v }
        }

        override fun sendChunk(
            peerKeyHex: String, transferIdHex: String, index: Long, total: Long,
            blob: ByteArray, chainHash: ByteArray
        ) {
            if (index.toInt() == failAt) throw IllegalStateException("канал оборван")
            // Приёмная сторона сверяет chain_hash каждого ожидаемого чанка (§Ф5).
            val prev = expectedPrev.getOrDefault(transferIdHex, ByteArray(32))
            val expect = MessageDigest.getInstance("SHA-256").digest(prev + blob)
            if (!expect.contentEquals(chainHash)) {
                throw IllegalStateException("цепь хешей порвалась на чанке $index")
            }
            expectedPrev[transferIdHex] = chainHash
            sentChunks.add(index)
            events += "send:$index"
            registry.getOrPut(transferIdHex) { SentChunksBitmap.of(total.toInt())!! }
                .mark(index.toInt())
        }

        override fun takeCompleted(): List<CompletedFile> = emptyList()

        override fun wantChunks(peerKeyHex: String, transferIdHex: String, indices: List<Long>) = Unit

        override fun fileExportSentProgress(peerKey: ByteArray, transferId: ByteArray): ByteArray? =
            registry[RoomOpsCodec.bytesToHex(transferId)]?.encode().also { events += "export" }

        override fun fileRestoreSentProgress(
            peerKey: ByteArray,
            transferId: ByteArray,
            bitmap: ByteArray
        ): DomainResult<Unit> {
            val transferIdHex = RoomOpsCodec.bytesToHex(transferId)
            events += "restore"
            if (refuseRestore) {
                return DomainResult.Error(CoreError.Protocol.BadEnvelope("конфликт объёма передачи"))
            }
            val decoded = when (val r = SentChunksBitmap.decode(bitmap)) {
                is DomainResult.Error -> return r
                is DomainResult.Success -> r.value
            }
            val existing = registry[transferIdHex]
            if (existing == null) {
                registry[transferIdHex] = decoded
            } else {
                for (i in 0 until decoded.total) if (decoded.isSent(i)) existing.mark(i)
            }
            return DomainResult.Success(Unit)
        }

        override fun fileResumeFromChunk(peerKey: ByteArray, transferId: ByteArray): ULong? =
            registry[RoomOpsCodec.bytesToHex(transferId)]?.firstUnsent()?.toULong()
    }

    private fun tempDb(): File {
        val dir = kotlin.io.path.createTempDirectory(prefix = "odr").toFile()
        return File(dir, "odr.db")
    }

    private fun journalIn(dir: File): File =
        OutgoingMediaResumeStore.journalFileIn(File(dir, "files").apply { mkdirs() })

    // Смерть процесса на 3/8 чанках: после «рестарта» уходят только недостающие,
    // файл не слается заново и прогресс продолжается с верного места. Влив в ядро
    // происходит ДО первой отправки нового процесса, цепь хешей непрерывна.
    @Test
    fun resumeAfterProcessDeathContinuesFromRightChunk() {
        val db = tempDb()
        val journal = journalIn(db.parentFile)
        val chunk = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt()
        val data = ByteArray(chunk * 7 + 50) { 0x5a }
        val total = 8

        // Первый «процесс»: регистрация и обрыв на чанке 3.
        val gatewayA = CoreLikeGateway(failAt = 3)
        val repoA = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val storeA = OutgoingMediaResumeStore(journal)
        val driverA = FileTransferDriver(repoA, gatewayA, MediaChunkStoreFactory.inline(repoA), storeA, gatewayA)
        assertTrue(driverA.registerOutgoing(transferId, mediaId, data.size.toLong(), total, peer))
        assertFalse(driverA.sendFile(peer, transferId, data))
        assertEquals(listOf(0L, 1L, 2L), gatewayA.sentChunks)
        assertEquals(3, storeA.resumeFromOf(transferId))
        // Прогресс после каждого ушедшего чанка сохранён наружу из реестра ядра:
        // три чанка — три экспорта (§Ф5), своего набора клиент не считал.
        assertEquals(3, gatewayA.events.count { it == "export" })

        // «Рестарт процесса»: новые драйвер, хранилище и журнал на тех же файлах,
        // реестр ядра пуст — как после настоящей смерти приложения.
        val gatewayB = CoreLikeGateway(failAt = -1, carryChainFrom = gatewayA)
        val repoB = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val storeB = OutgoingMediaResumeStore(journal)
        val driverB = FileTransferDriver(repoB, gatewayB, MediaChunkStoreFactory.inline(repoB), storeB, gatewayB)

        // UI видит возобновление с чанка 4 из 8, а не «начато заново».
        val resume = driverB.outgoingResumes()[transferId]
        assertEquals(3, resume?.resumeFromChunk)
        assertEquals(total, resume?.totalChunks)

        assertTrue(driverB.sendFile(peer, transferId, data))
        assertEquals(listOf(3L, 4L, 5L, 6L, 7L), gatewayB.sentChunks)
        // Влив сохранённого прогресса в ядру — до первой отправки нового процесса.
        assertTrue(
            gatewayB.events.indexOf("restore") < gatewayB.events.indexOfFirst { it.startsWith("send:") },
            "прогресс вливается в реестр ядра до продолжения отправки"
        )
        // Доправлена — запись уходит из журнала возобновления.
        assertTrue(driverB.outgoingResumes().isEmpty())
    }

    // Журнал хранит байты прогресса из экспорта ядра (§Ф5), а не свой набор
    // индексов клиента: поле строки разбирается как переносимый битмап.
    @Test
    fun journalKeepsExportedBitmapNotClientCopy() {
        val db = tempDb()
        val journal = journalIn(db.parentFile)
        val chunk = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt()
        val data = ByteArray(chunk * 3 + 7) { 0x11 }
        val gateway = CoreLikeGateway(failAt = 2)
        val repo = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val store = OutgoingMediaResumeStore(journal)
        val driver = FileTransferDriver(repo, gateway, MediaChunkStoreFactory.inline(repo), store, gateway)
        assertTrue(driver.registerOutgoing(transferId, mediaId, data.size.toLong(), 4, peer))
        assertFalse(driver.sendFile(peer, transferId, data))

        val line = journal.readLines().single { it.startsWith(transferId) }
        val bytes = java.util.Base64.getDecoder().decode(line.split('|')[5])
        val decoded = SentChunksBitmap.decode(bytes)
        assertTrue(decoded is DomainResult.Success)
        assertEquals(setOf(0, 1), store.sentIndicesOf(transferId))
    }

    // Отказ ядра по C7 на вливаемом прогрессе — с причиной в UI (§Ф5): передача
    // при этом продолжается с известного клиенту места, файл не теряется молча.
    @Test
    fun restoreRefusalSurfacedWithReasonButTransferContinues() {
        val db = tempDb()
        val journal = journalIn(db.parentFile)
        val chunk = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt()
        val data = ByteArray(chunk * 3 + 7) { 0x22 }
        val gatewayA = CoreLikeGateway(failAt = 2)
        val repoA = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val storeA = OutgoingMediaResumeStore(journal)
        val driverA = FileTransferDriver(repoA, gatewayA, MediaChunkStoreFactory.inline(repoA), storeA, gatewayA)
        assertTrue(driverA.registerOutgoing(transferId, mediaId, data.size.toLong(), 4, peer))
        assertFalse(driverA.sendFile(peer, transferId, data))

        // Рестарт: ядро отвергает влитый прогресс (конфликт объёма по C7).
        val gatewayB = CoreLikeGateway(failAt = -1, carryChainFrom = gatewayA).apply { refuseRestore = true }
        val repoB = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val storeB = OutgoingMediaResumeStore(journal)
        val driverB = FileTransferDriver(repoB, gatewayB, MediaChunkStoreFactory.inline(repoB), storeB, gatewayB)

        // Несмотря на отказ влива, передача доходит до конца с известного места.
        assertTrue(driverB.sendFile(peer, transferId, data))
        assertEquals(listOf(2L, 3L), gatewayB.sentChunks)
        // Отказ влива виден UI с причиной (§Ф5), а не молчаливый старт с нуля.
        assertNotNull(driverB.outgoingResumeRefusals()[transferId])
        assertTrue(driverB.outgoingResumeRefusals()[transferId]!!.contains("конфликт объёма"))
    }

    // Номер чанка продолжения приходит из ядра (§Ф5): после влива сохранённого
    // прогресса resume_from_chunk согласен с журналом клиента.
    @Test
    fun resumeFromChunkComesFromCore() {
        val db = tempDb()
        val journal = journalIn(db.parentFile)
        val chunk = MediaChunkGapPlanner.DEFAULT_CHUNK_SIZE.toInt()
        val data = ByteArray(chunk * 3 + 7) { 0x33 }
        val gatewayA = CoreLikeGateway(failAt = 2)
        val repoA = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val storeA = OutgoingMediaResumeStore(journal)
        val driverA = FileTransferDriver(repoA, gatewayA, MediaChunkStoreFactory.inline(repoA), storeA, gatewayA)
        assertTrue(driverA.registerOutgoing(transferId, mediaId, data.size.toLong(), 4, peer))
        assertFalse(driverA.sendFile(peer, transferId, data))

        // Ядро после рестарта знает прогресс только после влива клиентом.
        val gatewayB = CoreLikeGateway(failAt = -1, carryChainFrom = gatewayA)
        assertEquals(null, gatewayB.fileResumeFromChunk(RoomOpsCodec.hexToBytes(peer), RoomOpsCodec.hexToBytes(transferId)))
        val repoB = StorageFactory.durable(JdbcSqliteDriver("jdbc:sqlite:${db.absolutePath}"))
        val storeB = OutgoingMediaResumeStore(journal)
        val driverB = FileTransferDriver(repoB, gatewayB, MediaChunkStoreFactory.inline(repoB), storeB, gatewayB)
        assertTrue(driverB.sendFile(peer, transferId, data))
        // После влива и продолжения ядро называет согласованную точку: все чанки ушли.
        assertEquals(4UL, gatewayB.fileResumeFromChunk(RoomOpsCodec.hexToBytes(peer), RoomOpsCodec.hexToBytes(transferId)))
    }
}
