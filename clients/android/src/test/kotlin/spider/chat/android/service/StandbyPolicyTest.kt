package spider.chat.android.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.DurableOutboxStorage
import spider.chat.android.ui.RoomController
import spider.chat.domain.ChannelHandle
import spider.chat.domain.CoreError
import spider.chat.domain.CoreEvent
import spider.chat.domain.DomainResult
import spider.chat.domain.Envelope
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.domain.MessageDelivery
import spider.chat.domain.OutboxState
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.StoreForwardPolicy
import spider.chat.domain.TransportRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

// Host-тесты линии Ф6 «экономия батареи»: переходы режимов ожидания swarm по
// наблюдаемым условиям и доставка сообщения в самом дешёвом допустимом режиме
// (включая час офлайна адресата) — выживание не регрессит.
class StandbyPolicyTest {

    private val room = "11".repeat(32)

    private fun conditions(
        screenOn: Boolean = false,
        isCharging: Boolean = false,
        lastTrafficAtMs: Long = 0,
        nowMs: Long = 10_000_000
    ) = StandbyConditions(screenOn, isCharging, lastTrafficAtMs, nowMs)

    // Переходы режимов по условиям: зарядка и экран — всегда ACTIVE; трафик в
    // пределах 5 минут — ACTIVE, до часа — REDUCED_POLL, дальше — IDLE.
    @Test
    fun modeTransitionsFollowObservableConditions() {
        assertEquals(StandbyMode.ACTIVE, standbyModeFor(conditions(isCharging = true)))
        assertEquals(StandbyMode.ACTIVE, standbyModeFor(conditions(screenOn = true)))
        // Зарядка важнее выключенного экрана.
        assertEquals(
            StandbyMode.ACTIVE,
            standbyModeFor(conditions(screenOn = false, isCharging = true))
        )
        assertEquals(
            StandbyMode.ACTIVE,
            standbyModeFor(conditions(lastTrafficAtMs = 10_000_000 - 60_000))
        )
        assertEquals(
            StandbyMode.REDUCED_POLL,
            standbyModeFor(conditions(lastTrafficAtMs = 10_000_000 - 10 * 60_000))
        )
        assertEquals(
            StandbyMode.IDLE,
            standbyModeFor(conditions(lastTrafficAtMs = 10_000_000 - 2 * 60 * 60_000))
        )
    }

    // Профили упорядочены по цене: IDLE дороже (реже опрос) чем REDUCED_POLL, тот —
    // чем ACTIVE; у каждого режима все интервалы заданы и конечны (доставка в IDLE
    // не останавливается, только реже).
    @Test
    fun profilesAreOrderedAndFinite() {
        val active = PollProfile.ACTIVE
        val reduced = PollProfile.REDUCED_POLL
        val idle = PollProfile.IDLE
        for (pair in listOf(
            active to reduced, reduced to idle
        )) {
            val cheaper = pair.second
            val pricier = pair.first
            assertTrue(cheaper.eventPollTimeoutMs >= pricier.eventPollTimeoutMs)
            assertTrue(cheaper.outboxRetryMs >= pricier.outboxRetryMs)
            assertTrue(cheaper.announceReintervalMs >= pricier.announceReintervalMs)
            assertTrue(cheaper.peerLookupMs >= pricier.peerLookupMs)
            assertTrue(cheaper.watchdogMs >= pricier.watchdogMs)
        }
        assertTrue(idle.outboxRetryMs > 0 && idle.eventPollTimeoutMs > 0,
            "интервалы IDLE конечны — цикл не останавливается")
    }

