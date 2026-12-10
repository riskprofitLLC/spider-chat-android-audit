package spider.chat.android.ui

import android.content.Context
import spider.chat.android.data.KeyValueStore
import spider.chat.android.data.PrefsKeyValueStore
import java.io.File

// Сетевые настройки клиента — форма CoreConfig (C5 v2): bootstrap/relay/listen.
// manifestUrl — адрес подписанного списка узлов (F-z81); пусто = функция выключена.
data class NetworkSettings(
    val bootstrapAddrs: List<String> = emptyList(),
    val relayAddrs: List<String> = emptyList(),
    val listenAddrs: List<String> = emptyList(),
    // Адреса из ПОДПИСАННОГО манифеста (F-z81/F-z93): уходят в ядро отдельным
    // полем и НЕ смешиваются с пользовательскими строками — иначе ядро видит
    // их же как оверрайд пользователя и сыплет infra-user-refused на собственные
    // записи манифеста (паритет с desktop, LiveCore.kt).
    val verifiedBootstrapAddrs: List<String> = emptyList(),
    val desktopPeerKey: List<String> = emptyList(),
    val manifestUrl: String = ""
)

// Разбор текстового поля в список адресов: по одному на строку.
fun addrLines(text: String): List<String> =
    text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }

// Разбор внешнего XML настроек (adb push из инфраструктуры): все элементы
// <string name="...">value</string> в карту «ключ -> значение». Раньше разбирался
// только bootstrap_addrs, поэтому ключ desktop и relay из того же файла терялись
// (запрос A5 от 2026-11-16 23:35). Чистая функция — проверяется хостовым тестом.
internal fun xmlStringValues(xml: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    val nameToken = "name=\""
    var index = 0
    while (true) {
        val nameStart = xml.indexOf(nameToken, index)
        if (nameStart < 0) break
        val valueStart = nameStart + nameToken.length
        val nameEnd = xml.indexOf('"', valueStart)
        if (nameEnd < 0) break
        val gt = xml.indexOf('>', nameEnd + 1)
        if (gt < 0) break
        val close = xml.indexOf("</string>", gt)
        if (close < 0) break
        out[xml.substring(valueStart, nameEnd)] = xml.substring(gt + 1, close).trim()
        index = close + "</string>".length
    }
    return out
}

// Стендовый bootstrap по умолчанию для гейта Phase 3: узел на хосте, доступный
// из эмулятора по 10.0.2.2. В дикой сети этот адрес НЕ доверенный источник —
// цепочка приоритетов отдаёт его только когда больше взять нечего (F-z81).
internal const val STAND_DEFAULT_BOOTSTRAP =
    "/ip4/10.0.2.2/tcp/4011/p2p/12D3KooWSdjYX1mShddH38vgcpkCosfTNXJqUpM3bmFzvWfr5QGr"

// Listen-адрес по умолчанию для Android: любой интерфейс, случайный порт.
internal const val STAND_DEFAULT_LISTEN = "/ip4/0.0.0.0/tcp/0"

// Ключи внешнего XML и prefs — нужны чистой цепочке ниже без экземпляра store.
internal const val KEY_BOOTSTRAP_ADDRS = "bootstrap_addrs"
internal const val KEY_RELAY_ADDRS = "relay_addrs"
internal const val KEY_LISTEN_ADDRS = "listen_addrs"
internal const val KEY_DESKTOP_PEER_KEY_XML = "desktop_peer_key"
internal const val KEY_MANIFEST_URL_XML = "manifest_url"

// Чистая цепочка приоритетов сетевых настроек (F-z81): настройки пользователя →
// инфраструктурный XML → ПРОВЕРЕННЫЙ подписанный список узлов → непроверенный
// стендовый адрес по умолчанию. Проверяется хостовым тестом без Android.
internal fun resolveNetworkSettings(
    stored: NetworkSettings,
    xmlValues: Map<String, String>,
    verifiedNodeAddrs: List<String>,
    standBootstrap: String = STAND_DEFAULT_BOOTSTRAP,
    standListen: String = STAND_DEFAULT_LISTEN
): NetworkSettings {
    fun fromXml(key: String): List<String>? =
        xmlValues[key]?.let { addrLines(it) }?.ifEmpty { null }

    // Listen из сохранённых настроек, иначе стендовый любой интерфейс.
    fun listenOrDefault(fallback: List<String>?): List<String> =
        fallback ?: stored.listenAddrs.ifEmpty { listOf(standListen) }

    val manifestUrl =
        fromXml(KEY_MANIFEST_URL_XML)?.firstOrNull() ?: stored.manifestUrl

    // Инфраструктурный файл (adb push из гейта/стенда) главнее всего остального.
    fromXml(KEY_BOOTSTRAP_ADDRS)?.let { bootstrap ->
        return NetworkSettings(
            bootstrapAddrs = bootstrap,
            relayAddrs = fromXml(KEY_RELAY_ADDRS).orEmpty(),
            listenAddrs = listenOrDefault(fromXml(KEY_LISTEN_ADDRS)),
            desktopPeerKey =
                fromXml(KEY_DESKTOP_PEER_KEY_XML) ?: stored.desktopPeerKey,
            manifestUrl = manifestUrl
        )
    }
    // Проверенный подписанный список узлов важнее непроверенного стенда.
    if (verifiedNodeAddrs.isNotEmpty()) {
        return NetworkSettings(
            // Проверенные адреса не идут в пользовательский список (F-z93):
            // только отдельное поле конфига ядра.
            bootstrapAddrs = emptyList(),
            verifiedBootstrapAddrs = verifiedNodeAddrs,
            relayAddrs = fromXml(KEY_RELAY_ADDRS) ?: stored.relayAddrs,
            listenAddrs = listenOrDefault(fromXml(KEY_LISTEN_ADDRS)),
            desktopPeerKey =
                fromXml(KEY_DESKTOP_PEER_KEY_XML) ?: stored.desktopPeerKey,
            manifestUrl = manifestUrl
        )
    }
    return NetworkSettings(
        bootstrapAddrs =
            fromXml(KEY_BOOTSTRAP_ADDRS).orEmpty().ifEmpty { listOf(standBootstrap) },
        relayAddrs = fromXml(KEY_RELAY_ADDRS) ?: stored.relayAddrs,
        listenAddrs =
            fromXml(KEY_LISTEN_ADDRS) ?: stored.listenAddrs.ifEmpty { listOf(standListen) },
        desktopPeerKey =
            fromXml(KEY_DESKTOP_PEER_KEY_XML) ?: stored.desktopPeerKey,
        manifestUrl = manifestUrl
    )
}

