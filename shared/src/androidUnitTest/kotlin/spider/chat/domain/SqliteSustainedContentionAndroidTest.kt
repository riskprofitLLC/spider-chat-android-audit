package spider.chat.domain

import org.junit.Assert.assertEquals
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

// Sustained contention на ANDROID-драйвере (Robolectric): много писателей/читателей в длинном
// окне — без SQLITE_BUSY наружу, без потерь, без дедлока (меньший масштаб под эмуляцию).
@RunWith(RobolectricTestRunner::class)
class SqliteSustainedContentionAndroidTest {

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
    fun `android-драйвер — sustained contention без SQLITE_BUSY, потерь и дедлока`() {
        val dbName = "sustained-android.db"
        openRepo(dbName)

        val writers = 4
        val perWriter = 25
        val busyErrors = AtomicInteger(0)
        val otherErrors = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(writers + 2)
        val start = CountDownLatch(1)
        val done = CountDownLatch(writers)

        val tasks = (0 until writers).map { w ->
            pool.submit {
                start.await()
                val repo = openRepo(dbName)
                try {
                    val author = "%02x".format(w).repeat(32)
                    for (seq in 1L..perWriter.toLong()) repo.appendEnvelope(envelope(author, seq, w.toByte()))
                } catch (e: Exception) {
                    if (e.message?.contains("SQLITE_BUSY") == true || e.cause?.message?.contains("SQLITE_BUSY") == true) {
                        busyErrors.incrementAndGet()
                    } else otherErrors.incrementAndGet()
                    println("writer error: $e")
                } finally { done.countDown() }
            }
        }
        val readers = (0 until 2).map {
            pool.submit {
                start.await()
                val repo = openRepo(dbName)
                try {
                    while (done.count > 0) {
                        repo.envelopesOfRoom(roomId)
                        Thread.sleep(10)
                    }
                } catch (e: Exception) {
                    if (e.message?.contains("SQLITE_BUSY") == true || e.cause?.message?.contains("SQLITE_BUSY") == true) {
                        busyErrors.incrementAndGet()
                    } else otherErrors.incrementAndGet()
                    println("reader error: $e")
                }
            }
        }
        start.countDown()
        assertTrue("дедлок: сценарий не завершился за 180 с", done.await(180, TimeUnit.SECONDS))
        tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        readers.forEach { it.get(10, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals("наружу ушёл SQLITE_BUSY", 0, busyErrors.get())
        assertEquals("прочие ошибки", 0, otherErrors.get())
        assertEquals(writers * perWriter, openRepo(dbName).envelopesOfRoom(roomId).size)
    }
}
