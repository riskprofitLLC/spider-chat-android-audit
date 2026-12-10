package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.KeyValueStore

// addrLines — чистая функция разбора адресного поля (по одной строке на адрес).
class NetworkSettingsTest {

    @Test
    fun addrLinesSplitsByNewlineAndTrims() {
        assertEquals(
            listOf("/ip4/127.0.0.1/tcp/4011/p2p/12D", "/ip4/10.0.2.2/tcp/4001/p2p/12E"),
            addrLines("/ip4/127.0.0.1/tcp/4011/p2p/12D\n/ip4/10.0.2.2/tcp/4001/p2p/12E")
        )
    }

    @Test
    fun addrLinesKeepsMultiaddrSlashesAndColons() {
        val addr = "/ip4/10.0.2.2/tcp/4011/p2p/12D3KooWSdjYX1mShddH38vgcpkCosfTNXJqUpM3bmFzvWfr5QGr"
        assertEquals(listOf(addr), addrLines(addr))
    }

    @Test
    fun addrLinesMixedMultiaddrAndBlankLines() {
        val input = listOf(
            "\n",
            "            /ip4/10.0.2.2/tcp/4011/p2p/12D3KooWSdjYX1mShddH38vgcpkCosfTNXJqUpM3bmFzvWfr5QGr\n",
            "\n",
            "            /ip4/127.0.0.1/tcp/4001/p2p/12D3KooWC198n6iE5Vh1n541c1qQXLvMrLa4jnNKaHTHKJQrfPED   \n",
            "        "
        ).joinToString("")
        assertEquals(
            listOf(
                "/ip4/10.0.2.2/tcp/4011/p2p/12D3KooWSdjYX1mShddH38vgcpkCosfTNXJqUpM3bmFzvWfr5QGr",
                "/ip4/127.0.0.1/tcp/4001/p2p/12D3KooWC198n6iE5Vh1n541c1qQXLvMrLa4jnNKaHTHKJQrfPED"
            ),
            addrLines(input)
        )
    }

    @Test
    fun addrLinesIgnoresBlankAndWhitespace() {
        assertEquals(
            listOf("/ip4/127.0.0.1/tcp/4011/p2p/12D"),
            addrLines("\n  /ip4/127.0.0.1/tcp/4011/p2p/12D  \n\n")
        )
    }

    @Test
    fun addrLinesEmptyForEmptyInput() {
        assertEquals(emptyList<String>(), addrLines(""))
        assertEquals(emptyList<String>(), addrLines("   \n\n  "))
    }

