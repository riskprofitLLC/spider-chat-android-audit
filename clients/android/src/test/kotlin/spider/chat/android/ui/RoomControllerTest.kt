package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import spider.chat.domain.ChannelHandle
import spider.chat.domain.MessageDelivery
import spider.chat.domain.SendStatus
import spider.chat.domain.CallSignalBody
import spider.chat.domain.CallSignalKind
import spider.chat.domain.CallSignalOp
import spider.chat.domain.MediaTransferLimits
import spider.chat.domain.CoreConfigRecord
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEvent
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.EnvelopeAppend
import spider.chat.domain.EnvelopeChain
import spider.chat.domain.EnvelopeCodec
import spider.chat.domain.EnvelopeType
import spider.chat.domain.MediaRefOp
import spider.chat.domain.SignatureVerifier
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.FakeTransportRepository
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.OutboxState
import spider.chat.domain.RetentionPolicy
import spider.chat.domain.RealTransportRepository
import spider.chat.domain.RoleOp
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StorageRepository
import spider.chat.domain.StoredEnvelope
import spider.chat.domain.RoomState
import spider.chat.domain.RoomEngine
import spider.chat.domain.MuteOp
import spider.chat.domain.JoinOp
import spider.chat.domain.BanOp
import spider.chat.domain.ModerationAction
import spider.chat.domain.RoomRole
import spider.chat.domain.TransportRepository
import spider.chat.ui.VoiceMessage
import java.io.File
import java.security.MessageDigest

// Транспорт, падающий исключением на отправке: общий цикл дренажа его не ловит
// (Fz77), поэтому клиент обязан гасить проход сам.
private class ThrowingTransport : TransportRepository {
    override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
        DomainResult.Success(ChannelHandle("ch"))
    override fun sendEnvelope(
        channel: ChannelHandle,
        envelopeBytes: ByteArray
    ): DomainResult<Unit> = throw IllegalStateException("сеть намертво")
    override fun events(): kotlinx.coroutines.flow.Flow<CoreEvent> =
        error("не используется в тесте")
    override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
        DomainResult.Success(Unit)

}

// Транспорт, который всегда отказывает в доставке — для ветки ошибки отправки.
private class FailingTransport : TransportRepository {
    override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
        DomainResult.Success(ChannelHandle("ch"))
    override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> =
        DomainResult.Error(CoreError.Transport.Timeout("сеть недоступна"))
    override fun events(): kotlinx.coroutines.flow.Flow<CoreEvent> = error("не используется в тесте")
    override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> = DomainResult.Success(Unit)
}

class RoomControllerTest {

    private val room = "11".repeat(32)

        // --- Модерация применяется к самому клиенту (остаток Ф4) ---

    // Сырой конверт указанного типа C3 в хранилище комнаты (подпись нулевая —
    // криптопроверка на стороне вызывающего, как в общих тестах домена).
    private fun appendRaw(
        repository: InMemoryStorageRepository,
        code: Int,
        author: ByteArray,
        seq: Long,
        timestampMs: Long,
        payload: ByteArray
    ) {
        val raw = Envelope.encode(
            Envelope(
                version = Envelope.VERSION,
                type = code,
                roomId = RoomOpsCodec.hexToBytes(room),
                authorKey = author,
                seq = seq,
                prevHash = ByteArray(32),
                timestampMs = timestampMs,
                payload = payload,
                signature = ByteArray(64)
            )
        )
        repository.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = RoomOpsCodec.bytesToHex(author),
                seq = seq,
                version = Envelope.VERSION,
                typeCode = code,
                roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
                timestampMs = timestampMs,
                payloadBytes = payload,
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = raw
            )
        )
    }

    private val moderatorKey = ByteArray(32) { 0xaa.toByte() }

    // Модератор с ролью мутит или банит автора клиента; состояние — из движка.
    private fun roomWithModeration(
        action: String,
        durationOrUntil: Long?,
        reason: String?
    ): RoomState {
        val repository = repo()
        appendRaw(
            repository, EnvelopeType.ROLE.code, moderatorKey, 0, 1_000L,
            RoomOpsCodec.encodeRole(
                RoleOp(RoomOpsCodec.bytesToHex(moderatorKey), RoomRole.MODERATOR)
            )
        )
        val isMute = action == "mute"
        val payload =
            if (isMute) {
                RoomOpsCodec.encodeMute(
                    MuteOp(RoomController.DEMO_AUTHOR_KEY_HEX, durationOrUntil ?: 0L, reason)
                )
            } else {
                RoomOpsCodec.encodeBan(
                    BanOp(RoomController.DEMO_AUTHOR_KEY_HEX, durationOrUntil, reason)
                )
            }
        appendRaw(
            repository,
            if (isMute) EnvelopeType.MUTE.code else EnvelopeType.BAN.code,
            moderatorKey, 1, 2_000L, payload
        )
        return RoomEngine(room).compute(repository.envelopesOfRoom(room))
    }

    @Test
    fun mutedAuthorIsBlockedFromSending() {
        val state = roomWithModeration("mute", 60_000L, "флуд")
        val reason =
            moderationBlockReason(state, RoomController.DEMO_AUTHOR_KEY_HEX, nowMs = 10_000L)
        assertNotNull(reason)
        assertTrue(reason!!.startsWith("вы молчите"), "ожидался мут, получено: $reason")
    }

    @Test
    fun expiredMuteDoesNotBlockSending() {
        val state = roomWithModeration("mute", 5_000L, null)
        // Мут наложен в t=2000 на 5000 -> истёк к t=10_000.
        assertNull(moderationBlockReason(state, RoomController.DEMO_AUTHOR_KEY_HEX, nowMs = 10_000L))
    }

    @Test
    fun bannedAuthorIsBlockedFromSending() {
        val state = roomWithModeration("ban", null, "нарушитель")
        val reason =
            moderationBlockReason(state, RoomController.DEMO_AUTHOR_KEY_HEX, nowMs = 10_000L)
        assertNotNull(reason)
        assertTrue(reason!!.contains("забанены"), "ожидался бан, получено: $reason")
        assertTrue(reason.contains("нарушитель"), "причина бана должна попасть в отказ: $reason")
    }

    @Test
    fun expiredBanDoesNotBlockSending() {
        val state = roomWithModeration("ban", 5_000L, null)
        assertNull(moderationBlockReason(state, RoomController.DEMO_AUTHOR_KEY_HEX, nowMs = 10_000L))
    }

    @Test
    fun cleanRoomDoesNotBlockSending() {
        val repository = repo()
        val state = RoomEngine(room).compute(repository.envelopesOfRoom(room))
        assertNull(moderationBlockReason(state, RoomController.DEMO_AUTHOR_KEY_HEX, nowMs = 10_000L))
    }

    @Test
    fun controllerRefusesToSendWhileMuted() {
        val repository = repo()
        appendRaw(
            repository, EnvelopeType.ROLE.code, moderatorKey, 0, System.currentTimeMillis(),
            RoomOpsCodec.encodeRole(
                RoleOp(RoomOpsCodec.bytesToHex(moderatorKey), RoomRole.MODERATOR)
            )
        )
        appendRaw(
            repository, EnvelopeType.MUTE.code, moderatorKey, 1, System.currentTimeMillis(),
            RoomOpsCodec.encodeMute(MuteOp(RoomController.DEMO_AUTHOR_KEY_HEX, 3_600_000L, null))
        )
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = runBlocking { controller.send(room, "привет") }
        assertTrue(result is SendStatus.Failed, "молчащий не отправляет")
        assertTrue(
            (result as SendStatus.Failed).message.startsWith("вы молчите"),
            "отказ должен называть причину: ${result.message}"
        )

        val attachment = runBlocking { controller.sendAttachment(room, "файл.pdf", 10) }
        assertTrue(attachment is SendStatus.Failed, "молчащему и вложение нельзя")

        // Конверт сообщения в лог не попадает — отказ выдан до submitEnvelope.
        assertEquals(
            0,
            repository.envelopesOfRoom(room).count { it.typeCode == EnvelopeType.MESSAGE.code }
        )
    }

// Транспорт, повторяющий валидацию ядра: комната обязана быть 32 байта (C1) —
// иначе отказ открытия канала в хостовом тесте не отличить от успеха.
private class ValidatingTransport : TransportRepository {
    override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
        if (roomId.size == Envelope.ROOM_ID_SIZE) {
            DomainResult.Success(ChannelHandle("ch_valid"))
        } else {
            DomainResult.Error(
                CoreError.Protocol.BadEnvelope(
                    "room_id must be 32 bytes, got ${roomId.size}"
                )
            )
        }

    override fun sendEnvelope(
        channel: ChannelHandle,
        envelopeBytes: ByteArray
    ): DomainResult<Unit> = DomainResult.Success(Unit)

    override fun events(): kotlinx.coroutines.flow.Flow<CoreEvent> =
        kotlinx.coroutines.flow.emptyFlow()

    override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
        DomainResult.Success(Unit)
}

