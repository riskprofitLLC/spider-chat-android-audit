package spider.chat.android.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreEvent
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeAppend
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.IdentityRecord
import spider.chat.domain.MediaChunkRecord
import spider.chat.domain.OutboxDrainer
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.RoomRecord
import spider.chat.domain.SealedStorageRepository
import spider.chat.domain.SfBlobRecord
import spider.chat.domain.StorageRepository
import spider.chat.domain.StorageSchema
import spider.chat.domain.StorageUnlock
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.TransportRepository
import spider.chat.domain.fileExists
import spider.chat.domain.readFileBytes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// C6.3 option C на стороне Android-клиента: шов StorageFactory.default теперь строит
// ЗАПЕЧАТАННОЕ хранилище через platformSealedStorageFactory (здесь — тот же
// SealedStorageRepository поверх JDBC-драйвера, как в androidMain actual, но на хосте),
// а PIN-UX (создание/разблокировка/смена/wipe) — через PinController.
// Доказательства: свежий профиль создаёт запечатанное хранилище; lock/unlock round-trip;
// данные до lock читаются после unlock; wipe затирает образ И sidecar; семантика
// outbox/DurableSfBlobJournal от переключения не изменилась.
//
// ВАЖНО для тестов: на одном файле живёт ровно ОДИН экземпляр SealedStorageRepository
// за фазу (как в приложении — один стек процесса); после lock() можно открыть новый.
class SealedStorageSeamTest {

    @TempDir
    lateinit var tempDir: File

    private val dbPath get() = File(tempDir, "spider-chat.db").absolutePath
    private val mediaDir get() = File(tempDir, "files").absolutePath
    private val room = "11".repeat(32)
    private val author = ByteArray(32) { 0x22 }
    private val authorHex = RoomOpsCodec.bytesToHex(author)
    private val holderHex = "aa".repeat(32)
    private val sender = ByteArray(32) { 0x55 }
    private val senderHex = RoomOpsCodec.bytesToHex(sender)

    // Тот же контракт, что у platformSealedStorageFactory androidMain: create() по имени
    // БД -> SealedStorageRepository поверх драйвера расшифрованного образа.
    private fun sealedFactory(gateway: FakeCoreGateway) =
        spider.chat.domain.StorageFactory { name ->
            SealedStorageRepository(
                File(tempDir, name).absolutePath,
                driverFactory = { plainPath -> JdbcSqliteDriver("jdbc:sqlite:$plainPath") },
                gateway,
                mediaDir = mediaDir
            ).apply {
                when (val result = open()) {
                    is DomainResult.Success -> Unit
                    is DomainResult.Error -> throw IllegalStateException("open: ${result.error}")
                }
            }
        }

    private fun pinController(gateway: FakeCoreGateway = FakeCoreGateway()) =
        PinController(sealedFactory(gateway).create("spider-chat.db"), gateway, dbPath)

