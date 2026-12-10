package spider.chat.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Конкурентный доступ на ANDROID-драйвере (AndroidSqliteDriver поверх android.database.sqlite,
// под Robolectric, JUnit4/vintage): та же доказательная база, что на JVM — читатели при
// активном писателе, два открывателя одного файла, дедуп C1 под гонкой.
@RunWith(RobolectricTestRunner::class)
class SqliteConcurrencyAndroidTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val roomId = "37".repeat(32)

    private fun envelope(author: String, seq: Long, payload: Byte) = StoredEnvelope(
        authorKeyHex = author, seq = seq, version = 1, typeCode = 0x01, roomIdHex = roomId,
        prevHashHex = "00".repeat(32), timestampMs = 4000 + seq, payloadBytes = byteArrayOf(payload),
        signatureHex = "ab".repeat(64), rawBytes = byteArrayOf(0x01, payload, seq.toByte())
    )

    private fun openRepo(name: String) =
        SqliteStorageRepository(androidSqlDriver(RuntimeEnvironment.getApplication(), name)).apply {
            assertTrue(open() is DomainResult.Success)
        }

    @Test
    fun `android-драйвер — писатели и читатели на одной БД, дедуп C1 под гонкой`() {
        val dbName = "conc-android.db"
        openRepo(dbName)

        val writers = 4
        val perWriter = 25
        val errors = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(writers + 2)
        val start = CountDownLatch(1)
        val shared = envelope("ee".repeat(32), 1, 0xEE.toByte())

        val tasks = (0 until writers).map { w ->
            pool.submit<Unit> {
                start.await()
                val repo = openRepo(dbName)
                try {
                    val author = "%02x".format(w).repeat(32)
                    for (seq in 1L..perWriter.toLong()) repo.appendEnvelope(envelope(author, seq, w.toByte()))
                    repo.appendEnvelope(shared)
                } catch (e: Exception) {
                    errors.incrementAndGet()
                    println("writer error: $e")
                }
            }
        }
        val readers = (0 until 2).map {
            pool.submit<Unit> {
                start.await()
                val repo = openRepo(dbName)
                try {
                    repeat(30) {
                        repo.envelopesOfRoom(roomId)
                        repo.lastSeqOf("ee".repeat(32))
                    }
                } catch (e: Exception) {
                    errors.incrementAndGet()
                    println("reader error: $e")
                }
            }
        }
        start.countDown()
        tasks.forEach { it.get(90, TimeUnit.SECONDS) }
        readers.forEach { it.get(90, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals("ошибки при конкурентном доступе на android-драйвере", 0, errors.get())
        val repo = openRepo(dbName)
        assertEquals(writers * perWriter + 1, repo.envelopesOfRoom(roomId).size)
        val sharedRead = repo.envelope("ee".repeat(32), 1)
        assertNotNull(sharedRead)
        assertTrue(sharedRead!!.rawBytes.contentEquals(shared.rawBytes))
    }

    @Test
    fun `android-драйвер — два открывателя одного файла, без молчаливой порчи`() {
        val dbName = "two-android.db"
        val repoA = openRepo(dbName)
        val repoB = openRepo(dbName)

        val errors = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val jobs = listOf(
            pool.submit<Unit> {
                start.await()
                try { for (i in 1L..15L) repoA.appendEnvelope(envelope("aa".repeat(32), i, 0x0A)) }
                catch (e: Exception) { errors.incrementAndGet(); println("A: $e") }
            },
            pool.submit<Unit> {
                start.await()
                try { for (i in 1L..15L) repoB.appendEnvelope(envelope("bb".repeat(32), i, 0x0B)) }
                catch (e: Exception) { errors.incrementAndGet(); println("B: $e") }
            }
        )
        start.countDown()
        jobs.forEach { it.get(90, TimeUnit.SECONDS) }
        pool.shutdown()

        val repo = openRepo(dbName)
        val all = repo.envelopesOfRoom(roomId)
        val aCount = all.count { it.authorKeyHex == "aa".repeat(32) }
        val bCount = all.count { it.authorKeyHex == "bb".repeat(32) }
        assertTrue("серия A потеряна молча", aCount == 15 || errors.get() > 0)
        assertTrue("серия B потеряна молча", bCount == 15 || errors.get() > 0)
        assertEquals(aCount + bCount, all.size)
    }
}