private fun repo() = InMemoryStorageRepository().also { it.open() }

    @Test
    fun coreStartPropagatesGatewayError() {
        val repository = repo()
        val gateway = FakeCoreGateway().apply {
            startResult = DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))
        }
        val controller = RoomController(repository, FakeTransportRepository(), gateway, { _, _ -> })

        val result = controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))

        assertTrue(result is DomainResult.Error)
        assertEquals(1, gateway.startedConfigs.size)
        assertEquals(0, gateway.announceCount)
    }

    // F-z93 (android-половина): проверенные адреса манифеста уходят в ядро
    // ОТДЕЛЬНЫМ полем и не смешиваются с пользовательскими строками — иначе
    // merge_infra_addrs сыпет infra-user-refused на собственные записи манифеста.
    @Test
    fun coreStartPassesVerifiedNodeAddrsAsSeparateField() {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(repository, FakeTransportRepository(), gateway, { _, _ -> })
        val userAddr = "/ip4/127.0.0.1/tcp/4011/p2p/12D3KooWUserPeer"
        val nodeAddr = "/ip4/10.0.2.2/tcp/4012/p2p/12D3KooWNodePeer"

        controller.coreStart(
            CoreConfigRecord(
                bootstrapAddrs = listOf(userAddr),
                relayAddrs = emptyList(),
                listenAddrs = emptyList(),
                verifiedBootstrapAddrs = listOf(nodeAddr)
            )
        )

        val config = gateway.startedConfigs.single()
        assertEquals(listOf(userAddr), config.bootstrapAddrs)
        assertEquals(listOf(nodeAddr), config.verifiedBootstrapAddrs)
    }

    @Test
    fun coreStartCallsSwarmAnnounceAfterSuccessfulStart() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(repository, FakeTransportRepository(), gateway, { _, _ -> }, announceDelayMs = 0)

        val result = controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))

        assertTrue(result is DomainResult.Success)
        assertEquals(1, gateway.startedConfigs.size)
        // Даём корутине coreScope время на выполнение swarmAnnounce
        delay(100)
        assertEquals(1, gateway.announceCount)
    }

    @Test
    fun coreStartWithoutGatewayReturnsError() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))

        assertTrue(result is DomainResult.Error)
    }

    @Test
    fun sendTextDeliveredEnvelopeInLogOutboxPendingStatusDelivered() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = runBlocking { controller.send(room, "привет") }

        assertTrue(result is SendStatus.Queued)
        val outboxId = (result as SendStatus.Queued).outboxId

        val envelopes = repository.envelopesOfRoom(room)
        assertEquals(1, envelopes.size)
        assertEquals(EnvelopeType.MESSAGE.code, envelopes[0].typeCode)
        assertEquals("привет", String(envelopes[0].payloadBytes, Charsets.UTF_8))
        assertEquals(room, envelopes[0].roomIdHex)

        // Запись в SENDING (байты ушли в ядро, ack ещё не пришёл): в очереди она
        // не висит — иначе дренаж отправил бы тот же конверт повторно.
        val sending = repository.outboxByState(OutboxState.SENDING)
        assertEquals(1, sending.size)
        assertEquals(outboxId, sending[0].id)
        assertTrue(repository.outboxByState(OutboxState.PENDING).isEmpty())

        val message = controller.messages(room).single()
        assertEquals("привет", message.text)
        assertTrue(message.outgoing)
        // Отправка в ядро — «отправлено»: «доставлено» выставит только ack пира.
        assertEquals(MessageDelivery.Sent, message.delivery)
    }

    @Test
    fun sendEmptyTextErrorNothingRecorded() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = runBlocking { controller.send(room, "   ") }

        assertTrue(result is SendStatus.Failed)
        assertEquals("пустое сообщение", (result as SendStatus.Failed).message)
        assertTrue(repository.envelopesOfRoom(room).isEmpty())
        assertTrue(repository.outboxByState(OutboxState.PENDING).isEmpty())
    }

    // Линия Ф6 (delivery-status.md §2/§3, паритет с desktop): отказ транспорта в
    // пределах срока SF — не Failed, а «ждёт»: запись остаётся в outbox (PENDING),
    // статус пузыря Sent + флаг «ждёт офлайн-доставки», конверт уходит SF-блобом.
    @Test
    fun transportErrorWithinSfTtlStaysWaitingNotFailed() {
        val repository = repo()
        val controller = RoomController(repository, FailingTransport(), logDebug = { _, _ -> })

        val result = runBlocking { controller.send(room, "привет") }

        assertTrue(result is SendStatus.Queued, "отказ транспорта в пределах срока — Queued, не Failed: $result")
        // Конверт вернулся в очередь на повтор при появлении маршрута.
        assertEquals(1, repository.outboxByState(OutboxState.PENDING).size)

        val message = controller.messages(room).single()
        assertEquals(MessageDelivery.Sent, message.delivery)
        assertTrue(message.sfWaiting, "пузырь помечен «ждёт офлайн-доставки»")
    }

    // Срок офлайн-доставки истёк (SfDelivery -> failureReason): отказ становится
    // видимым терминальным Failed с причиной, запись уходит в FAILED (F-z101).
    @Test
    fun transportErrorAfterSfTtlExpiredIsVisibleFailed() {
        val repository = repo()
        // TTL = 0 + часы, ушедшие вперёд к моменту отказа: срок записи истёк строго
        // (isExpired: now > createdAt + ttl), любая запись просрочена.
        var now = System.currentTimeMillis()
        val controller = RoomController(
            repository, FailingTransport(), logDebug = { _, _ -> },
            sfTtlMs = 0L, clock = { now += 10_000L; now }
        )

        val result = runBlocking { controller.send(room, "привет") }

        assertTrue(result is SendStatus.Failed)
        assertTrue((result as SendStatus.Failed).message.contains("истёк срок офлайн-доставки"))
        assertEquals(1, repository.outboxByState(OutboxState.FAILED).size)
        val message = controller.messages(room).single()
        assertTrue(message.delivery is MessageDelivery.Failed)
        assertFalse(message.sfWaiting)
    }

    // send -> RealTransportRepository -> CoreGateway.channelSend: конверт должен
    // уйти в шлюз ядра с байтами комнаты и тела сообщения.
    @Test
    fun sendCallsGatewayChannelSendWithEnvelopeBytes() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway, { _, _ -> })

        val result = controller.send(room, "привет")

        assertTrue(result is SendStatus.Queued)
        // channel_open должен быть вызван для комнаты
        assertTrue(gateway.openedRooms.contains(room), "channelOpen не вызван для комнаты $room")
        // channelSend должен быть вызван с байтами конверта комнаты
        assertEquals(1, gateway.sentEnvelopes.size)
        val (sentRoomHex, sentBytes) = gateway.sentEnvelopes.single()
        assertEquals(room, sentRoomHex)
        // Свой исходящий конверт ещё без подписи ядра — структурный разбор.
        val parsed = EnvelopeCodec.parseStructural(sentBytes)
        assertTrue(parsed is EnvelopeCodec.ParseResult.Valid)
        assertEquals("привет", String((parsed as EnvelopeCodec.ParseResult.Valid).envelope.payload, Charsets.UTF_8))
    }

    // Если gateway.channelSend возвращает NoRoute в пределах срока SF, send НЕ
    // считает конверт потерянным: запись «ждёт» (Queued + Sent + sfWaiting), конверт
    // не ушёл в сеть, но стоит в outbox на повтор (delivery-status.md §2, паритет с desktop).
    @Test
    fun sendWithGatewayNoRouteWithinTtlStaysWaiting() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway().apply {
            sendResult = DomainResult.Error(CoreError.Transport.NoRoute("нет пиров"))
        }
        val controller = RoomController(repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway, { _, _ -> })

        val result = controller.send(room, "привет")

        assertTrue(result is SendStatus.Queued, "NoRoute в пределах срока — Queued: $result")
        val message = controller.messages(room).single()
        assertEquals(MessageDelivery.Sent, message.delivery)
        assertTrue(message.sfWaiting)
        // channel_open был вызван, но channelSend вернул ошибку — конверт не ушёл в сеть
        assertTrue(gateway.openedRooms.contains(room))
        assertEquals(1, gateway.sentEnvelopes.size, "channelSend вызван ровно один раз")
        // Конверт остался в outbox на повтор при появлении маршрута.
        assertEquals(1, repository.outboxByState(OutboxState.PENDING).size)
    }

    @Test
    fun sendAttachmentMediaRefEnvelopeWithFileNameAndStatusDelivered() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        // Хеш содержимого обязателен (F5): без него вложение не уходит вовсе.
        val result = runBlocking {
            controller.sendAttachment(room, "отчёт.pdf", 1234L, "a".repeat(64))
        }

        assertTrue(result is SendStatus.Queued)
        val outboxId = (result as SendStatus.Queued).outboxId

        val envelopes = repository.envelopesOfRoom(room)
        assertEquals(1, envelopes.size)
        assertEquals(EnvelopeType.MEDIA_REF.code, envelopes[0].typeCode)

        // Payload — структура кодек домена (F-31): сырые байты имени файла не
        // разбирал ни один декодер, и гейт Ф5 был непроходим на уровне конверта.
        val decoded = RoomOpsCodec.decodeMediaRef(envelopes[0].payloadBytes)
        assertTrue(decoded is DomainResult.Success, "payload 0x08 должен разбираться кодеком")
        decoded as DomainResult.Success
        val op = decoded.value as MediaRefOp
        assertEquals("отчёт.pdf", op.fileName)
        assertEquals("application/pdf", op.mimeType)
        assertEquals(1234L, op.totalSizeBytes)
        assertEquals(64, op.mediaIdHex.length)
        assertTrue(op.transferId.startsWith("att-"))

        // В диалоге вложение подписано декодом кодекка, а не сырыми байтами.
        val message = controller.messages(room).single()
        assertEquals("отчёт.pdf (1234 байт, чанков: 1)", message.text)
        // Отправка в ядро — «отправлено»: «доставлено» выставит только ack пира.
        assertEquals(MessageDelivery.Sent, message.delivery)
    }

    // Метаданные нарезки в media_ref настоящие, а не заглушка totalChunks=0:
    // получатель запрашивает докачку WANT по этим индексам и сверяет final_hash.
    @Test
    fun sendAttachmentMediaRefCarriesRealChunkCountAndFinalHash() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })
        val hash = "a".repeat(64)

        val result = runBlocking {
            controller.sendAttachment(room, "архив.bin", 300_000L, hash)
        }

        assertTrue(result is SendStatus.Queued)
        val decoded = RoomOpsCodec.decodeMediaRef(repository.envelopesOfRoom(room).single().payloadBytes)
        decoded as DomainResult.Success
        val op = decoded.value as MediaRefOp
        assertEquals(5, op.totalChunks, "300000 байт режутся на 5 чанков по 64 КБ")
        assertEquals(hash, op.finalHashHex, "final_hash обязан быть SHA-256 содержимого")
    }

    // Подпись немесседжевых конвертов — метка вида desktop, а не сырые байты
    // payload: модерация, роль и сигнал иначе сыплются мусором в чат, и клиенты
    // расходятся в отображении (F-32/F-36).
    @Test
    fun nonMessageEnvelopesAreLabelledNotRawBytes() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        appendRaw(
            repository, EnvelopeType.MUTE.code, moderatorKey, 0, 1_000L,
            RoomOpsCodec.encodeMute(MuteOp(RoomController.DEMO_AUTHOR_KEY_HEX, 0L, "спам"))
        )
        appendRaw(
            repository, EnvelopeType.CALL_SIGNAL.code, moderatorKey, 1, 2_000L,
            byteArrayOf(0x09, 0x01, 0x02)
        )

        val texts = controller.messages(room).map { it.text }
        assertEquals(listOf("[конверт 0x11]", "[конверт 0x9]"), texts)
        assertTrue(texts.none { it.contains("спам") }, "сырой payload не попадает в чат")
    }

    // Карточка вложения ищет запись передачи по media_id: реальный прогресс чанков
    // вместо имитации шагов, когда ядро ведёт передачу.
    @Test
    fun mediaTransferOfFindsRecordByMediaId() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, FakeTransportRepository(), gateway,
            { _, _ -> }
        )

        val mediaId = controller.attachmentMediaId(room, "архив.bin", 300_000L)
        assertEquals(64, mediaId.length, "media_id — 32 байта hex")
        assertNull(controller.mediaTransferOf(mediaId), "до событий записи передачи нет")

        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.MediaTransferProgress(
                transferIdBytes32 = ByteArray(32) { 0x07 },
                mediaIdBytes32 = RoomOpsCodec.hexToBytes(mediaId),
                receivedChunks = 2,
                totalChunks = 5,
                statusString = "RECEIVING"
            )
        )
        delay(500)

        val record = controller.mediaTransferOf(mediaId)
        assertNotNull(record, record.toString())
        assertEquals(2, record!!.receivedChunks)
        assertEquals(5, record.totalChunks)
    }

    // Холостой опрос событий ядра (F-z66 аудита): постоянный опрос ~7 раз в секунду
    // будит корутину в фоне и часто берёт слот ядра. Пауза удваивается до потолка,
    // сбрасывается любым событием.
    @Test
    fun idleBackoffGrowsMonotonicallyToCeiling() {
        val base = RoomController.EVENT_POLL_IDLE_MS
        assertEquals(base * 2, idleBackoffMs(1))
        assertEquals(base * 4, idleBackoffMs(2))
        assertTrue(idleBackoffMs(3) > idleBackoffMs(2), "пауза растёт монотонно")
        for (streak in 1..20) {
            val ms = idleBackoffMs(streak)
            assertTrue(ms > 0, "пауза обязана быть положительной: $ms")
            assertTrue(
                ms <= RoomController.EVENT_POLL_BACKOFF_MAX_MS,
                "пауза не превышает потолок: $ms"
            )
            if (streak > 1) {
                assertTrue(
                    ms >= idleBackoffMs(streak - 1),
                    "пауза не уменьшается по мере холостого простоя"
                )
            }
        }
    }

    // Сигналинг звонка (C3 0x09): кадр уходит конвертом нужного типа и разбирается
    // тем же кодеком — иначе гейт Фазы 5 непроходим на уровне конверта.
    @Test
    fun sendCallSignalEncodesCallSignalEnvelope() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = runBlocking {
            controller.sendCallSignal(
                room,
                CallSignalOp(
                    version = 1,
                    kind = CallSignalKind.OFFER,
                    sessionIdHex = "cd".repeat(32),
                    seq = 0L,
                    body = CallSignalBody.Offer("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n")
                )
            )
        }

        assertTrue(result is SendStatus.Queued)
        val stored = repository.envelopesOfRoom(room).single()
        assertEquals(EnvelopeType.CALL_SIGNAL.code, stored.typeCode)

        val decoded = RoomOpsCodec.decodeCallSignal(stored.payloadBytes)
        decoded as DomainResult.Success
        assertEquals(CallSignalKind.OFFER, decoded.value.kind)
        assertEquals("cd".repeat(32), decoded.value.sessionIdHex)
    }

    // Кадр bye от пира завершает звонок: offer перестаёт быть pending,
    // экран звонка закрывается (фаза IDLE).
    @Test
    fun remoteByeEndsCallAndHidesOffer() {
        val repository = repo()
        val controller = RoomController(repository, FakeTransportRepository(), FakeCoreGateway(), { _, _ -> })
        val sessionIdHex = "ab".repeat(32)
        val foreign = ByteArray(32) { 0xbb.toByte() }
        appendRaw(
            repository, EnvelopeType.CALL_SIGNAL.code, foreign, 0, 1_000L,
            RoomOpsCodec.encodeCallSignal(
                CallSignalOp(1, CallSignalKind.OFFER, sessionIdHex, 0L, CallSignalBody.Offer("foreign offer"))
            )
        )
        assertNotNull(controller.pendingIncomingOffer(room))

        appendRaw(
            repository, EnvelopeType.CALL_SIGNAL.code, foreign, 1, 1_100L,
            RoomOpsCodec.encodeCallSignal(
                CallSignalOp(1, CallSignalKind.BYE, sessionIdHex, 1L, CallSignalBody.Empty)
            )
        )
        assertNull(controller.pendingIncomingOffer(room))
        assertEquals(spider.chat.domain.CallUiPhase.IDLE, controller.activeCallState(room).phase)
    }

    // Локальное завершение отправляет кадр bye (C3 v2.2).
    @Test
    fun endCallLocallySendsByeFrame() {
        val repository = repo()
        val controller = RoomController(repository, FakeTransportRepository(), FakeCoreGateway(), { _, _ -> })
        controller.startCall(room)
        val sessionIdHex = controller.callSignalRecords(room).single().op.sessionIdHex
        controller.endCallLocally(sessionIdHex, room)
        val kinds = controller.callSignalRecords(room).map { it.op.kind }
        assertEquals(listOf(CallSignalKind.OFFER, CallSignalKind.BYE), kinds)
    }

    // Отклонение входящего вызова отправляет кадр decline (C3 v2.2).
    @Test
    fun declineCallSendsDeclineFrame() {
        val repository = repo()
        val controller = RoomController(repository, FakeTransportRepository(), FakeCoreGateway(), { _, _ -> })
        val sessionIdHex = "ab".repeat(32)
        val foreign = ByteArray(32) { 0xbb.toByte() }
        appendRaw(
            repository, EnvelopeType.CALL_SIGNAL.code, foreign, 0, 1_000L,
            RoomOpsCodec.encodeCallSignal(
                CallSignalOp(1, CallSignalKind.OFFER, sessionIdHex, 0L, CallSignalBody.Offer("foreign offer"))
            )
        )
        controller.declineCall(sessionIdHex, room)
        val kinds = controller.callSignalRecords(room).map { it.op.kind }
        assertEquals(listOf(CallSignalKind.OFFER, CallSignalKind.DECLINE), kinds)
        assertNull(controller.pendingIncomingOffer(room))
    }

    // Принятый кадр сигналинга публикуется для UI: экран звонков показывает ход
    // сигналинга, а не молча отбрасывает конверт 0x09.
    @Test
    fun incomingCallSignalIsSurfacedForUi() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository,
            RealTransportRepository(gateway, verifier = allowAllVerifier),
            gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        val payload = RoomOpsCodec.encodeCallSignal(
            CallSignalOp(
                version = 1,
                kind = CallSignalKind.ICE_CANDIDATE,
                sessionIdHex = "ab".repeat(32),
                seq = 3L,
                body = CallSignalBody.IceCandidate(
                    "candidate:1 1 udp 1 10.0.0.1 5000 typ host",
                    "audio",
                    0
                )
            )
        )

        val raw = Envelope.encode(
            Envelope(
                version = Envelope.VERSION,
                type = EnvelopeType.CALL_SIGNAL.code,
                roomId = RoomOpsCodec.hexToBytes(room),
                authorKey = RoomOpsCodec.hexToBytes("bb".repeat(32)),
                seq = 7L,
                prevHash = ByteArray(Envelope.KEY_SIZE),
                timestampMs = 1_700_000_000_000L,
                payload = payload,
                signature = ByteArray(Envelope.SIGNATURE_SIZE) { 0x11 }
            )
        )
        gateway.emitEvent(CoreEventRecord.EnvelopeReceived(RoomOpsCodec.hexToBytes(room), raw))
        delay(300)

        val signals = controller.callSignals.value
        assertEquals(1, signals.size, signals.toString())
        assertEquals(CallSignalKind.ICE_CANDIDATE, signals.single().kind)
    }

    // Сессия звонка собирается общим CallSessionStore: модель помнит участников и
    // состояние, а не одно голое состояние (F-z55).
    @Test
    fun callSessionStateBuildsSessionWithParticipants() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, FakeTransportRepository(), gateway,
            { _, _ -> }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        gateway.emitEvent(
            CoreEventRecord.CallSessionStateChanged(
                sessionIdBytes32 = ByteArray(32) { 0x05 },
                stateCode = 0x03, // ACTIVE
                participants = listOf("aa".repeat(32), "bb".repeat(32)),
                updatedAtMs = 1_700_000_000_000L
            )
        )
        delay(300)

        val sessions = controller.callSessions.value
        assertEquals(1, sessions.size, sessions.toString())
        val session = sessions.single()
        assertEquals(spider.chat.domain.CallSessionState.ACTIVE, session.state)
        assertEquals(2, session.participants.size, "участники сохранены в модели")
    }

    // Политика приёма медиа (F-z62): ядро ресурсы приёмника не ограничивает,
    // поэтому клиент отвергает заявленный слишком большой файл ДО приёма — явным
    // статусом FAILED с причиной в логе, а не ростом состояния.
    @Test
    fun oversizedMediaRefIsRejectedByClientPolicy() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val logMsgs = mutableListOf<String>()
        val controller = RoomController(
            repository,
            RealTransportRepository(gateway, verifier = allowAllVerifier),
            gateway,
            { _, msg -> logMsgs += msg },
            identityProvider = { ByteArray(32) { 0x7a } }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        val transferIdHex = "ef".repeat(32)
        val payload = RoomOpsCodec.encodeMediaRef(
            MediaRefOp(
                mediaIdHex = "ab".repeat(32),
                transferId = transferIdHex,
                fileName = "huge.bin",
                mimeType = null,
                totalSizeBytes = MediaTransferLimits.MAX_FILE_BYTES + 1,
                totalChunks = 2000,
                finalHashHex = null
            )
        )
        val raw = Envelope.encode(
            Envelope(
                version = Envelope.VERSION,
                type = EnvelopeType.MEDIA_REF.code,
                roomId = RoomOpsCodec.hexToBytes(room),
                authorKey = RoomOpsCodec.hexToBytes("bb".repeat(32)),
                seq = 0L,
                prevHash = ByteArray(Envelope.KEY_SIZE),
                timestampMs = 1_700_000_000_000L,
                payload = payload,
                signature = ByteArray(Envelope.SIGNATURE_SIZE) { 0x11 }
            )
        )
        gateway.emitEvent(CoreEventRecord.EnvelopeReceived(RoomOpsCodec.hexToBytes(room), raw))
        delay(300)

        val rejected = controller.mediaTransfers().single()
        assertEquals(spider.chat.domain.MediaStatus.FAILED, rejected.status)
        assertTrue(
            logMsgs.any { it.startsWith("media rejected:") && it.contains("больше предела") },
            logMsgs.toString()
        )

        // Причина отказа видна UI — молчаливый FAILED неинформативен (F-z62).
        assertEquals(
            "файл больше предела (64 МБ)",
            controller.transferRejections()[rejected.transferId]
        )

        // Чужое событие прогресса не возвращает отвергнутую передачу в приём.
        gateway.emitEvent(
            CoreEventRecord.MediaTransferProgress(
                transferIdBytes32 = RoomOpsCodec.hexToBytes(transferIdHex),
                mediaIdBytes32 = RoomOpsCodec.hexToBytes("ab".repeat(32)),
                receivedChunks = 5,
                totalChunks = 2000,
                statusString = "RECEIVING"
            )
        )
        delay(300)
        assertEquals(
            spider.chat.domain.MediaStatus.FAILED,
            controller.mediaTransfers().single().status
        )
    }

    // Диалог подписан на токен обновления (remember(token) в RoomDialogScreen):
    // без инкремента на входящем конверте открытый диалог не показывал бы чужие
    // сообщения — список снимался один раз при входе.
    @Test
    fun incomingEnvelopeBumpsMessagesRefreshToken() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository,
            RealTransportRepository(gateway, verifier = allowAllVerifier),
            gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        val before = controller.messagesRefreshToken()
        gateway.emitEvent(
            CoreEventRecord.EnvelopeReceived(
                RoomOpsCodec.hexToBytes(room),
                foreignEnvelopeRaw("bb".repeat(32), room)
            )
        )
        delay(300)

        assertTrue(
            controller.messagesRefreshToken() > before,
            "входящий конверт обязан будить диалог"
        )
        assertEquals(1, controller.messages(room).size)
    }

    // Подтверждение доставки ядром меняет статус пузыря («отправлено» -> «доставлено»):
    // открытый диалог подписан на токен обновления, поэтому ack обязан его будить,
    // иначе статус застывает до следующего входящего конверта (класс ffdbcd5).
    @Test
    fun deliveryAckBumpsMessagesRefreshToken() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        controller.send(room, "привет")
        val before = controller.messagesRefreshToken()
        gateway.emitEvent(
            CoreEventRecord.DeliveryAckReceived(RoomOpsCodec.hexToBytes(room), seqU64 = 0L)
        )
        delay(300)

        assertTrue(
            controller.messagesRefreshToken() > before,
            "ack доставки обязан будить диалог"
        )
        val message = controller.messages(room).first()
        assertTrue(message.delivery is MessageDelivery.Delivered, message.delivery.toString())
        // Доставленная запись уходит из SENDING в SENT: иначе следующий старт ядра
        // вернул бы её в очередь и отправил заново (дефект зоны, паритет с desktop).
        assertTrue(
            repository.outboxByState(OutboxState.SENT).isNotEmpty(),
            "ack обязан переводить запись outbox в SENT"
        )
        assertTrue(
            repository.outboxByState(OutboxState.SENDING).isEmpty(),
            "в SENDING не должно оставаться доставленных записей"
        )
    }

    // F-z91 (гейт Ф6): клиентское хранилище само прюнит доставленные записи лога —
    // после ack'ов выше водяного знака вытесненные записи удаляются, свежие хранятся.
    @Test
    fun ackTriggersRetentionPruneOfDeliveredLog() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } },
            retentionPolicy = RetentionPolicy(maxDeliveredPerAuthor = 2)
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        repeat(5) { i -> controller.send(room, "msg-$i") }
        val authorHex = RoomOpsCodec.bytesToHex(ByteArray(32) { 0x7a })
        // Подтверждаем доставку всех пяти — водяной знак поднят до seq=4.
        repeat(5) { seq ->
            gateway.emitEvent(
                CoreEventRecord.DeliveryAckReceived(RoomOpsCodec.hexToBytes(room), seqU64 = seq.toLong())
            )
            delay(60)
        }
        delay(300)

        assertEquals(
            null,
            repository.envelope(authorHex, 0L),
            "вытесненная доставленная запись обязана быть удалена прюнингом"
        )
        assertTrue(
            repository.envelope(authorHex, 4L) != null,
            "свежая доставленная запись обязана остаться"
        )
        assertTrue(
            repository.envelope(authorHex, 3L) != null,
            "вторая свежая запись в пределах лимита тоже остаётся"
        )
    }

    // Дренаж outbox помечает ушедшие записи доставленными — тот же статус пузыря,
    // тот же токен обновления: без него «доставлено» не видно после повтора.
    @Test
    fun resendPendingOutboxBumpsMessagesRefreshToken() = runBlocking {
        val gateway = FakeCoreGateway().apply {
            sendResult = DomainResult.Error(CoreError.Transport.NoRoute("нет пиров"))
        }
        val controller = RoomController(
            repo(), RealTransportRepository(gateway, verifier = allowAllVerifier), gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } }
        )

        controller.send(room, "привет")
        gateway.sendResult = DomainResult.Success(Unit)
        val before = controller.messagesRefreshToken()
        controller.resendPendingOutbox(System.currentTimeMillis())

        assertTrue(
            controller.messagesRefreshToken() > before,
            "повтор дренажа обязан будить диалог"
        )
    }

    // Вторая линия проверки подписи на приёмном пути (C1): со своим верификатором
    // конверт с неверной подписью автора не попадает ни в лог, ни в состояние.
    @Test
    fun incomingEnvelopeWithBadSignatureIsRejectedByOwnVerifier() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val rejecting = SignatureVerifier { _, _, _ -> false }
        val controller = RoomController(
            repository,
            FakeTransportRepository(),
            gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } },
            signatureVerifier = rejecting
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        gateway.emitEvent(
            CoreEventRecord.EnvelopeReceived(
                RoomOpsCodec.hexToBytes(room),
                foreignEnvelopeRaw("bb".repeat(32), room)
            )
        )
        delay(300)

        assertTrue(
            repository.envelopesOfRoom(room).isEmpty(),
            "конверт с непрошедшей подписью не пишется в лог"
        )
    }

    // Служебный путь без своего верификатора: структурный разбор (транспорт уже
    // проверил подпись до эмиссии) — поведение прежнее, регресса нет.
    @Test
    fun incomingEnvelopeWithoutOwnVerifierUsesStructuralParse() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository,
            FakeTransportRepository(),
            gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        gateway.emitEvent(
            CoreEventRecord.EnvelopeReceived(
                RoomOpsCodec.hexToBytes(room),
                foreignEnvelopeRaw("bb".repeat(32), room)
            )
        )
        delay(300)

        assertEquals(1, controller.messages(room).size)
    }

    // Падение отправки исключением не убивает цикл дренажа (Fz77): общий
    // OutboxRetryLoop исключений не ловит, поэтому проход гасится в клиенте и
    // запись остаётся в очереди до следующего тика.
    @Test
    fun guardedDrainOnceSurvivesThrowingTransport() = runBlocking {
        val repository = repo()
        val controller = RoomController(repository, ThrowingTransport(), logDebug = { _, _ -> })

        // Запись уже стоит в очереди (доставка не удалась ранее): дренаж на падающем
        // транспорте бросает исключение внутри.
        repository.enqueueOutbox(
            room,
            foreignEnvelopeRaw("bb".repeat(32), room),
            System.currentTimeMillis()
        )
        assertEquals(1, repository.outboxByState(OutboxState.PENDING).size)

        // Без защиты этот вызов бросил бы исключение из цикла retry.
        val report = controller.guardedDrainOnce(System.currentTimeMillis())
        assertTrue(report.awaitingAck.isEmpty(), "исключение не маскируется под успех")

        // Запись осталась в очереди — следующий тик попробует снова.
        assertEquals(
            1,
            repository.outboxByState(OutboxState.PENDING).size,
            "конверт обязан остаться в очереди после сбоя"
        )
    }
    @Test
    fun sendAttachmentMediaRefEmptyFileHasNoChunksAndNoHash() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = runBlocking { controller.sendAttachment(room, "пусто.bin", 0L) }

        assertTrue(result is SendStatus.Queued)
        val decoded = RoomOpsCodec.decodeMediaRef(repository.envelopesOfRoom(room).single().payloadBytes)
        decoded as DomainResult.Success
        val op = decoded.value as MediaRefOp
        assertEquals(0, op.totalChunks, "пустой файл не даёт чанков")
        assertNull(op.finalHashHex, "без прочитанного содержимого хеш не выдумывается")
    }

    // После ошибки channelSend конверт остаётся в outbox (PENDING); при
    // восстановлении шлюза (появились пиры) resendPendingOutbox отправляет его повторно.
    @Test
    fun resendPendingOutboxDeliversAfterGatewayRecovers() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway().apply {
            sendResult = DomainResult.Error(CoreError.Transport.NoRoute("нет пиров"))
        }
        val controller = RoomController(repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway, { _, _ -> })

        val first = controller.send(room, "привет")
        // NoRoute в пределах срока SF — запись «ждёт» (Queued), не Failed.
        assertTrue(first is SendStatus.Queued)
        assertEquals(1, gateway.sentEnvelopes.size)

        // Ядро восстановилось: channelSend успешно.
        gateway.sendResult = DomainResult.Success(Unit)
        val report = controller.resendPendingOutbox(System.currentTimeMillis())

        assertEquals(1, report.awaitingAck.size)
        assertEquals(2, gateway.sentEnvelopes.size)
        val message = controller.messages(room).single()
        assertTrue(message.delivery is MessageDelivery.Sent)
    }

    // Доказательство отправки для гейта Ф3 (шаг 8): повтор outbox обязан писать в лог
    // строку «deliver: ... sent ok» — гейт ищет именно её в logcat отправителя.
    @Test
    fun resendPendingOutboxLogsSentOkForGateProof() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway().apply {
            sendResult = DomainResult.Error(CoreError.Transport.NoRoute("нет пиров"))
        }
        val controller = RoomController(
            repo(), RealTransportRepository(gateway, verifier = allowAllVerifier), gateway,
            { _, msg -> logMsgs += msg }
        )

        controller.send(room, "привет")
        gateway.sendResult = DomainResult.Success(Unit)
        controller.resendPendingOutbox(System.currentTimeMillis())

        assertTrue(
            logMsgs.any { it.contains("deliver: room=$room seq=0 sent ok outbox=") },
            logMsgs.toString()
        )
    }

    // Гейт Ф3 делает force-stop + перезапуск между шагами: запись outbox, оставшаяся
    // в SENDING, после рестарта должна вернуться в очередь и быть доставленной.
    @Test
    fun coreStartRecoversInterruptedOutboxEntries() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway, { _, _ -> })

        controller.send(room, "привет")
        // После прямой отправки запись уже в SENDING (байты ушли в ядро) — так она
        // и остаётся после убийства процесса на середине отправки.
        val stuckId = repository.outboxByState(OutboxState.SENDING).single().id

        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))

        assertTrue(repository.outboxByState(OutboxState.SENDING).isEmpty())
        assertEquals(1, repository.outboxByState(OutboxState.PENDING).size)
        val report = controller.resendPendingOutbox(System.currentTimeMillis())
        assertEquals(1, report.awaitingAck.size)
    }

    @Test
    fun sendAttachmentEmptyNameErrorNoRecord() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val result = runBlocking { controller.sendAttachment(room, "", 100) }

        assertTrue(result is SendStatus.Failed)
        assertEquals("без имени файла", (result as SendStatus.Failed).message)
        assertTrue(repository.envelopesOfRoom(room).isEmpty())
    }

    @Test
    fun sendModerationEnvelopeRoleConverter0x06ViaRoomOpsCodec() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val target = "aa".repeat(32)
        val payload = RoomOpsCodec.encodeRole(RoleOp(target, RoomRole.ADMIN))
        val result = runBlocking { controller.sendModerationEnvelope(room, EnvelopeType.ROLE.code, payload) }

        assertTrue(result is SendStatus.Queued)

        val stored = repository.envelopesOfRoom(room).single()
        assertEquals(EnvelopeType.ROLE.code, stored.typeCode)
        assertEquals(RoomController.DEMO_AUTHOR_KEY_HEX, stored.authorKeyHex)
        when (val decoded = RoomOpsCodec.decodeRole(stored.payloadBytes)) {
            is DomainResult.Success -> assertEquals(
                RoleOp(target, RoomRole.ADMIN),
                decoded.value
            )
            is DomainResult.Error -> throw AssertionError(decoded.error.message)
        }
    }

    @Test
    fun saveVoiceMessageWithoutFileRejectsMediaChunksEmpty() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })

        val saved = controller.saveVoiceMessage(
            VoiceMessage(
                id = "v1",
                roomIdHex = room,
                path = "/нет/такого/файла.m4a",
                durationMs = 500,
                sizeBytes = 10,
                timestampMs = 1000
            )
        )

        assertNull(saved)
        assertTrue(controller.voiceMessages(room).isEmpty())
        assertTrue(repository.mediaChunksOf("v1").isEmpty())
    }

    @Test
    fun voiceMessageSavedThroughControllerAndReadByRoom() {
        val repository = repo()
        val controller = RoomController(repository, logDebug = { _, _ -> })
        val temp = File.createTempFile("spider-rc-voice-", ".m4a").apply {
            deleteOnExit()
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        val saved = controller.saveVoiceMessage(
            VoiceMessage(
                id = "v2",
                roomIdHex = room,
                path = temp.absolutePath,
                durationMs = 7000,
                sizeBytes = 0,
                timestampMs = 2000
            )
        ) ?: error("voice message not saved")

        assertEquals(temp.absolutePath, saved.path)
        assertEquals(4L, saved.sizeBytes)

        val byRoom = controller.voiceMessages(room)
        assertEquals(1, byRoom.size)
        val stored = byRoom.single()!!
        assertEquals("v2", stored.id)
        assertEquals(7000L, stored.durationMs)
    }

    // По умолчанию контроллер ищет детерминированный транспортный ключ desktop стенда A5
    // (а не старую константу «33»×32), поэтому peer lookup находитсяdesktop сразу.
    @Test
    fun desktopPeerKeyDefaultIsStandKey() {
        val controller = RoomController(repo(), logDebug = { _, _ -> })
        assertEquals(
            "cc51f22a5a4d47eb07be45cbaa5310dedae3e87a6e3732fde4f508170a518d91",
            controller.desktopPeerKeyHex
        )
    }

    // Ошибка announce пишется в лог с причиной из core_last_error_reason, а не с пустой строкой.
    @Test
    fun announceFailureLogsCoreErrorReason() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway().apply {
            announceResult = DomainResult.Error(CoreError.Transport.NoRoute(""))
            lastErrorReason = "нет маршрута к bootstrap-узлу"
        }
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg },
            announceDelayMs = 0
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(600)
        assertTrue(
            logMsgs.any { it.contains("announce failed: нет маршрута к bootstrap-узлу") },
            logMsgs.toString()
        )
    }

    // Ошибка peerLookup пишется в лог с причиной из core_last_error_reason.
    @Test
    fun peerLookupFailureLogsCoreErrorReason() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway().apply {
            lookupResult = DomainResult.Error(CoreError.Transport.NoRoute(""))
            lastErrorReason = "пир не найден в DHT"
        }
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg },
            announceDelayMs = 0
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(4500)
        assertTrue(
            logMsgs.any { it.contains("peer lookup desktop: пир не найден в DHT") },
            logMsgs.toString()
        )
    }

    // Ошибка channelSend с пустым сообщением — причина берётся из core_last_error_reason,
    // в лог уходит непустая причина (статус записи при этом — «ждёт» в пределах срока SF).
    @Test
    fun deliverEmptyTransportErrorFallsBackToCoreLastErrorReason() {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway().apply {
            sendResult = DomainResult.Error(CoreError.Transport.NoRoute(""))
            lastErrorReason = "нет пиров в routing table"
        }
        val controller = RoomController(
            repo(), RealTransportRepository(gateway, verifier = allowAllVerifier), gateway,
            { _, msg -> logMsgs += msg }
        )
        val result = controller.send(room, "привет")
        assertTrue(result is SendStatus.Queued)
        assertTrue(
            logMsgs.any { it.contains("send error: транспорт: нет пиров в routing table") },
            logMsgs.toString()
        )
        val message = controller.messages(room).single()
        assertEquals(MessageDelivery.Sent, message.delivery)
        assertTrue(message.sfWaiting)
    }

    // Ack по записи, ушедшей в STORE_FORWARD, снимает «ждёт офлайн-доставки» и ставит
    // «доставлено» (delivery-status.md §5: подпись сменяется по ack после реконнекта).
    @Test
    fun ackClearsSfWaitingAndMarksDelivered() {
        val repository = repo()
        val controller = RoomController(repository, FailingTransport(), logDebug = { _, _ -> })

        runBlocking { controller.send(room, "привет") }
        val seq = controller.messages(room).single().seq
        assertTrue(controller.messages(room).single().sfWaiting)

        controller.onDeliveryAck(
            CoreEventRecord.DeliveryAckReceived(
                roomIdBytes32 = RoomOpsCodec.hexToBytes(room),
                seqU64 = seq
            )
        )
        val message = controller.messages(room).single()
        assertTrue(message.delivery is MessageDelivery.Delivered)
        assertFalse(message.sfWaiting, "после ack пузырь не «ждёт» больше")
    }

    // F-07: авторский ключ берётся из API ядра (идентичность), а не из демо-константы —
    // ядро перезаписывает авторский ключ исходящего конверта ключом личности.
    @Test
    fun authorKeyComesFromCoreIdentity() = runBlocking {
        val repository = repo()
        val identityKey = ByteArray(32) { 0x7a }
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, FakeTransportRepository(), gateway,
            { _, _ -> },
            identityProvider = { identityKey }
        )

        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)
        assertEquals(RoomOpsCodec.bytesToHex(identityKey), controller.authorKeyHex)

        controller.send(room, "привет")
        val stored = repository.envelopesOfRoom(room).single()
        assertEquals(RoomOpsCodec.bytesToHex(identityKey), stored.authorKeyHex)
    }

    // F-07: без идентичности (тестовая среда без нативной библиотеки) автор остаётся
    // демо-ключом — прежнее поведение сохраняется.
    @Test
    fun authorKeyStaysDemoWithoutIdentity() {
        val controller = RoomController(repo(), logDebug = { _, _ -> })
        assertEquals(RoomController.DEMO_AUTHOR_KEY_HEX, controller.authorKeyHex)
    }

    // F-07: эхо своего конверта из ядра (тот же автор и seq, подпись ядра) не должно
    // дописываться в хранилище вторым экземпляром — иначе сообщение видно дважды.
    @Test
    fun ownEnvelopeEchoIsNotStoredTwice() = runBlocking {
        val repository = repo()
        val logMsgs = mutableListOf<String>()
        val identityKey = ByteArray(32) { 0x7a }
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway,
            { _, msg -> logMsgs += msg },
            identityProvider = { identityKey }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        controller.send(room, "привет")
        assertEquals(1, repository.envelopesOfRoom(room).size)

        // Эхо ядра: тот же автор/seq/payload, но байты другие — подпись поставлена ядром.
        val stored = repository.envelopesOfRoom(room).single()
        val signedEcho = coreSignedCopy(stored.rawBytes)
        gateway.emitEvent(CoreEventRecord.EnvelopeReceived(RoomOpsCodec.hexToBytes(room), signedEcho))
        delay(300)

        assertEquals(1, repository.envelopesOfRoom(room).size)
        assertTrue(
            logMsgs.any { it.contains("своё эхо") && it.contains("seq=0") },
            logMsgs.toString()
        )
    }

    // F-07: конверт другого автора по-прежнему дописывается — защита от эха не глотает
    // чужие сообщения.
    @Test
    fun foreignEnvelopeIsStillStored() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, RealTransportRepository(gateway, verifier = allowAllVerifier), gateway,
            { _, _ -> },
            identityProvider = { ByteArray(32) { 0x7a } }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        delay(50)

        // Свой конверт и конверт чужого автора с тем же seq.
        controller.send(room, "привет")
        val foreignRaw = foreignEnvelopeRaw("bb".repeat(32), room)
        gateway.emitEvent(CoreEventRecord.EnvelopeReceived(RoomOpsCodec.hexToBytes(room), foreignRaw))
        delay(300)

        assertEquals(2, repository.envelopesOfRoom(room).size)
    }

    // Инфра-узел (bootstrap/relay) из конфигурации сети: PeerConnected с его ключом —
    // это соединение с DHT-узлом, а не диалог клиентов. В счётчик пиров такое
    // соединение не идёт, иначе «пиры: 1» маскирует отсутствие связи клиентов.
    @Test
    fun infraPeerConnectedIsNotCountedAsClient() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg }
        )
        // PeerId стенда (проверен декодированием base58 -> 32 байта после префикса).
        val infraAddr = "/ip4/10.0.2.2/tcp/39823/p2p/12D3KooWD9NvCJC9RexFfKYFVf3hWuyAFJ81XbGC4C8VGaK9ngBW"
        controller.coreStart(
            CoreConfigRecord(listOf(infraAddr), emptyList(), emptyList())
        )

        val infraKey = RoomOpsCodec.hexToBytes(
            "3171f1774b2e3b321cb376a66a3f13b051bb9b3458756394d6a192852e221b65"
        )
        gateway.emitEvent(CoreEventRecord.PeerConnected(infraKey))
        delay(300)

        assertTrue(
            controller.connectedPeers.value.isEmpty(),
            controller.connectedPeers.value.toString()
        )
        assertTrue(logMsgs.any { it.contains("(инфра-узел)") }, logMsgs.toString())
    }

    // Подключение и отключение пира ведут connectedPeers: UI показывает «пиры: N» —
    // без снятия пира счётчик застывает навсегда.
    @Test
    fun peerDisconnectedRemovesPeerFromConnectedPeers() = runBlocking {
        val gateway = FakeCoreGateway()
        val controller = RoomController(repo(), FakeTransportRepository(), gateway, { _, _ -> })
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))

        val peerKey = ByteArray(32) { 0x42 }
        gateway.emitEvent(CoreEventRecord.PeerConnected(peerKey))
        delay(300)
        assertEquals(setOf(RoomOpsCodec.bytesToHex(peerKey)), controller.connectedPeers.value)

        gateway.emitEvent(CoreEventRecord.PeerDisconnected(peerKey))
        delay(300)
        assertTrue(
            controller.connectedPeers.value.isEmpty(),
            controller.connectedPeers.value.toString()
        )
    }

    // Терминальные failed возвращаются в очередь по подключении клиентского пира
    // (F-z101): сообщение не теряется молча — после reconnect запись снова pending.
    @Test
    fun peerConnectedRequeuesFailedOutboxEntries() = runBlocking {
        val repository = repo()
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        // Запись отбыла в failed по потолку попыток, пока пир был офлайн.
        val status = controller.send(room, "пока пир был офлайн")
        assertTrue(status is SendStatus.Queued)
        val outboxId = (status as SendStatus.Queued).outboxId
        repository.updateOutboxState(outboxId, OutboxState.FAILED, System.currentTimeMillis())
        assertEquals(1, repository.outboxByState(OutboxState.FAILED).size)

        gateway.emitEvent(CoreEventRecord.PeerConnected(ByteArray(32) { 0x42 }))
        delay(300)

        assertTrue(
            repository.outboxByState(OutboxState.FAILED).isEmpty(),
            "failed не должен оставаться терминальным после reconnect"
        )
        assertTrue(
            repository.outboxByState(OutboxState.PENDING).any { it.id == outboxId },
            "запись должна вернуться в очередь"
        )
        assertTrue(logMsgs.any { it.startsWith("outbox failed requeued:") }, logMsgs.toString())
    }

    // Состояние канала ядра логируется, «dm-established» отмечает установленную сессию:
    // без неё получатель не расшифровывает кадр, клиент должен её дождаться.
    @Test
    fun channelStateDmEstablishedIsLoggedAndTracked() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg },
            announceDelayMs = 0
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        // Транспортные состояния приходят с пустым room_id — как шлёт ядро.
        gateway.emitEvent(CoreEventRecord.ChannelStateChanged(ByteArray(0), "dm-established"))
        delay(500)
        assertTrue(
            logMsgs.any { it.contains("channel state: room=core state=dm-established") },
            logMsgs.toString()
        )
        assertTrue(logMsgs.any { it.startsWith("dm-established:") }, logMsgs.toString())
        assertTrue(controller.dmSessions.value.isNotEmpty(), controller.dmSessions.value.toString())
    }

    // Состояние канала с room_id попадает в метки каналов для UI.
    @Test
    fun channelStateWithRoomIsTrackedInChannelStates() = runBlocking {
        val gateway = FakeCoreGateway()
        val controller = RoomController(repo(), FakeTransportRepository(), gateway, { _, _ -> })
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(CoreEventRecord.ChannelStateChanged(RoomOpsCodec.hexToBytes(room), "open"))
        delay(500)
        assertEquals("open", controller.channelStates.value[room])
        assertTrue(controller.dmSessions.value.isEmpty(), controller.dmSessions.value.toString())
    }

    // Операции связки устройств (C2/F-z53): ядро принимает грант на общем пути приёма
    // и отдаёт его меткой состояния канала — клиент обязан показать обмен, а не только логировать.
    @Test
    fun deviceLinkGrantStateBecomesNotice() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg },
            announceDelayMs = 0
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.ChannelStateChanged(
                RoomOpsCodec.hexToBytes(room),
                RoomController.DEVICE_LINK_GRANT_STATE
            )
        )
        delay(500)
        val notices = controller.deviceLinkNotices.value
        assertEquals(1, notices.size)
        assertEquals(room, notices[0].roomIdHex)
        assertEquals(DeviceLinkKind.GRANT, notices[0].kind)
        assertTrue(
            logMsgs.any { it.startsWith("device-link:") },
            logMsgs.toString()
        )
    }

    // Запечатанный ответ сопряжения — та же метка состояния канала, отдельный вид.
    @Test
    fun deviceLinkReplyStateBecomesNotice() = runBlocking {
        val gateway = FakeCoreGateway()
        val controller = RoomController(repo(), FakeTransportRepository(), gateway, { _, _ -> })
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.ChannelStateChanged(
                RoomOpsCodec.hexToBytes(room),
                RoomController.DEVICE_LINK_REPLY_STATE
            )
        )
        delay(500)
        val notices = controller.deviceLinkNotices.value
        assertEquals(1, notices.size)
        assertEquals(DeviceLinkKind.REPLY, notices[0].kind)
    }

    // Отказ приёма конверта (C7): причина по коду типа из реестра ядра видна в
    // диагностике клиента, а не остаётся только в логе.
    @Test
    fun typedRejectionBecomesNoticeWithReason() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg },
            announceDelayMs = 0
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.ChannelStateChanged(
                RoomOpsCodec.hexToBytes(room),
                "e2ee-rejected:UnknownType(тип 0x15 (pin) не ратифицирован контрактом C3)"
            )
        )
        delay(500)
        val notices = controller.envelopeRejections.value
        assertEquals(1, notices.size)
        assertEquals(room, notices[0].roomIdHex)
        assertEquals("UnknownType", notices[0].rejection.code)
        assertTrue(notices[0].rejection.reason!!.contains("pin"), notices[0].rejection.reason)
        assertTrue(
            logMsgs.any { it.startsWith("envelope rejected:") && it.contains("pin") },
            logMsgs.toString()
        )
    }

    // Обычные состояния канала отказами приёма не считаются.
    @Test
    fun ordinaryChannelStatesAreNotRejectionNotices() = runBlocking {
        val gateway = FakeCoreGateway()
        val controller = RoomController(repo(), FakeTransportRepository(), gateway, { _, _ -> })
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(CoreEventRecord.ChannelStateChanged(RoomOpsCodec.hexToBytes(room), "open"))
        delay(500)
        assertTrue(controller.envelopeRejections.value.isEmpty())
    }

    // Прочие состояния канала операцией связки не считаются.
    @Test
    fun otherChannelStatesAreNotDeviceLinkNotices() = runBlocking {
        val gateway = FakeCoreGateway()
        val controller = RoomController(repo(), FakeTransportRepository(), gateway, { _, _ -> })
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.ChannelStateChanged(RoomOpsCodec.hexToBytes(room), "open")
        )
        delay(500)
        assertTrue(controller.deviceLinkNotices.value.isEmpty())
    }

    // События медиа и звонков ядра не теряются молча (F-39 аудита): desktop их
    // маппит и логирует — Android обязан поступать так же, иначе прогресс
    // передачи и состояния сессии невидимы при подключении слоёв.
    @Test
    fun mediaAndCallEventsAreLogged() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.MediaTransferProgress(
                transferIdBytes32 = ByteArray(32) { 0x01 },
                mediaIdBytes32 = ByteArray(32) { 0x02 },
                receivedChunks = 3,
                totalChunks = 10,
                statusString = "RECEIVING"
            )
        )
        gateway.emitEvent(
            CoreEventRecord.CallSessionStateChanged(
                sessionIdBytes32 = ByteArray(32) { 0x03 },
                stateCode = 0x02,
                participants = listOf("aa", "bb"),
                updatedAtMs = 1_700_000_000_000L
            )
        )
        delay(500)
        assertTrue(
            logMsgs.any {
                it.startsWith("media progress:") && it.contains("chunks=3/10") &&
                    it.contains("status=RECEIVING")
            },
            logMsgs.toString()
        )
        assertTrue(
            logMsgs.any { it.startsWith("call state:") && it.contains("participants=2") },
            logMsgs.toString()
        )
    }

    // Приёмная половина медиа-слоя: прогресс передачи пишется в media_transfers
    // хранилища общим MediaTransferStateTracker — UI и докачка читают запись,
    // а не состояние в памяти клиента (падение на F-32/F-36-расхождение).
    @Test
    fun mediaTransferProgressIsStoredInMediaTransfers() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repository, FakeTransportRepository(), gateway,
            { _, _ -> }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.MediaTransferProgress(
                transferIdBytes32 = ByteArray(32) { 0x01 },
                mediaIdBytes32 = ByteArray(32) { 0x02 },
                receivedChunks = 3,
                totalChunks = 10,
                statusString = "RECEIVING"
            )
        )
        delay(500)
        val transfers = controller.mediaTransfers()
        assertEquals(1, transfers.size, transfers.toString())
        val record = transfers.single()
        assertEquals("01".repeat(32), record.transferId)
        assertEquals("02".repeat(32), record.mediaId)
        assertEquals(3, record.receivedChunks)
        assertEquals(10, record.totalChunks)
        assertEquals(spider.chat.domain.MediaStatus.RECEIVING, record.status)

        // Поток для UI отдаёт ту же запись — экран не опрашивает хранилище.
        assertEquals(transfers.map { it.transferId }, controller.mediaTransfersFlow.value.map { it.transferId })

        // Повторное событие той же передачи обновляет запись, а не плодит дубль.
        gateway.emitEvent(
            CoreEventRecord.MediaTransferProgress(
                transferIdBytes32 = ByteArray(32) { 0x01 },
                mediaIdBytes32 = ByteArray(32) { 0x02 },
                receivedChunks = 10,
                totalChunks = 10,
                statusString = "RECEIVED"
            )
        )
        delay(500)
        val updated = controller.mediaTransfers().single()
        assertEquals(10, updated.receivedChunks)
        assertEquals(spider.chat.domain.MediaStatus.RECEIVED, updated.status)
        assertEquals(1, controller.mediaTransfersFlow.value.size)
    }

    // prev_hash цепочки автора — по спеке §4 (F-S43 аудита): SHA-256 канонических
    // байт предыдущей записи БЕЗ signature (общий EnvelopeChain). Прежняя копия
    // формулы «sha256(rawBytes)» включает signature и расходится со спекой —
    // конформантный валидатор обязан отвергать такие записи.
    @Test
    fun prevHashFollowsSpecCanonicalBytesWithoutSignature() {
        val repository = repo()
        val controller = RoomController(repository, FakeTransportRepository(), null, { _, _ -> })
        controller.send(room, "первая")
        controller.send(room, "вторая")
        val author = RoomController.DEMO_AUTHOR_KEY_HEX
        val first = requireNotNull(repository.envelope(author, 0))
        val second = requireNotNull(repository.envelope(author, 1))
        // Первая запись автора — нули (C1).
        assertEquals(RoomOpsCodec.bytesToHex(ByteArray(32)), first.prevHashHex)
        // Вторая — хеш канонических байт первой без signature.
        assertEquals(
            RoomOpsCodec.bytesToHex(requireNotNull(EnvelopeChain.prevHashOf(first.rawBytes))),
            second.prevHashHex
        )
        // И НЕ хеш сырых байт со signature (старая неверная формула).
        assertNotEquals(
            RoomOpsCodec.bytesToHex(MessageDigest.getInstance("SHA-256").digest(first.rawBytes)),
            second.prevHashHex
        )
    }

    // --- Сценарий Ф4 (tests/e2e/room-moderation): контракт маркеров гейта ---

    // Вход в комнату печатает маркер точного формата гейта «room joined <hex>».
    @Test
    fun joinRoomLogsRoomJoinedMarker() {
        val logMsgs = mutableListOf<String>()
        val controller = RoomController(repo(), FakeTransportRepository(), null, { _, msg -> logMsgs += msg })

        val joined = controller.joinRoom(room)

        assertTrue(joined)
        assertTrue(logMsgs.any { it == "room joined $room" }, logMsgs.toString())
    }

    // Повторный вход маркер не дублирует: сценарий гейта считает строки в логе.
    @Test
    fun joinRoomTwiceDoesNotDuplicateMarker() {
        val logMsgs = mutableListOf<String>()
        val controller = RoomController(repo(), FakeTransportRepository(), null, { _, msg -> logMsgs += msg })

        controller.joinRoom(room)
        controller.joinRoom(room)

        assertEquals(1, logMsgs.count { it == "room joined $room" })
    }

    // Операция модерации ушла в лог комнаты — маркер «moderation sent type=0xNN target=<hex>».
    @Test
    fun moderateLogsModerationSentMarker() {
        val logMsgs = mutableListOf<String>()
        val controller = RoomController(repo(), FakeTransportRepository(), null, { _, msg -> logMsgs += msg })
        val target = "ab".repeat(32)

        val status = runBlocking { controller.moderate(room, ModerationAction.Mute(60_000L), target) }

        assertTrue(status is SendStatus.Queued)
        assertTrue(
            logMsgs.any { it == "moderation sent type=0x11 target=$target" },
            logMsgs.toString()
        )
    }

    // Операция на себя — отказ: иначе клиент глушил бы сам себя из сценария.
    @Test
    fun moderateRefusesSelfTarget() {
        val controller = RoomController(repo(), FakeTransportRepository(), null, { _, _ -> })

        val status = runBlocking {
            controller.moderate(room, ModerationAction.Mute(60_000L), RoomController.DEMO_AUTHOR_KEY_HEX)
        }

        assertTrue(status is SendStatus.Failed)
    }

    // Приём чужой операции модерации печатает «moderation applied»: цель
    // декодируется кодеком домена, а не берётся из сырых байт payload.
    @Test
    fun incomingMuteEnvelopeLogsModerationAppliedMarker() = runBlocking {
        val logMsgs = mutableListOf<String>()
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo(), FakeTransportRepository(), gateway,
            { _, msg -> logMsgs += msg }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        val moderatorKeyHex = "ab".repeat(32)
        val payload = RoomOpsCodec.encodeMute(
            MuteOp(RoomController.DEMO_AUTHOR_KEY_HEX, 60_000L, null)
        )
        val raw = Envelope.encode(
            Envelope(
                version = Envelope.VERSION,
                type = EnvelopeType.MUTE.code,
                roomId = RoomOpsCodec.hexToBytes(room),
                authorKey = RoomOpsCodec.hexToBytes(moderatorKeyHex),
                seq = 0L,
                prevHash = ByteArray(Envelope.KEY_SIZE),
                timestampMs = 1_700_000_000_000L,
                payload = payload,
                signature = ByteArray(Envelope.SIGNATURE_SIZE) { 0x11 }
            )
        )
        gateway.emitEvent(CoreEventRecord.EnvelopeReceived(RoomOpsCodec.hexToBytes(room), raw))
        delay(500)
        assertTrue(
            logMsgs.any {
                it == "moderation applied type=0x11 target=${RoomController.DEMO_AUTHOR_KEY_HEX}"
            },
            logMsgs.toString()
        )
    }

    // Состав комнаты по общему движку: JOIN-конверт участника делает его членом —
    // цели операций сценария берутся из этого состава.
    @Test
    fun roomMembersIncludesJoinedAuthor() {
        val repository = repo()
        appendRaw(
            repository, EnvelopeType.JOIN.code, moderatorKey, 0, 1_000L,
            RoomOpsCodec.encodeJoin(JoinOp(RoomOpsCodec.bytesToHex(moderatorKey)))
        )
        val controller = RoomController(repository, FakeTransportRepository(), null, { _, _ -> })

        assertEquals(
            listOf(RoomOpsCodec.bytesToHex(moderatorKey)),
            controller.roomMembers(room)
        )
    }

    // Статус доставки принадлежит отправителю: входящая запись другого автора с тем же
    // seq (дедуп лога по паре author_key, seq) своего статуса не наследует — иначе чужое
    // сообщение показывало бы наш пузырь «доставлено».
    @Test
    fun incomingMessageDoesNotInheritDeliveryStatus() = runBlocking {
        val repository = repo()
        val controller = RoomController(
            repository, FakeTransportRepository(), FakeCoreGateway(),
            { _, _ -> }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        val status = controller.send(room, "своё сообщение")
        assertTrue(status is SendStatus.Queued)

        // Запись другого автора с тем же seq=0 в той же комнате.
        repository.appendEnvelope(
            StoredEnvelope(
                authorKeyHex = "bb".repeat(32),
                seq = 0,
                version = Envelope.VERSION,
                typeCode = EnvelopeType.MESSAGE.code,
                roomIdHex = room,
                prevHashHex = "00".repeat(32),
                timestampMs = System.currentTimeMillis(),
                payloadBytes = "чужое сообщение".toByteArray(Charsets.UTF_8),
                signatureHex = "00".repeat(64),
                rawBytes = ByteArray(0)
            )
        )

        val messages = controller.messages(room)
        val mine = messages.first { it.outgoing }
        val theirs = messages.first { !it.outgoing }
        assertTrue(mine.delivery is MessageDelivery.Sent)
        assertNull(theirs.delivery)
    }

    // Причина отказа открытия канала остаётся доступной для маркера исхода
    // повторов сценария Ф4: «маркер есть» должен отличаться от «маркера без причины».
    @Test
    fun joinRoomKeepsFailureReasonForGiveUpMarker() = runBlocking {
        val repository = repo()
        val controller = RoomController(
            repository, ValidatingTransport(), FakeCoreGateway(),
            { _, _ -> }
        )
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        assertNull(controller.lastJoinFailureReason)

        // Комната не 32 байта — ядро отказывает детерминированно.
        assertFalse(controller.joinRoom("11".repeat(16)))
        assertNotNull(controller.lastJoinFailureReason)

        // Успешный вход причину снимает.
        assertTrue(controller.joinRoom(room))
        assertNull(controller.lastJoinFailureReason)
    }


    // Ретеншн вытесняет доставленные записи автора (§2): отправка следующего
    // сообщения не падает о отсутствующую предыдущую — prev_hash берётся из якоря
    // домена lastCanonicalHashOf, переживающего прюнинг (диспатч A3).
    @Test
    fun sendSurvivesRetentionOfPreviousRecord() {
        val repository = repo()
        val controller = RoomController(repository, FakeTransportRepository(), null, { _, _ -> })
        controller.send(room, "первая")
        controller.send(room, "вторая")
        val author = RoomController.DEMO_AUTHOR_KEY_HEX

        // Возрастной прюнинг вытесняет обе доставленные записи.
        repository.pruneDelivered(
            RetentionPolicy(maxAgeMs = 1_000L),
            nowMs = System.currentTimeMillis() + 10_000L
        )
        assertNull(repository.envelope(author, 0))

        // Счётчик автора продолжается (водяной знак ретеншна не трогает), а
        // prev_hash приходит из якоря — отправка успешна.
        val status = controller.send(room, "третья")
        assertTrue(status is SendStatus.Queued, status.toString())
    }

    // (замер A8 11:28: циклический отказ DHT-кворума при живом эмуляторе).
    @Test
    fun announceRetryCadenceTightensWhileNoPeers() {
        // Без пиров: удвоение до потолка 5 c и дальше не растёт.
        var delay = RoomController.ANNOUNCE_DELAY_MS
        val seen = mutableListOf<Long>()
        repeat(6) {
            delay = nextAnnounceDelayMs(delay, peersConnected = false)
            seen += delay
        }
        assertEquals(
            listOf(4_000L, 5_000L, 5_000L, 5_000L, 5_000L, 5_000L),
            seen
        )
        assertTrue(seen.all { it <= RoomController.ANNOUNCE_NO_PEER_MAX_MS })

        // С пирами на связи: прежний потолок 30 c.
        var withPeers = RoomController.ANNOUNCE_DELAY_MS
        repeat(6) { withPeers = nextAnnounceDelayMs(withPeers, peersConnected = true) }
        assertEquals(RoomController.ANNOUNCE_MAX_DELAY_MS, withPeers)
    }


    // Реальный транспорт (Фазы 5): FileTransferProgress несёт transfer_id и
    // счётчики без media_id, состояния — набор C5. Без своей ветви прогресс
    // уходил в else и передача в UI не была видна.
    @Test
    fun fileTransferProgressUpdatesTransferRecord() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway()
        val controller = RoomController(repository, FakeTransportRepository(), gateway, { _, _ -> })
        controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
        gateway.emitEvent(
            CoreEventRecord.FileTransferProgress(
                transferIdBytes32 = ByteArray(32) { 0x01 },
                indexU64 = 3L,
                totalU64 = 10L,
                stateString = "receiving"
            )
        )
        delay(500)
        val transfers = controller.mediaTransfers()
        assertEquals(1, transfers.size, transfers.toString())
        val record = transfers.single()
        assertEquals("01".repeat(32), record.transferId)
        assertEquals(3, record.receivedChunks)
        assertEquals(10, record.totalChunks)
        assertEquals(spider.chat.domain.MediaStatus.RECEIVING, record.status)
        // Завершение по имени набора C5 — RECEIVED, а не PENDING: fromName тут
        // не подходит («completed» vs RECEIVED), маппинг общий с доменом.
        gateway.emitEvent(
            CoreEventRecord.FileTransferProgress(
                transferIdBytes32 = ByteArray(32) { 0x01 },
                indexU64 = 10L,
                totalU64 = 10L,
                stateString = "completed"
            )
        )
        delay(500)
        val done = controller.mediaTransfers().single()
        assertEquals(spider.chat.domain.MediaStatus.RECEIVED, done.status)
    }


    // Отказ транспорта NoRoute — не потеря: конверт уже в outbox (§6 WAL) и уйдёт
    // повтором, когда маршрут появится. Первая отправка до подключения пира
    // выглядела как дефект доставки (замере A8: join-конверт -> 0x0101).
    @Test
    fun noRouteSendKeepsEnvelopeQueuedInOutbox() = runBlocking {
        val repository = repo()
        val gateway = FakeCoreGateway().apply {
            sendResult = DomainResult.Error(CoreError.Transport.NoRoute("нет пиров"))
        }
        val controller = RoomController(
            repository,
            RealTransportRepository(gateway, verifier = allowAllVerifier),
            gateway,
            { _, _ -> }
        )
        val result = controller.send(room, "привет")
        // NoRoute в пределах срока SF — запись «ждёт» (Queued), не Failed.
        assertTrue(result is SendStatus.Queued)
        // Запись осталась в очереди и ждёт маршрута — сообщение не потеряно.
        val pending = repository.outboxByState(spider.chat.domain.OutboxState.PENDING)
        assertEquals(1, pending.size)
        assertEquals(room, pending.single().roomIdHex)
    }


    // Прямая отправка переводит запись в SENDING: дренаж не должен забирать её
    // снова и отправлять конверт повторно (дефект зоны, паритет с desktop).
    @Test
    fun directSendKeepsEntryOutOfDrainQueue() {
        val repository = repo()
        val transport = FakeTransportRepository()
        val controller = RoomController(repository, transport, logDebug = { _, _ -> })

        controller.send(room, "привет")
        val sentBefore = transport.sentForChannel(ChannelHandle("ch_" + room)).size
        assertEquals(1, sentBefore)

        // Тик дренажа: в очереди нечего — конверт уже ушёл и ждёт ack.
        val report = controller.resendPendingOutbox(System.currentTimeMillis())
        assertTrue(report.awaitingAck.isEmpty(), report.toString())
        assertTrue(report.retried.isEmpty(), report.toString())
        assertTrue(report.gaveUp.isEmpty(), report.toString())
        assertEquals(sentBefore, transport.sentForChannel(ChannelHandle("ch_" + room)).size)
    }

