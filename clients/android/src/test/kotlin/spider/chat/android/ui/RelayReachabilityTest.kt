package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import spider.chat.domain.CoreConfigRecord
import spider.chat.domain.CoreEventRecord
import spider.chat.domain.DomainResult
import spider.chat.domain.FakeCoreGateway
import spider.chat.domain.FakeTransportRepository
import spider.chat.domain.InfraNodeKey
import spider.chat.domain.InMemoryStorageRepository
import spider.chat.android.relayAddrsFromExtra

// Достижимость адресата и приём inbound по relay-маршруту (диагноз A7 B1:
// устройство публиковало в DHT LAN-адрес, закрытый снаружи, поэтому держатель не
// достукивался до офлайн-вернувшегося адресата и WANT не появлялся). Клиентская
// половина починки: relay-адреса первого класса в конфиге ядра, пере-анонс сразу
// за соединением с инфра-узлом и применение ключа desktop к живому контроллеру.
class RelayReachabilityTest {

    private val relayAddr =
        "/ip4/127.0.0.1/tcp/24001/p2p/12D3KooWSdjYX1mShddH38vgcpkCosfTNXJqUpM3bmFzvWfr5QGr"

    private fun repo() = InMemoryStorageRepository().also { it.open() }

    // Плановый пере-анонс не длиннее потолка свежести записи DHT: режим ожидания
    // растягивает паузу до минуты, но пир не должен долать старый адрес.
    @Test
    fun announceReintervalCappedForDhtFreshness() {
        assertEquals(30_000L, announceReintervalMs(300_000L))
        assertEquals(30_000L, announceReintervalMs(RoomController.ANNOUNCE_MAX_REINTERVAL_MS))
        assertEquals(15_000L, announceReintervalMs(15_000L))
        assertEquals(5_000L, announceReintervalMs(5_000L))
    }

    // am start не переносит переводы строк — список релеев из контракта стенда
    // (RELAY1_ADDR RELAY2_ADDR) обязан разбираться из одной строки extra.
    @Test
    fun relayAddrsFromExtraSplitsOnSeparators() {
        val raw = "$relayAddr,/ip4/127.0.0.1/tcp/24002/p2p/12D3KooWRelayTwo ; /ip4/127.0.0.1/tcp/24003/p2p/x"
        val addrs = relayAddrsFromExtra(raw)
        assertEquals(3, addrs.size)
        assertEquals(relayAddr, addrs.first())
        assertTrue(addrs.all { it.startsWith("/ip4/") })
        assertTrue(relayAddrsFromExtra(null).isEmpty())
        assertTrue(relayAddrsFromExtra("   ").isEmpty())
    }

    // Relay-адреса уходят в ядро полем конфига: без них ядро не резервирует circuit
    // и публиковать в DHT маршрут первого класса нечем.
    @Test
    fun coreStartPassesRelayAddrsToCore() {
        val gateway = FakeCoreGateway()
        val controller = RoomController(repo(), FakeTransportRepository(), gateway, { _, _ -> })

        controller.coreStart(
            CoreConfigRecord(
                bootstrapAddrs = listOf("/ip4/127.0.0.1/tcp/4011/p2p/boot"),
                relayAddrs = listOf(relayAddr),
                listenAddrs = emptyList()
            )
        )

        val config = gateway.startedConfigs.single()
        assertEquals(listOf(relayAddr), config.relayAddrs)
    }

    // Соединение с инфра-узлом — резервация circuit на relay: клиент обязан
    // пере-анонсироваться сразу, не дожидаясь планового тика (иначе запись DHT
    // остаётся с немаршрутизируемым LAN-адресом).
    @Test
    fun infraConnectionTriggersImmediateReannounce() = runBlocking {
        val gateway = FakeCoreGateway()
        val controller = RoomController(
            repo(),
            FakeTransportRepository(),
            gateway,
            { _, _ -> },
            announceDelayMs = 0
        )

        assertTrue(controller.coreStart(configWithRelay()) is DomainResult.Success)
        delay(100)
        val afterStart = gateway.announceCount

        val infraKeyHex = InfraNodeKey.peerKeyHexFromAddr(relayAddr)
        assertNotNull(infraKeyHex)
        gateway.emitEvent(CoreEventRecord.PeerConnected(keyBytes32 = infraKeyHex!!.fromHex()))
        delay(RoomController.INFRA_CONNECTED_ANNOUNCE_DELAY_MS + 400)

        assertTrue(
            gateway.announceCount > afterStart,
            "после соединения с инфра-узлом ожидался пере-анонс: было $afterStart, стало ${gateway.announceCount}"
        )
    }

    // Ключ desktop-пира применяется к живому контроллеру после старта ядра:
    // идемпотентный startWith инъекцию уже не проводиит (диагноз A7 B1 —
    // «peer lookup desktop:» пусто).
    @Test
    fun desktopPeerKeyAppliedToLiveControllerAfterStart() {
        val controller = RoomController(repo(), FakeTransportRepository(), FakeCoreGateway(), { _, _ -> })
        controller.coreStart(configWithRelay())

        controller.applyDesktopPeerKey("ab".repeat(32))

        assertEquals("ab".repeat(32), controller.desktopPeerKeyHex)
        // Пустой ключ живой ключ не сбрасывает.
        controller.applyDesktopPeerKey("")
        assertEquals("ab".repeat(32), controller.desktopPeerKeyHex)
    }

    private fun configWithRelay() = CoreConfigRecord(
        bootstrapAddrs = listOf("/ip4/127.0.0.1/tcp/4011/p2p/boot"),
        relayAddrs = listOf(relayAddr),
        listenAddrs = emptyList()
    )

    private fun String.fromHex(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}