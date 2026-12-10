package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreConfigRecord
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEvent
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.JoinOp
import spider.chat.domain.MessageDelivery
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.SfBlobRecord
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.io.File

// Host-тесты проводки SF-линии (Ф6) в RoomController: дренаж outbox при
// отсутствии маршрута уводит запись в SF-блоб держателям и показывает статус
// «ждёт» (MessageDelivery.Sent), а принятый блоб уходит в общий приёмный путь.
class SfDeliveryStatusTest {

    private val room = "11".repeat(32)
    private val holderHex = "aa".repeat(32)
    private val peerAuthor = ByteArray(32) { 0x33 }
    private val peerAuthorHex = RoomOpsCodec.bytesToHex(peerAuthor)
    private val sender = ByteArray(32) { 0x55 }
    private val senderHex = RoomOpsCodec.bytesToHex(sender)

    // Валидный блоб v1 для SfBlobReceiver: difficulty=0 — антиспам проходит всегда.
    private fun blob(createdAtMs: Long = 1000, ttlMs: Long = 60_000, payloadLen: Int = 8): ByteArray {
        val header = ByteArray(StoreForwardPolicy.HEADER_LEN)
        header[0] = StoreForwardPolicy.SF_BLOB_VERSION.toByte()
        ByteArray(32) { 0x77 }.copyInto(header, 1)
        fun put64(at: Int, v: Long) = (0..7).forEach { header[at + it] = (v shr (8 * it)).toByte() }
        fun put16(at: Int, v: Int) {
            header[at] = (v and 0xFF).toByte()
            header[at + 1] = ((v shr 8) and 0xFF).toByte()
        }
        put64(33, createdAtMs)
        put64(41, ttlMs)
        put64(49, 1)
        put16(57, 0)
        put64(59, 42)
        header[67] = (payloadLen and 0xFF).toByte()
        header[68] = ((payloadLen shr 8) and 0xFF).toByte()
        header[69] = ((payloadLen shr 16) and 0xFF).toByte()
        header[70] = ((payloadLen shr 24) and 0xFF).toByte()
        return header + ByteArray(payloadLen) { 0x01 }
    }