// Дефект живого устройства (2026-12-01, SM-S936B): конверт, пришедший пока
// хранилище заперто PIN-экраном, ронял процесс —
// «java.lang.IllegalStateException: хранилище заперто» в applyReceivedEnvelope.
// Приёмный путь обязан буферизовать, а не валить приложение.
@Test
fun envelopeOnLockedStorageIsBufferedNotFatal() = runBlocking {
    val storage = LockableStorage(repo()).apply { sealedLock = true }
    val gateway = FakeCoreGateway()
    val logMsgs = mutableListOf<String>()
    val controller = RoomController(
        storage,
        RealTransportRepository(gateway, verifier = allowAllVerifier),
        gateway,
        { _, msg -> logMsgs += msg },
        identityProvider = { ByteArray(32) { 0x7a } }
    )
    controller.coreStart(CoreConfigRecord(emptyList(), emptyList(), emptyList()))
    delay(50)

    val raw = Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = EnvelopeType.MESSAGE.code,
            roomId = RoomOpsCodec.hexToBytes(room),
            authorKey = RoomOpsCodec.hexToBytes("bb".repeat(32)),
            seq = 0L,
            prevHash = ByteArray(Envelope.KEY_SIZE),
            timestampMs = 1_700_000_000_000L,
            payload = "пока заперто".toByteArray(),
            signature = ByteArray(Envelope.SIGNATURE_SIZE) { 0x11 }
        )
    )
    // Без гарда этот вызов бросал бы IllegalStateException из корутины события.
    gateway.emitEvent(CoreEventRecord.EnvelopeReceived(RoomOpsCodec.hexToBytes(room), raw))
    delay(300)

    assertTrue(logMsgs.any { it.contains("envelope buffered") }, logMsgs.toString())
    assertEquals(0, storage.envelopesOfRoom(room).size)

    // Разблокировка: буфер докачивается, конверт не потерян.
    storage.unlock()
    controller.onStorageUnlocked()
    delay(100)
    assertEquals(1, storage.envelopesOfRoom(room).size)
}

}