    private fun envelopeRaw(seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = 0x01,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = author,
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 1000L,
            payload = "text $seq".toByteArray(),
            signature = ByteArray(64)
        )
    )

    private fun storedEnvelope(seq: Long) = StoredEnvelope(
        authorKeyHex = authorHex,
        seq = seq,
        version = Envelope.VERSION,
        typeCode = 0x01,
        roomIdHex = room,
        prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
        timestampMs = 1000L,
        payloadBytes = "text $seq".toByteArray(),
        signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
        rawBytes = envelopeRaw(seq)
    )

    private fun seed(repo: StorageRepository) {
        repo.saveIdentity(IdentityRecord(authorHex, "abandon ".repeat(23) + "art", 1000))
        repo.saveRoom(RoomRecord(room, 1000, """{"name":"Тест"}"""))
        assertTrue(repo.appendEnvelope(storedEnvelope(0)) is EnvelopeAppend.Appended)
    }

    private fun blob(createdAtMs: Long): ByteArray {
        val header = ByteArray(StoreForwardPolicy.HEADER_LEN)
        header[0] = StoreForwardPolicy.SF_BLOB_VERSION.toByte()
        ByteArray(32) { 0x77 }.copyInto(header, 1)
        fun put64(at: Int, v: Long) = (0..7).forEach { header[at + it] = (v shr (8 * it)).toByte() }
        fun put16(at: Int, v: Int) {
            header[at] = (v and 0xFF).toByte()
            header[at + 1] = ((v shr 8) and 0xFF).toByte()
        }
        put64(33, createdAtMs)
        put64(41, StoreForwardPolicy.DEFAULT_SF_TTL_MS)
        put64(49, 1)
        put16(57, 0)
        put64(59, 42)
        header[67] = 8
        return header + ByteArray(8) { 0x01 }
    }

    // 1. Свежий профиль: файла нет -> PinController в режиме создания; первый PIN
    // создаёт ЗАПЕЧАТАННОЕ хранилище (magic на месте), оно сразу открыто.
    @Test
    fun freshProfileCreatesSealedStorageOnFirstPin() {
        val gateway = FakeCoreGateway()
        val controller = pinController(gateway)
        assertEquals(PinController.PinState.NeedsCreation, controller.state)
        assertFalse(fileExists(dbPath))

        assertEquals(PinController.PinResult.Created, controller.createPin("4821", "4821"))
        assertEquals(PinController.PinState.Unlocked, controller.state)
        val bytes = readFileBytes(dbPath)!!
        assertTrue(
            bytes.copyOfRange(0, StorageSchema.SEALED_MAGIC.length).decodeToString() ==
                StorageSchema.SEALED_MAGIC,
            "файл запечатан: magic заголовка на месте"
        )
        assertTrue(bytes.size > StorageSchema.SEALED_HEADER_SIZE)
    }

    // 2+3. lock/unlock round-trip: данные, записанные до lock, читаются после повторного
    // open+unlock; неверный PIN — отдельный исход WrongPin, хранилище остаётся запертым;
    // plain-temp затёрт после lock, в файле образа данные не видны в открытом виде.
    @Test
    fun lockUnlockRoundTripPreservesData() {
        val gateway = FakeCoreGateway()
        val controller = pinController(gateway)
        assertEquals(PinController.PinResult.Created, controller.createPin("4821", "4821"))
        val first = controller.repository
        seed(first)
        first.saveMediaChunk(MediaChunkRecord("m1", 0, byteArrayOf(1, 2, 3), 1000, null, 3, null))
        first.lock()
        assertTrue(first.locked)
        assertFalse(fileExists("$dbPath.plain"), "plain-temp затёрт после lock")
        val sealedBytes = readFileBytes(dbPath)!!
        assertFalse(String(sealedBytes, Charsets.ISO_8859_1).contains("abandon"))

        // Новый «процесс» поверх того же файла: заперто, чтение невозможно.
        val second = sealedFactory(gateway).create("spider-chat.db")
        assertTrue(second.locked)
        assertNull(second.identity(authorHex))
        assertTrue(second.envelopesOfRoom(room).isEmpty())
        assertEquals(StorageUnlock.WrongPin, second.unlock("0000"))
        assertTrue(second.locked)

        // Верный PIN: данные на месте после unlock.
        assertEquals(StorageUnlock.Unlocked, second.unlock("4821"))
        assertEquals("abandon ".repeat(23) + "art", second.identity(authorHex)?.seedPhrase)
        assertEquals(1, second.envelopesOfRoom(room).size)
        assertEquals(0L, second.lastSeqOf(authorHex))
        assertNotNull(second.mediaChunkData("m1", 0))
    }

    // 4. Wipe (5 неверных PIN через PinController): затирает запечатанный образ И sidecar
    // (.plain, -wal, -shm), и медиа-файлы; следующий PIN создаёт новое пустое хранилище.
    @Test
    fun wipeDestroysSealedImageAndSidecars() {
        val gateway = FakeCoreGateway()
        val controller = pinController(gateway)
        assertEquals(PinController.PinResult.Created, controller.createPin("4821", "4821"))
        val repo = controller.repository
        seed(repo)
        repo.saveMediaChunk(MediaChunkRecord("m1", 0, byteArrayOf(9, 9, 9), 1000, null, 3, null))
        repo.lock()
        assertTrue(fileExists(dbPath))
        assertTrue(fileExists("$mediaDir/media/m1/0.bin"))

        // 4 неверных PIN — счётчик растёт, хранилище на месте.
        repeat(4) { i ->
            val r = controller.unlock("0000")
            assertTrue(r is PinController.PinResult.WrongPin)
            assertEquals(4 - i, (r as PinController.PinResult.WrongPin).remaining)
            assertTrue(fileExists(dbPath))
        }
        // Пятый — wipe.
        assertEquals(PinController.PinResult.Wiped, controller.unlock("0000"))
        assertFalse(fileExists(dbPath), "запечатанный образ затёрт")
        assertFalse(fileExists("$dbPath.plain"))
        assertFalse(fileExists("$dbPath.plain-wal"))
        assertFalse(fileExists("$dbPath.plain-shm"))
        assertFalse(fileExists("$dbPath-wal"))
        assertFalse(fileExists("$dbPath-shm"))
        assertFalse(fileExists("$mediaDir/media/m1/0.bin"), "медиа затёрто")

        // После wipe следующий PIN создаёт НОВОЕ пустое хранилище (duress = потеря данных).
        assertEquals(PinController.PinResult.Created, controller.createPin("9999", "9999"))
        val reopened = sealedFactory(gateway).create("spider-chat.db")
        assertEquals(StorageUnlock.Unlocked, reopened.unlock("9999"))
        assertNull(reopened.identity(authorHex))
        assertTrue(reopened.envelopesOfRoom(room).isEmpty())
    }

    // «Зabyt PIN»: немедленный wipe с потерей данных, после него хранилище пустое.
    @Test
    fun forgottenPinWipesDataImmediately() {
        val gateway = FakeCoreGateway()
        val controller = pinController(gateway)
        controller.createPin("4821", "4821")
        seed(controller.repository)
        controller.repository.lock()

        assertEquals(PinController.PinResult.Wiped, controller.forgotPinWipe())
        assertFalse(fileExists(dbPath))
        val reopened = sealedFactory(gateway).create("spider-chat.db")
        assertEquals(StorageUnlock.Unlocked, reopened.unlock("1111"))
        assertNull(reopened.identity(authorHex), "данные стёрты — новая личность пустая")
    }

    // Смена PIN: старый PIN после rekey неверен, новый открывает, данные на месте.
    @Test
    fun changePinRekeysSealedStorageWithoutDataLoss() {
        val gateway = FakeCoreGateway()
        val controller = pinController(gateway)
        controller.createPin("4821", "4821")
        seed(controller.repository)
        controller.repository.lock()

        assertEquals(
            PinController.PinResult.Unlocked,
            controller.changePin("4821", "7777", "7777")
        )
        val reopened = sealedFactory(gateway).create("spider-chat.db")
        assertEquals(StorageUnlock.WrongPin, reopened.unlock("4821"), "старый PIN невалиден")
        assertEquals(StorageUnlock.Unlocked, reopened.unlock("7777"))
        assertEquals("abandon ".repeat(23) + "art", reopened.identity(authorHex)?.seedPhrase)
        assertEquals(1, reopened.envelopesOfRoom(room).size)
    }

    // 5a. Семантика outbox на запечатанном хранилище не изменилась: запись до «смерти
    // процесса» (lock + новый экземпляр + unlock) восстанавливается, уходит ровно один раз.
    @Test
    fun outboxSemanticsUnchangedOnSealedStorage() {
        val gateway = FakeCoreGateway()
        val transport = CountingTransport()

        val first = sealedFactory(gateway).create("spider-chat.db")
        first.unlock("4821")
        first.enqueueOutbox(room, envelopeRaw(1), 1000L)
        val sendingId = first.enqueueOutbox(room, envelopeRaw(2), 1000L)
        first.updateOutboxState(sendingId, OutboxState.SENDING, 1100L)
        first.lock()

        // «Смерть процесса» + разблокировка: новый экземпляр поверх запечатанного файла.
        val second = sealedFactory(gateway).create("spider-chat.db")
        assertEquals(StorageUnlock.Unlocked, second.unlock("4821"))
        assertEquals(1, second.outboxByState(OutboxState.PENDING).size)
        assertEquals(1, second.outboxByState(OutboxState.SENDING).size)

        val drainer = OutboxDrainer(second, transport)
        assertEquals(1, drainer.recoverInterrupted(2000L))
        assertEquals(2, drainer.drainOnce(2000L).awaitingAck.size)
        assertEquals(2, transport.sentCount, "каждая запись ушла ровно один раз")
        drainer.onDeliveryAck(room, 1, 2100L)
        drainer.onDeliveryAck(room, 2, 2100L)
        second.lock()

        // «Ребут»: sent терминален, дубля отправки нет.
        val third = sealedFactory(gateway).create("spider-chat.db")
        third.unlock("4821")
        assertTrue(third.outboxByState(OutboxState.PENDING).isEmpty())
        assertTrue(third.outboxByState(OutboxState.SENDING).isEmpty())
        assertTrue(OutboxDrainer(third, transport).drainOnce(3000L).awaitingAck.isEmpty())
        assertEquals(2, transport.sentCount)
    }

    // 5b. DurableSfBlobJournal поверх запечатанного хранилища: обработанный до «смерти»
    // блоб после reopen+unlock не применяется повторно, перезапрос у держателя уходит.
    @Test
    fun sfBlobJournalSemanticsUnchangedOnSealedStorage() {
        val gateway = FakeCoreGateway()
        val seenFile = File(tempDir, "sf-seen.txt")
        val nowMs = System.currentTimeMillis()
        val sealedBlob = blob(nowMs)
        gateway.sealResult = DomainResult.Success(sealedBlob)
        gateway.sfOpenResult = DomainResult.Success(envelopeRaw(9))
        gateway.nextBlobResult = SfBlobRecord(sender, sealedBlob)

        val first = sealedFactory(gateway).create("spider-chat.db")
        first.unlock("4821")
        val before = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
        before.onPeerConnected(holderHex)
        assertNotNull(before.onBlobReceived(senderHex, sealedBlob, nowMs))
        assertEquals(1, gateway.openCalls.size)
        first.lock()

        // «Рестарт» на запечатанном хранилище: тот же SF-журнал, новый экземпляр после unlock.
        val second = sealedFactory(gateway).create("spider-chat.db")
        second.unlock("4821")
        val after = SfClientCoordinator(gateway, seenJournal = DurableSfBlobJournal(seenFile))
        after.resumeAfterProcessDeath(listOf(holderHex))
        assertEquals(2, gateway.requestCalls.size)
        assertNull(
            after.onBlobReceived(senderHex, sealedBlob, nowMs + 1000),
            "обработанный блоб не применяется повторно"
        )
        assertEquals(1, gateway.openCalls.size)
    }

    private class CountingTransport : TransportRepository {
        var sentCount = 0
            private set

        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_counting"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> {
            sentCount++
            return DomainResult.Success(Unit)
        }

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
    }
}
