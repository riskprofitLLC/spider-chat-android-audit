package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.android.data.VoicePlaybackStore
import spider.chat.android.platform.MIN_USABLE_RECORDING_MS
import spider.chat.android.platform.RecordingInterruption
import spider.chat.android.platform.RecordingOutcome
import spider.chat.android.platform.decideRecordingOutcome
import spider.chat.android.platform.reasonLabel
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEvent
import spider.chat.domain.DomainResult
import spider.chat.domain.EnvelopeType
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.MessageDelivery
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.TransportRepository
import spider.chat.ui.RecordedVoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// Робастность голосовых сообщений: прерывания записи завершаются или отказывают
// чисто, позиция воспроизведения переживает рестарт, отправка голоса идёт через
// тот же outbox/SF путь, что и текст.
class VoiceRobustnessTest {

    private val room = "11".repeat(32)
    private val peerAuthor = ByteArray(32) { 0x33 }
    private val peerAuthorHex = RoomOpsCodec.bytesToHex(peerAuthor)

    // --- 1. Прерывания записи: complete или clean fail с причиной для UI ---

    @Test
    fun interruptionsCompletePartialRecordingWhenBytesExist() {
        for (interruption in listOf(
            RecordingInterruption.INCOMING_CALL,
            RecordingInterruption.SCREEN_OFF,
            RecordingInterruption.PERMISSION_REVOKED
        )) {
            val outcome = decideRecordingOutcome(
                interruption, elapsedMs = MIN_USABLE_RECORDING_MS + 100, hasBytes = true
            )
            assertTrue(outcome is RecordingOutcome.Completed, "$interruption: частичная запись завершается")
            assertTrue((outcome as RecordingOutcome.Completed).partial)
        }
    }

    @Test
    fun interruptionsFailCleanlyWithoutBytesOrTooShort() {
        for (interruption in RecordingInterruption.entries) {
            val noBytes = decideRecordingOutcome(interruption, elapsedMs = 5_000, hasBytes = false)
            assertTrue(noBytes is RecordingOutcome.Failed, "$interruption без байтов — чистый отказ")
            assertEquals(reasonLabel(interruption), (noBytes as RecordingOutcome.Failed).reason)
            val tooShort = decideRecordingOutcome(interruption, elapsedMs = 10, hasBytes = true)
            assertTrue(tooShort is RecordingOutcome.Failed, "$interruption короче минимума — отказ")
        }
    }

    @Test
    fun lowStorageAlwaysFailsCleanlyEvenWithBytes() {
        val outcome = decideRecordingOutcome(
            RecordingInterruption.LOW_STORAGE, elapsedMs = 60_000, hasBytes = true
        )
        assertTrue(outcome is RecordingOutcome.Failed)
        assertTrue((outcome as RecordingOutcome.Failed).reason.contains("места"))
    }

    // --- 2. Позиция воспроизведения переживает «смерть процесса» ---

    @Test
    fun playbackPositionSurvivesProcessDeathAndIsClamped() {
        val file = File.createTempFile("voice-playback", ".pos").also { it.deleteOnExit() }
        val before = VoicePlaybackStore(file)
        before.savePosition("voice-1", 12_345L, durationMs = 30_000L)
        before.savePosition("voice-2", 999_999L, durationMs = 30_000L) // зажим в длительность

        // «Смерть процесса»: новый экземпляр над тем же файлом.
        val after = VoicePlaybackStore(file)
        assertEquals(12_345L, after.positionOf("voice-1"), "позиция восстановлена для resume")
        assertEquals(30_000L, after.positionOf("voice-2"), "позиция зажата длительностью клипа")
        assertNull(after.positionOf("voice-3"))

        after.clear("voice-1")
        assertNull(VoicePlaybackStore(file).positionOf("voice-1"), "clear персистентен")
        assertEquals(30_000L, VoicePlaybackStore(file).positionOf("voice-2"))
    }

    @Test
    fun playbackStoreSkipsCorruptLines() {
        val file = File.createTempFile("voice-playback-corrupt", ".pos").also { it.deleteOnExit() }
        file.writeText("voice-ok\t5000\nбитая строка\nvoice-bad\tabc\nvoice-neg\t-5\n")
        val store = VoicePlaybackStore(file)
        assertEquals(5_000L, store.positionOf("voice-ok"))
        assertNull(store.positionOf("voice-bad"))
        assertNull(store.positionOf("voice-neg"))
    }

    @Test
    fun clampPositionStaysInClip() {
        assertEquals(0L, VoicePlaybackStore.clampPosition(-10, 1000))
        assertEquals(1000L, VoicePlaybackStore.clampPosition(5000, 1000))
        assertEquals(500L, VoicePlaybackStore.clampPosition(500, 1000))
    }