    // Конверт от чужого автора (JOIN делает его участником комнаты — адресатом блоба).
    private fun peerEnvelopeRaw(seq: Long): ByteArray = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = EnvelopeType.JOIN.code,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = peerAuthor,
            seq = seq,
            prevHash = ByteArray(32),
            timestampMs = 1000L,
            payload = RoomOpsCodec.encodeJoin(JoinOp(peerAuthorHex)),
            signature = ByteArray(64)
        )
    )

    private fun appendPeerJoin(storage: InMemoryStorageRepository) {
        val raw = peerEnvelopeRaw(seq = 0)
        storage.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = peerAuthorHex,
                seq = 0,
                version = Envelope.VERSION,
                typeCode = EnvelopeType.JOIN.code,
                roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
                timestampMs = 1000L,
                payloadBytes = RoomOpsCodec.encodeJoin(JoinOp(peerAuthorHex)),
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = raw
            )
        )
    }

    // NoRoute при дренаже: запись уходит в STORE_FORWARD, конверт запечатывается в
    // SF-блоб для участника комнаты и пушится онлайн-держателю; статус пузыря —
    // «ждёт» (MessageDelivery.Sent) через общую модель домена.
    @Test
    fun drainWithoutRouteSealsBlobAndSurfacesSentStatus() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        appendPeerJoin(repo)
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val controller = RoomController(storage, NoRouteTransport(), gateway, { _, _ -> })

        // Держатель в сети: запрос своих блобов + он примет наш блоб.
        controller.sfCoordinator.onPeerConnected(holderHex)
        controller.sfCoordinator.registerRecipient(peerAuthorHex, "99".repeat(32))
        assertEquals(1, gateway.requestCalls.size)

        controller.send(room, "офлайн-сообщение")
        val report = controller.resendPendingOutbox(2000L)
        assertEquals(1, report.storeForward.size, "NoRoute в пределах срока — STORE_FORWARD")
        assertEquals(1, gateway.sealCalls.size, "конверт запечатан в блоб для адресата")
        assertEquals("99".repeat(32), RoomOpsCodec.bytesToHex(gateway.sealCalls.single().first),
            "seal вызван с X25519-адресом адресата (B1), не с author key")
        assertEquals(1, gateway.pushCalls.size, "блоб запушен онлайн-держателю")
        assertEquals(holderHex, RoomOpsCodec.bytesToHex(gateway.pushCalls.single().first))

        val delivery = controller.messages(room).single { it.outgoing }.delivery
        assertTrue(delivery is MessageDelivery.Sent, "статус пузыря — «ждёт» (Sent), не Failed")
    }

    // B1: адресат НЕ зарегистрирован в SfAddressBook — seal отклоняется громко
    // (lastSealRefusal = CryptoIdentityMismatch), в ядро seal не уходит вообще,
    // а статус доставки честно «нельзя доставить» (Failed), не «ждёт/доставлено».
    @Test
    fun unregisteredMemberRefusesSealLoudlyAndDeliveryShowsCannotDeliver() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        appendPeerJoin(repo)
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val controller = RoomController(storage, NoRouteTransport(), gateway, { _, _ -> })
        controller.sfCoordinator.onPeerConnected(holderHex)
        // X25519-адрес адресата НЕ регистрируется.

        controller.send(room, "офлайн-сообщение")
        val report = controller.resendPendingOutbox(2000L)
        assertEquals(1, report.storeForward.size, "NoRoute в пределах срока — STORE_FORWARD")
        assertTrue(gateway.sealCalls.isEmpty(),
            "seal не вызван: ed25519 author key никогда не подставляется в recipient_key (B1)")
        val refusal = controller.sfCoordinator.lastSealRefusal
        assertTrue(refusal is CoreError.Crypto.IdentityMismatch, "громкий отказ seal: $refusal")

        val delivery = controller.messages(room).single { it.outgoing }.delivery
        assertTrue(delivery is MessageDelivery.Failed,
            "статус пузыря — «нельзя доставить» (Failed), не Sent/Delivered: $delivery")
        assertTrue((delivery as MessageDelivery.Failed).message.contains("нельзя доставить"))
    }

    // B1: регистрация адресата после отказа снимает его — повторный дренаж
    // запечатывает блоб X25519-адресом, статус возвращается к «ждёт» (Sent).
    @Test
    fun registeringMemberAfterRefusalRecoversToSealedAndSent() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        appendPeerJoin(repo)
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val controller = RoomController(storage, NoRouteTransport(), gateway, { _, _ -> })
        controller.sfCoordinator.onPeerConnected(holderHex)

        controller.send(room, "офлайн-сообщение")
        controller.resendPendingOutbox(2000L)
        assertTrue(controller.messages(room).single { it.outgoing }.delivery is MessageDelivery.Failed)

        // Адрес участника стал известен (обмен ключами пира) — регистрируем.
        controller.registerRoomMemberAddress(peerAuthorHex, "99".repeat(32))
        val report = controller.resendPendingOutbox(3000L)
        assertEquals(1, report.storeForward.size)
        assertEquals(1, gateway.sealCalls.size, "после регистрации конверт запечатан")
        assertEquals("99".repeat(32), RoomOpsCodec.bytesToHex(gateway.sealCalls.single().first),
            "seal вызван с X25519-адресом адресата (B1)")
        assertEquals(1, gateway.pushCalls.size, "блоб запушен онлайн-держателю")
        val delivery = controller.messages(room).single { it.outgoing }.delivery
        assertTrue(delivery is MessageDelivery.Sent, "после успешного seal статус снова «ждёт»: $delivery")
    }

    // B1: после coreStart своя пара (core_author_key + core_x25519_public) попадает
    // в реестр SF-адресов — свой author key адресуется честно, без ручной регистрации.
    @Test
    fun coreStartRegistersOwnPairFromCoreExports() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        val gateway = FakeCoreGateway()
        val controller = RoomController(storage, NoRouteTransport(), gateway, { _, _ -> })

        val started = controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        assertTrue(started is DomainResult.Success)
        assertTrue(gateway.authorKeyCount >= 1, "core_author_key запрошен у ядра")
        assertTrue(gateway.x25519PublicCount >= 1, "core_x25519_public запрошен у ядра")
        val ownAuthorHex = RoomOpsCodec.bytesToHex(
            (gateway.authorKeyResult as DomainResult.Success).value
        )
        assertTrue(controller.sfCoordinator.isRecipientRegistered(ownAuthorHex),
            "своя пара author key -> X25519 зарегистрирована после coreStart")
        controller.coreStop()
    }

    // A4-B1-06 (отчёт A7): маркер наблюдаемости печатает ПОЛНЫЙ X25519-адрес на обоих
    // путях — при регистрации (coreStart, своя пара из core-экспортов) и при seal
    // (дренаж outbox, адресат из SfAddressBook). Формат одной greppable строки:
    //   SF_X25519_MARKER event=<register|seal> author=<64 hex> x25519=<64 hex>
    // В маркере нет приватного материала — только публичные ключи.
    @Test
    fun fullX25519MarkerEmittedOnRegisterAndSealPaths() {
        val logs = mutableListOf<String>()
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        appendPeerJoin(repo)
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val controller = RoomController(
            storage, NoRouteTransport(), gateway,
            logDebug = { _, msg -> logs += msg }
        )

        // Путь регистрации: coreStart регистрирует свою пару из core_author_key/core_x25519_public.
        assertTrue(controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList())) is DomainResult.Success)
        val ownAuthorHex = RoomOpsCodec.bytesToHex((gateway.authorKeyResult as DomainResult.Success).value)
        val ownX25519Hex = RoomOpsCodec.bytesToHex((gateway.x25519PublicResult as DomainResult.Success).value)
        val registerMarker = "SF_X25519_MARKER event=register author=$ownAuthorHex x25519=$ownX25519Hex"
        assertTrue(registerMarker in logs, "маркер регистрации с полным адресом: $registerMarker; логи: $logs")
        assertEquals(64, ownX25519Hex.length, "X25519-адрес в маркере полный (32 байта = 64 hex), не усечён")

        // Путь seal: адресат зарегистрирован, дренаж запечатывает блоб для него.
        controller.sfCoordinator.onPeerConnected(holderHex)
        controller.registerRoomMemberAddress(peerAuthorHex, "99".repeat(32))
        controller.send(room, "офлайн-сообщение")
        controller.resendPendingOutbox(2000L)
        assertEquals(1, gateway.sealCalls.size, "конверт запечатан в блоб для адресата")
        val sealMarker = "SF_X25519_MARKER event=seal author=$peerAuthorHex x25519=${"99".repeat(32)}"
        assertTrue(sealMarker in logs, "маркер seal с полным адресом адресата: $sealMarker; логи: $logs")
        controller.coreStop()
    }

    // B1/Ф6: WANT (sf_request_blobs) на PeerConnected может уйти ДО поднятия
    // DM-сессии и тихо отказаться — после dm-established клиент обязан
    // перезапросить блобы, иначе WANT теряется (фикс в ветке DM_ESTABLISHED_STATE).
    @Test
    fun wantSentBeforeDmEstablishedIsRepeatedOnSessionReady() = runBlocking {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        val gateway = FakeCoreGateway()
        val controller = RoomController(storage, NoRouteTransport(), gateway, { _, _ -> })
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))

        gateway.emitEvent(CoreEventRecord.PeerConnected(RoomOpsCodec.hexToBytes(holderHex)))
        delay(500)
        val afterConnect = gateway.requestCalls.size
        assertTrue(afterConnect >= 1, "WANT ушёл на PeerConnected")

        // Сессия установилась позже — перезапрос не должен потеряться.
        gateway.emitEvent(CoreEventRecord.ChannelStateChanged(ByteArray(32), "dm-established"))
        delay(500)
        assertTrue(
            gateway.requestCalls.size > afterConnect,
            "WANT повторён после dm-established: было $afterConnect, стало ${gateway.requestCalls.size}"
        )
        controller.coreStop()
    }

    // Принятый SF-блоб уходит в общий приёмный путь: конверт чужого автора
    // записывается в лог комнаты, дубликат блоба не применяется дважды.
    @Test
    fun receivedSfBlobAppliesEnvelopeOnce() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        val gateway = FakeCoreGateway()
        val rawIncoming = peerEnvelopeRaw(seq = 5)
        gateway.sfOpenResult = DomainResult.Success(rawIncoming)
        val controller = RoomController(storage, NoRouteTransport(), gateway, { _, _ -> })

        assertTrue(controller.handleSfBlob(senderHex, blob(), nowMs = 2000L))
        assertNotNull(repo.envelope(peerAuthorHex, 5), "конверт из блоба записан в лог комнаты")
        assertEquals(1, gateway.openCalls.size)

        // Тот же блоб повторно (репликация в mesh): дедуп по хешу, open не зовётся.
        assertTrue(!controller.handleSfBlob(senderHex, blob(), nowMs = 2100L))
        assertEquals(1, gateway.openCalls.size, "дубликат блоба не открывается повторно")
    }

    // Pump приёма блобов: без шлюза ядра не стартует, со шлюзом читает next_sf_blob.
    @Test
    fun blobPumpReadsCoreQueueOnlyWithGateway() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val withoutGateway = RoomController(repo, logDebug = { _, _ -> })
        assertEquals(null, withoutGateway.startSfBlobPump(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)))

        val gateway = FakeCoreGateway()
        // Очередь пуста: фейк отвечает null сразу, pump крутится на yield без нагрузки.
        gateway.nextBlobResult = null
        val controller = RoomController(
            DurableOutboxStorage(repo, tempJournal()), NoRouteTransport(), gateway, { _, _ -> }
        )
        val job = controller.startSfBlobPump(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default),
            pollTimeoutMs = 10
        )
        assertNotNull(job, "pump стартует при подключённом шлюзе ядра")
        job!!.cancel()
    }

    private fun tempJournal(): File =
        File.createTempFile("sf-status-journal", ".tsv").also { it.deleteOnExit() }

    // Транспорт без маршрута: канал открывается, отправка падает NoRoute.
    private class NoRouteTransport : TransportRepository {
        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_noroute"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> =
            DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
    }
}