// Копия конверта с «подписью ядра»: те же автор/seq/payload, другие байты —
// так выглядит эхо своего конверта после sign_envelope_bytes в ядре (F-07).
private fun coreSignedCopy(raw: ByteArray): ByteArray {
    // Своя запись до подписи ядра — структурный разбор.
    val parsed = EnvelopeCodec.parseStructural(raw)
    require(parsed is EnvelopeCodec.ParseResult.Valid) { "ожидался валидный конверт" }
    val env = parsed.envelope
    return Envelope.encode(
        env.copy(
            authorKey = env.authorKey,
            signature = ByteArray(Envelope.SIGNATURE_SIZE) { 0x5a }
        )
    )
}

// Конверт чужого автора в той же комнате с seq=0 — проверка, что защита от эха
// не отбрасывает входящие сообщения других участников.
private fun foreignEnvelopeRaw(authorKeyHex: String, roomIdHex: String): ByteArray =
    Envelope.encode(
        Envelope(
            version = Envelope.VERSION,
            type = EnvelopeType.MESSAGE.code,
            roomId = RoomOpsCodec.hexToBytes(roomIdHex),
            authorKey = RoomOpsCodec.hexToBytes(authorKeyHex),
            seq = 0L,
            prevHash = ByteArray(Envelope.KEY_SIZE),
            timestampMs = 1_700_000_000_000L,
            payload = "чужое сообщение".toByteArray(),
            signature = ByteArray(Envelope.SIGNATURE_SIZE) { 0x11 }
        )
    )

// Синтетические конверты тестов зоны не несут настоящей подписи автора:
// приёмный путь проверяется отдельно (Ed25519VerifierTest), здесь верификатор
// разрешающий, иначе RoomController-тесты не прошли бы проверку C1.
private val allowAllVerifier = SignatureVerifier { _, _, _ -> true }

// Хранилище, которое ведёт себя как запечатанное до разблокировки (C6.3):
// locked=true, а запись конверта бросает IllegalStateException — ровно то, что
// делало SealedStorageRepository на живом устройстве.
private class LockableStorage(private val delegate: InMemoryStorageRepository) :
    StorageRepository by delegate {
    var sealedLock: Boolean = false

    override val locked: Boolean get() = sealedLock

    fun unlock() { sealedLock = false }

    override fun appendEnvelope(record: StoredEnvelope): EnvelopeAppend {
        if (sealedLock) throw IllegalStateException("хранилище заперто: сначала unlock(pin)")
        return delegate.appendEnvelope(record)
    }
}

    // Каденция повторов анонса: пока соединённых пиров нет, сеть ещё поднимается —
    // потолок backoffice ниже, иначе попытки расходились с окном появления связи