    // StandbyPolicy: update() меняет режим только при смене условий, noteTraffic
    // сдвигает окно ACTIVE.
    @Test
    fun policyUpdatesModeOnConditionChangeAndTraffic() {
        val policy = StandbyPolicy()
        policy.noteTraffic(0)
        assertEquals(StandbyMode.IDLE, policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000))
        assertEquals(PollProfile.IDLE, policy.profile)
        // Повторный update с теми же условиями — тот же режим, без «дребезга».
        assertEquals(StandbyMode.IDLE, policy.update(nowMs = 10_000_000))
        // Свежий трафик возвращает ACTIVE.
        policy.noteTraffic(10_000_000)
        assertEquals(StandbyMode.ACTIVE, policy.update(nowMs = 10_000_000))
        assertEquals(PollProfile.ACTIVE, policy.profile)
        // Экран включился — ACTIVE даже без трафика.
        policy.noteTraffic(0)
        policy.update(nowMs = 10_000_000)
        assertEquals(StandbyMode.ACTIVE, policy.update(screenOn = true, nowMs = 10_000_000))
    }

    // Гейт «сообщение доставляется в самом дешёвом допустимом режиме»: в IDLE цикл
    // дренажа тикает реже (60 с), но запись уходит при появлении маршрута — ровно
    // один раз, ack переводит её в sent.
    @Test
    fun messageDeliveredInIdleModeExactlyOnce() {
        val policy = StandbyPolicy()
        policy.noteTraffic(0)
        policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000)
        assertEquals(StandbyMode.IDLE, policy.mode)

        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        val gateway = FakeCoreGateway()
        val transport = SwitchableTransport()
        val controller = RoomController(
            storage, transport, gateway, { _, _ -> }, standbyPolicy = policy
        )

        controller.send(room, "в режиме IDLE")
        // Маршрута нет — запись «ждёт».
        controller.resendPendingOutbox(10_000_000)
        assertEquals(0, transport.sentCount)

        // Маршрут появился; следующий тик IDLE-цикла наступил (>= 60 с спустя).
        transport.routeAvailable = true
        val report = controller.resendPendingOutbox(10_000_000 + PollProfile.IDLE.outboxRetryMs)
        assertEquals(1, report.awaitingAck.size, "в IDLE запись уходит при наступлении тика")
        assertEquals(1, transport.sentCount, "ровно одна отправка — без дублей")

        val outboxId = storage.outboxByState(OutboxState.SENDING).single().id
        assertEquals(OutboxState.SENDING, storage.outboxEntry(outboxId)?.state)
        val delivery = controller.messages(room).single { it.outgoing }.delivery
        assertTrue(delivery is MessageDelivery.Sent)
    }

    // Гейт «сообщение уходит после часа офлайна адресата» в самом дешёвом режиме:
    // запись создана час назад, маршрута нет — в IDLE она уходит SF-блобом
    // держателям (TTL 24 ч не истёк), статус пузыря «ждёт», не failed.
    @Test
    fun hourOfflineMessageStillSealedInIdleMode() {
        val policy = StandbyPolicy()
        policy.noteTraffic(0)
        policy.update(screenOn = false, isCharging = false, nowMs = 10_000_000)
        assertEquals(StandbyMode.IDLE, policy.mode)

        val repo = InMemoryStorageRepository().also { it.open() }
        val storage = DurableOutboxStorage(repo, tempJournal())
        val gateway = FakeCoreGateway()
        gateway.sealResult = DomainResult.Success(byteArrayOf(1, 2, 3))
        // Участник комнаты (адресат SF-блоба) — JOIN чужого автора.
        val peerAuthor = ByteArray(32) { 0x33 }
        val peerAuthorHex = RoomOpsCodec.bytesToHex(peerAuthor)
        val joinRaw = Envelope.encode(
            Envelope(
                version = Envelope.VERSION,
                type = spider.chat.domain.EnvelopeType.JOIN.code,
                roomId = RoomOpsCodec.hexToBytes(room),
                authorKey = peerAuthor,
                seq = 0,
                prevHash = ByteArray(32),
                timestampMs = 1000L,
                payload = RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(peerAuthorHex)),
                signature = ByteArray(64)
            )
        )
        repo.appendEnvelope(
            spider.chat.domain.StoredEnvelope(
                authorKeyHex = peerAuthorHex,
                seq = 0,
                version = Envelope.VERSION,
                typeCode = spider.chat.domain.EnvelopeType.JOIN.code,
                roomIdHex = room,
                prevHashHex = RoomOpsCodec.bytesToHex(ByteArray(32)),
                timestampMs = 1000L,
                payloadBytes = RoomOpsCodec.encodeJoin(spider.chat.domain.JoinOp(peerAuthorHex)),
                signatureHex = RoomOpsCodec.bytesToHex(ByteArray(64)),
                rawBytes = joinRaw
            )
        )
        val controller = RoomController(
            storage, NoRouteTransport(), gateway, { _, _ -> }, standbyPolicy = policy
        )
        controller.sfCoordinator.onPeerConnected("aa".repeat(32))
        controller.sfCoordinator.registerRecipient(peerAuthorHex, "99".repeat(32))

        val createdAtMs = 1_000L
        val hourMs = 60 * 60_000L
        controller.send(room, "час офлайна")
        // Час спустя: адресат так и не в сети, но срок хранения (24 ч) не истёк.
        val report = controller.resendPendingOutbox(createdAtMs + hourMs)
        assertEquals(1, report.storeForward.size, "час офлайна — запись уходит в SF-блоб, не в failed")
        assertEquals(1, gateway.sealCalls.size, "конверт запечатан даже в IDLE")
        assertEquals(1, gateway.pushCalls.size, "блоб ушёл держателю")
        val delivery = controller.messages(room).single { it.outgoing }.delivery
        assertTrue(delivery is MessageDelivery.Sent, "статус «ждёт», а не терминальный отказ")
        assertTrue(
            !StoreForwardPolicy.isExpired(createdAtMs, StoreForwardPolicy.DEFAULT_SF_TTL_MS, createdAtMs + hourMs),
            "TTL 24 ч покрывает час офлайна"
        )
    }

    private fun tempJournal(): File =
        File.createTempFile("standby-journal", ".tsv").also { it.deleteOnExit() }

    // Транспорт с переключаемым маршрутом: до routeAvailable — NoRoute.
    private class SwitchableTransport : TransportRepository {
        var routeAvailable = false
        var sentCount = 0
            private set

        override fun openChannel(roomId: ByteArray): DomainResult<ChannelHandle> =
            DomainResult.Success(ChannelHandle("ch_switch"))

        override fun sendEnvelope(channel: ChannelHandle, envelopeBytes: ByteArray): DomainResult<Unit> {
            if (!routeAvailable) return DomainResult.Error(CoreError.Transport.NoRoute("нет маршрута"))
            sentCount++
            return DomainResult.Success(Unit)
        }

        override fun events(): Flow<CoreEvent> = emptyFlow()

        override fun closeChannel(channel: ChannelHandle): DomainResult<Unit> =
            DomainResult.Success(Unit)
    }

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