// Хранение сетевых настроек в SharedPreferences: по одному адресу на строку.
// Хранилище поверх KeyValueStore и читатель внешнего XML как лямбда: на устройстве
// это SharedPreferences и файл /data/local/tmp, в хостовых тестах — карта в памяти и
// строка, поэтому round-trip настроек проверяется без Android.
class NetworkSettingsStore(
    private val kv: KeyValueStore,
    private val externalXmlText: () -> String? = { readExternalNetworkSettingsXml() }
) {

    constructor(context: Context) : this(
        PrefsKeyValueStore(
            context.applicationContext.getSharedPreferences("network_settings", Context.MODE_PRIVATE)
        )
    )


    fun load(): NetworkSettings = NetworkSettings(
        bootstrapAddrs = lines(kv.getString(KEY_BOOTSTRAP)),
        relayAddrs = lines(kv.getString(KEY_RELAY)),
        listenAddrs = lines(kv.getString(KEY_LISTEN)),
        desktopPeerKey = desktopPeerKeyFromPrefs(),
        manifestUrl = kv.getString(KEY_MANIFEST_URL).orEmpty()
    )

    // Значения внешнего XML-файла (adb push), если он доступен.
    private fun externalXmlValues(): Map<String, String> =
        externalXmlText()?.let { xmlStringValues(it) } ?: emptyMap()

    fun save(settings: NetworkSettings) {
        kv.putString(KEY_BOOTSTRAP, settings.bootstrapAddrs.joinToString("\n"))
        kv.putString(KEY_RELAY, settings.relayAddrs.joinToString("\n"))
        kv.putString(KEY_LISTEN, settings.listenAddrs.joinToString("\n"))
        kv.putString(KEY_DESKTOP_PEER_KEY, settings.desktopPeerKey.joinToString("\n"))
        kv.putString(KEY_MANIFEST_URL, settings.manifestUrl)
    }

    private fun lines(raw: String?): List<String> =
        raw?.split("\n")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    // Транспортный peer_id desktop-клиента из сохранённых настроек (для peerLookup).
    fun desktopPeerKeyFromPrefs(): List<String> =
        lines(kv.getString(KEY_DESKTOP_PEER_KEY))

    // Явно заданные адреса: сохранённые пользователем или инфраструктурным
    // файлом. Только тогда пре-стартовое обновление списка узлов не нужно (F-z81).
    fun hasExplicitBootstrap(): Boolean {
        if (load().bootstrapAddrs.isNotEmpty()) return true
        return externalXmlValues()[KEY_BOOTSTRAP]?.let { addrLines(it) }?.isNotEmpty() == true
    }

    // Настройки с детерминированным bootstrap: сохранённые prefs, иначе внешний
    // файл (adb push из инфраструктуры), иначе ПРОВЕРЕННЫЙ подписанный список
    // узлов (F-z81), иначе константа по умолчанию для гейта Phase 3.
    fun loadOrDefault(verifiedNodeAddrs: List<String> = emptyList()): NetworkSettings {
        val stored = load()
        if (stored.bootstrapAddrs.isNotEmpty()) {
            // Явные адреса пользователя остаются непроверенным оверрайдом, но
            // проверенный список проводится рядом отдельным полем (F-z93).
            return stored.copy(verifiedBootstrapAddrs = verifiedNodeAddrs)
        }
        return resolveNetworkSettings(stored, externalXmlValues(), verifiedNodeAddrs)
    }

    // Key-value доступ к тем же prefs для репозитория списка узлов (F-z81):
    // кэш проверенного манифеста живёт рядом с сетевыми настройками.
    fun keyValueStore(): KeyValueStore =
        kv

    private companion object {
        const val KEY_BOOTSTRAP = "bootstrap_addrs"
        const val KEY_RELAY = "relay_addrs"
        const val KEY_LISTEN = "listen_addrs"
        const val KEY_DESKTOP_PEER_KEY = "desktop_peer_key"
        const val KEY_MANIFEST_URL = "manifest_url"
    }
}

// Внешний файл настроек, который инфраструктурный скрипт пишет через adb push
// (в обход run-as, который на этом эмуляторе не может записать в shared_prefs).
private fun readExternalNetworkSettingsXml(): String? =
    try {
        File(EXTERNAL_PREFS_FILE_PATH).readText()
    } catch (_: Exception) {
        null
    }

private const val EXTERNAL_PREFS_FILE_PATH = "/data/local/tmp/network_settings.xml"