    // --- 3. Голосовое уходит через outbox/SF как текст ---

    @Test
    fun voiceMessageGoesThroughOutboxAndSfPath() {
        val repo = InMemoryStorageRepository().also { it.open() }
        // Участник комнаты — адресат SF-блоба.
        repo.appendEnvelope(
            spider.chat.domain.StoredEnvelope(
                authorKeyHex = peerAuthorHex,
                seq = 0,
                version = spider.chat.domain.Envelope.VERSION,
                typeCode = EnvelopeType.JOIN.code,
                roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
                timestampMs = 1000L,
                payloadBytes = RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(peerAuthorHex)),
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = spider.chat.domain.Envelope.encode(
                    spider.chat.domain.Envelope(
                        version = spider.chat.domain.Envelope.VERSION,
                        type = EnvelopeType.JOIN.code,
                        roomId = RoomOpsCodec.hexToBytes(room),
                        authorKey = peerAuthor,
                        seq = 0,
                        prevHash = ByteArray(32),
                        timestampMs = 1000L,
                        payload = RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(peerAuthorHex)),
                        signature = ByteArray(64)
                    )
                )
            )
        )
        val storage = DurableOutboxStorage(repo, tempJournal())
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        val controller = RoomController(storage, NoRouteTransport(), gateway, { _, _ -> })
        controller.sfCoordinator.onPeerConnected("aa".repeat(32))
        controller.sfCoordinator.registerRecipient(peerAuthorHex, "99".repeat(32))

        // Локальный файл записи.
        val audioFile = File.createTempFile("voice-rec", ".m4a").also { it.deleteOnExit() }
        audioFile.writeBytes(ByteArray(2048) { 0x0A })
        val recorded = RecordedVoice(audioFile.absolutePath, 3_000L, 2048L, 16_000)

        controller.sendVoiceMessage(room, recorded)
        // NoRoute при прямой отправке — запись всё равно в outbox (повтор при маршруте).
        val entry = storage.outboxByState(OutboxState.PENDING).single()
        val parsed = spider.chat.domain.EnvelopeCodec.parseStructural(entry.envelopeRaw)
        assertTrue(parsed is spider.chat.domain.EnvelopeCodec.ParseResult.Valid)
        val env = (parsed as spider.chat.domain.EnvelopeCodec.ParseResult.Valid).envelope
        assertEquals(EnvelopeType.MEDIA_REF.code, env.type)
        val ref = RoomOpsCodec.decodeMediaRef(env.payload)
        assertTrue(ref is DomainResult.Success)
        assertEquals("audio/mp4", (ref as DomainResult.Success).value.mimeType)
        assertEquals(2048L, ref.value.totalSizeBytes)

        // Офлайн-адресат: дренаж уводит запись в SF-блоб — как текст.
        val report = controller.resendPendingOutbox(entry.createdAtMs + 1_000)
        assertEquals(1, report.storeForward.size, "голосовое ушло в SF-блоб при офлайне")
        assertEquals(1, gateway.sealCalls.size)
        assertEquals(1, gateway.pushCalls.size)
        val delivery = controller.messages(room).single { it.outgoing }.delivery
        assertTrue(delivery is MessageDelivery.Sent, "статус «ждёт» — доставка после офлайна")

        // Локально голосовое сохранено и читается обратно.
        assertNotNull(controller.voiceMessages(room).singleOrNull())
    }

    @Test
    fun voiceMessageWithRouteGoesDirectly() {
        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        val transport = CountingTransport()
        val controller = RoomController(storage, transport, logDebug = { _, _ -> })
        val audioFile = File.createTempFile("voice-rec2", ".m4a").also { it.deleteOnExit() }
        audioFile.writeBytes(ByteArray(1024) { 0x0B })
        val status = controller.sendVoiceMessage(
            room, RecordedVoice(audioFile.absolutePath, 1_500L, 1024L, 16_000)
        )
        assertTrue(status is spider.chat.domain.SendStatus.Queued)
        // При наличии маршрута запись ушла напрямую и ждёт ack (SENDING).
        assertEquals(1, transport.sentCount, "голосовое ушло напрямую при маршруте")
        assertEquals(1, storage.outboxByState(OutboxState.SENDING).size)
    }

    private fun tempJournal(): File =
        File.createTempFile("voice-outbox", ".tsv").also { it.deleteOnExit() }

    private class NoRouteTransport : TransportRepository {
        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_noroute"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> =
            DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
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