    // Внешний XML настроек (adb push): разбираются ВСЕ ключи, а не только bootstrap —
    // иначе запушенный ключ desktop терялся и поиск пира не находил desktop.
    @Test
    fun xmlStringValuesParsesEveryKey() {
        val xml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <string name="bootstrap_addrs">/ip4/10.0.2.2/tcp/39823/p2p/12D3KooWGda</string>
                <string name="desktop_peer_key">cc51f22a5a4d47eb07be45cbaa5310dedae3e87a</string>
                <string name="relay_addrs">/ip4/127.0.0.1/tcp/4001/p2p/12D3KooWC198</string>
                <int name="unrelated" value="7" />
            </map>
        """.trimIndent()

        val values = xmlStringValues(xml)
        assertEquals(
            "/ip4/10.0.2.2/tcp/39823/p2p/12D3KooWGda",
            values["bootstrap_addrs"]
        )
        assertEquals(
            "cc51f22a5a4d47eb07be45cbaa5310dedae3e87a",
            values["desktop_peer_key"],
            "ключ desktop обязан выживать в разборе XML"
        )
        assertEquals(
            "/ip4/127.0.0.1/tcp/4001/p2p/12D3KooWC198",
            values["relay_addrs"]
        )
        // Чужие элементы (<int>) в карту не попадают.
        assertEquals(3, values.size)
    }

    @Test
    fun xmlStringValuesTrimsValueAndHandlesGarbage() {
        val xml = """<map><string name="bootstrap_addrs">  /ip4/10.0.2.2/tcp/1/p2p/x  </string></map>"""
        assertEquals("/ip4/10.0.2.2/tcp/1/p2p/x", xmlStringValues(xml)["bootstrap_addrs"])

        // Недостающий закрывающий тег не роняет разбор — ключ просто не извлекается.
        val broken = """<map><string name="bootstrap_addrs">/ip4/10.0.2.2/tcp/1/p2p/x"""
        assertTrue(xmlStringValues(broken).isEmpty())

        // Мусор без элементов — пустая карта, а не исключение.
        assertTrue(xmlStringValues("не xml вовсе").isEmpty())
        assertTrue(xmlStringValues("").isEmpty())
    }
}
// Чистая цепочка приоритетов сетевых настроек (F-z81): инфраструктурный XML →
// проверенный подписанный список узлов → непроверенный стендовый адрес.
class ResolveNetworkSettingsTest {

    // Короткие адреса-заглушки: цепочка сравнивает строки, формат не валиден здесь.
    private fun addr(host: String, port: Int, peer: String): String =
        "/ip4/" + host + "/tcp/" + port + "/p2p/" + peer

    private val xmlBoot = addr("h1", 4011, "xmlPeer")
    private val nodeBoot = addr("h2", 4012, "nodePeer")

    // Инфраструктурный XML (adb push гейта) главнее проверенного списка и стенда.
    @Test
    fun xmlBootstrapWinsOverVerifiedAndStand() {
        val resolved = resolveNetworkSettings(
            stored = NetworkSettings(),
            xmlValues = mapOf("bootstrap_addrs" to xmlBoot),
            verifiedNodeAddrs = listOf(nodeBoot)
        )
        assertEquals(listOf(xmlBoot), resolved.bootstrapAddrs)
    }

    // Проверенный подписанный список важнее непроверенного стендового адреса
    // и уходит ОТДЕЛЬНЫМ полем (F-z93): в пользовательский список не попадает,
    // иначе ядро видит его же как оверрайд и сыпет infra-user-refused.
    @Test
    fun verifiedNodeListWinsOverStandDefault() {
        val resolved = resolveNetworkSettings(
            stored = NetworkSettings(),
            xmlValues = emptyMap(),
            verifiedNodeAddrs = listOf(nodeBoot)
        )
        assertEquals(emptyList<String>(), resolved.bootstrapAddrs)
        assertEquals(listOf(nodeBoot), resolved.verifiedBootstrapAddrs)
    }

    // Проверенный список не вытесняет relay/listen/ключ desktop из хранилища.
    @Test
    fun verifiedNodeListKeepsStoredRelayListenAndDesktopKey() {
        val stored = NetworkSettings(
            relayAddrs = listOf("/ip4/127.0.0.1/tcp/4012/p2p/storedRelay"),
            listenAddrs = listOf("/ip4/0.0.0.0/tcp/0"),
            desktopPeerKey = listOf("storedKey")
        )
        val resolved = resolveNetworkSettings(stored, emptyMap(), listOf(nodeBoot))
        assertEquals(emptyList<String>(), resolved.bootstrapAddrs)
        assertEquals(listOf(nodeBoot), resolved.verifiedBootstrapAddrs)
        assertEquals(stored.relayAddrs, resolved.relayAddrs)
        assertEquals(stored.listenAddrs, resolved.listenAddrs)
        assertEquals(listOf("storedKey"), resolved.desktopPeerKey)
    }

    // Без XML и без проверенного списка остаётся стенд — он последний в цепочке.
    @Test
    fun fallsBackToStandDefaultLast() {
        val resolved = resolveNetworkSettings(
            stored = NetworkSettings(),
            xmlValues = emptyMap(),
            verifiedNodeAddrs = emptyList()
        )
        assertEquals(listOf(STAND_DEFAULT_BOOTSTRAP), resolved.bootstrapAddrs)
        assertEquals(listOf(STAND_DEFAULT_LISTEN), resolved.listenAddrs)
    }

    // Адрес манифеста берётся из XML, иначе из сохранённых настроек.
    @Test
    fun manifestUrlFromXmlThenStored() {
        val storedUrl = "http://stored/manifest"
        val stored = NetworkSettings(manifestUrl = storedUrl)
        assertEquals(
            "http://xml/manifest",
            resolveNetworkSettings(
                stored,
                mapOf("manifest_url" to "http://xml/manifest"),
                emptyList()
            ).manifestUrl
        )
        assertEquals(
            storedUrl,
            resolveNetworkSettings(stored, emptyMap(), emptyList()).manifestUrl
        )
    }

    // Ключ desktop из XML главнее сохранённого; сохранённый не теряется.
    @Test
    fun desktopPeerKeyFromXmlThenStored() {
        val storedKey = listOf("storedKey")
        val stored = NetworkSettings(desktopPeerKey = storedKey)
        assertEquals(
            listOf("xmlKey"),
            resolveNetworkSettings(
                stored,
                mapOf("desktop_peer_key" to "xmlKey"),
                emptyList()
            ).desktopPeerKey
        )
        assertEquals(
            storedKey,
            resolveNetworkSettings(stored, emptyMap(), listOf(nodeBoot)).desktopPeerKey
        )
    }

    // Listen из XML главнее сохранённого; пустое сохранённое даёт стендовый listen.
    @Test
    fun listenFromXmlThenStoredThenStand() {
        val storedListen = listOf("/ipudp/quic-v1")
        val stored = NetworkSettings(listenAddrs = storedListen)
        assertEquals(
            listOf("/ws"),
            resolveNetworkSettings(
                stored,
                mapOf("listen_addrs" to "/ws"),
                emptyList()
            ).listenAddrs
        )
        assertEquals(
            storedListen,
            resolveNetworkSettings(stored, emptyMap(), listOf(nodeBoot)).listenAddrs
        )
        assertEquals(
            listOf(STAND_DEFAULT_LISTEN),
            resolveNetworkSettings(NetworkSettings(), emptyMap(), emptyList()).listenAddrs
        )
    }
}
