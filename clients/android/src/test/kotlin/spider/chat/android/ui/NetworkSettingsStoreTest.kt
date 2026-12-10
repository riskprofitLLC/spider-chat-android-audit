package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.KeyValueStore

// Round-trip сетевых настроек без Android: хранилище — карта в памяти, внешний
// XML — строка. Prefs и файл /data/local/tmp на хосте недоступны by design.
class NetworkSettingsStoreTest {

    private class MapStore : KeyValueStore {
        val values = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }

        override fun remove(key: String) {
            values.remove(key)
        }
    }

    // Короткие адреса-заглушки: round-trip сравнивает строки, формат не валиден здесь.
    private fun addr(host: String, port: Int, peer: String): String =
        "/ip4/" + host + "/tcp/" + port + "/p2p/" + peer

    private val addr1 = addr("h1", 4011, "bootPeer")
    private val addr2 = addr("h2", 4012, "relayPeer")
    private val standListen = "/ipudp/quic-v1"
    private val manifestUrl = "http://host/manifest"

    // Сохранённые настройки читаются обратно целиком, включая manifest_url.
    @Test
    fun saveLoadRoundTrip() {
        val store = NetworkSettingsStore(MapStore()) { null }
        store.save(
            NetworkSettings(
                bootstrapAddrs = listOf(addr1),
                relayAddrs = listOf(addr2),
                listenAddrs = listOf(standListen),
                desktopPeerKey = listOf("cc51f22a"),
                manifestUrl = manifestUrl
            )
        )
        val loaded = store.load()
        assertEquals(listOf(addr1), loaded.bootstrapAddrs)
        assertEquals(listOf(addr2), loaded.relayAddrs)
        assertEquals(listOf("cc51f22a"), loaded.desktopPeerKey)
        assertEquals(manifestUrl, loaded.manifestUrl)
    }

    // Пустое хранилище: loadOrDefault отдаёт непроверенный стенд последним.
    @Test
    fun emptyStoreFallsBackToStandDefault() {
        val resolved = NetworkSettingsStore(MapStore()) { null }.loadOrDefault()
        assertEquals(listOf(STAND_DEFAULT_BOOTSTRAP), resolved.bootstrapAddrs)
        assertEquals(listOf(STAND_DEFAULT_LISTEN), resolved.listenAddrs)
    }

    // Проверенный список узлов важнее стенда, когда пользователь ничего не задал,
    // и уходит ОТДЕЛЬНЫМ полем (F-z93): в пользовательский список не попадает —
    // иначе ядро видит его же как оверрайд и сыпет infra-user-refused.
    @Test
    fun verifiedNodeListBeatsStandDefault() {
        val store = NetworkSettingsStore(MapStore()) { null }
        val resolved = store.loadOrDefault(listOf(addr1))
        assertEquals(emptyList<String>(), resolved.bootstrapAddrs)
        assertEquals(listOf(addr1), resolved.verifiedBootstrapAddrs)
    }

    // Сохранённые пользователем адреса остаются непроверенным оверрайдом, но
    // проверенный список проводится рядом отдельным полем (F-z93, паритет с
    // desktop: ядро само не даёт строке заместить запись манифеста).
    @Test
    fun storedAddrsBeatVerifiedNodeList() {
        val store = NetworkSettingsStore(MapStore()) { null }
        store.save(NetworkSettings(bootstrapAddrs = listOf(addr2)))
        val resolved = store.loadOrDefault(listOf(addr1))
        assertEquals(listOf(addr2), resolved.bootstrapAddrs)
        assertEquals(listOf(addr1), resolved.verifiedBootstrapAddrs)
    }

    // Внешний XML (adb push) главнее проверенного списка и задаёт manifest_url.
    // Проверенный список при XML не проводится: XML — канал администратора,
    // зафиксированное отличие от desktop (замечание 3 аудита к F-z81).
    @Test
    fun externalXmlBeatsVerifiedNodeList() {
        val xml =
            "<map><string name=\"bootstrap_addrs\">" + addr2 +
                "</string><string name=\"manifest_url\">http://xml/manifest</string></map>"
        val store = NetworkSettingsStore(MapStore()) { xml }
        val resolved = store.loadOrDefault(listOf(addr1))
        assertEquals(listOf(addr2), resolved.bootstrapAddrs)
        assertEquals(emptyList<String>(), resolved.verifiedBootstrapAddrs)
        assertEquals("http://xml/manifest", resolved.manifestUrl)
    }

    // hasExplicitBootstrap: true только когда адреса заданы сохранением или XML.
    @Test
    fun hasExplicitBootstrapTracksStoredAndXml() {
        assertFalse(NetworkSettingsStore(MapStore()) { null }.hasExplicitBootstrap())
        val stored = NetworkSettingsStore(MapStore()) { null }
        stored.save(NetworkSettings(bootstrapAddrs = listOf(addr1)))
        assertTrue(stored.hasExplicitBootstrap())
        val xmlStore = NetworkSettingsStore(MapStore()) {
            "<map><string name=\"bootstrap_addrs\">" + addr2 + "</string></map>"
        }
        assertTrue(xmlStore.hasExplicitBootstrap())
    }
}