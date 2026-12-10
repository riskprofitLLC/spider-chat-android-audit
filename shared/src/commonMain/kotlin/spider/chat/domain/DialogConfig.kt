package spider.chat.domain

import java.util.Properties

// Конфигурация диалога (чат-комнаты) для гейта Фазы 3: один детерминированный
// способ задать идентичность, комнату и адреса бутстрапа/реле извне, чтобы
// Android и Ubuntu могли быть направлены на одну комнату без правок кода.
//
// Все поля опциональны: отсутствие значения — честная пометка, что
// соответствующая часть ещё не сконфигурирована (клиент не подставляет демо-
// значения вместо конфига).

data class DialogConfig(
    // Идентичность устройства: hex id личности (восстанавливается seed-фразой
    // на стороне клиента). null — личность ещё не задана.
    val identityIdHex: String? = null,
    // Ключ устройства личности (hex публичного ключа устройства). null — нет.
    val deviceKeyHex: String? = null,
    // Комната для диалога: room_id в hex (32 байта = 64 символа).
    // null — комната не выбрана.
    val roomIdHex: String? = null,
    // Адреса бутстрап-пиров для первичного входа в DHT (multiaddr строки).
    val bootstrapAddrs: List<String> = emptyList(),
    // Адреса circuit-relay пиров (fallback при запрете прямого пути).
    val relayAddrs: List<String> = emptyList(),
    // Локальные адреса прослушивания.
    val listenAddrs: List<String> = emptyList()
) {
    // Комната валидна: 64 символа hex, декодируются в 32 байта.
    fun roomIdValid(): Boolean =
        roomIdHex != null &&
            roomIdHex.length == Envelope.ROOM_ID_SIZE * 2 &&
            roomIdHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
            RoomOpsCodec.hexToBytes(roomIdHex).size == Envelope.ROOM_ID_SIZE

    // Ключ устройства валиден: 64 символа hex, декодируются в 32 байта (C2 —
    // устройство это пара ключей, публичный ключ 32 байта). Опечатка в конфиге
    // отсвечивается здесь, а не глубоко в крипте.
    fun deviceKeyValid(): Boolean =
        deviceKeyHex != null &&
            deviceKeyHex.length == Envelope.KEY_SIZE * 2 &&
            deviceKeyHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
            RoomOpsCodec.hexToBytes(deviceKeyHex).size == Envelope.KEY_SIZE

    // identity_id — непрозрачный идентификатор личности (его выбирает клиент),
    // форматом он не нормируется: валидатора нет намеренно.
}

// Источник конфигурации: переменные окружения, системные свойства,
// properties-файл. Приоритет (выше — важнее): env > системное свойство > файл > default.
object DialogConfigLoader {

    private const val KEY_IDENTITY = "spider.dialog.identity"
    private const val KEY_DEVICE = "spider.dialog.device"
    private const val KEY_ROOM = "spider.dialog.room"
    private const val KEY_BOOTSTRAP = "spider.dialog.bootstrap"
    private const val KEY_RELAY = "spider.dialog.relay"
    private const val KEY_LISTEN = "spider.dialog.listen"
    private const val KEY_CONFIG_FILE = "spider.dialog.config"

    private const val ENV_IDENTITY = "SPIDER_DIALOG_IDENTITY"
    private const val ENV_DEVICE = "SPIDER_DIALOG_DEVICE"
    private const val ENV_ROOM = "SPIDER_DIALOG_ROOM"
    private const val ENV_BOOTSTRAP = "SPIDER_DIALOG_BOOTSTRAP"
    private const val ENV_RELAY = "SPIDER_DIALOG_RELAY"
    private const val ENV_LISTEN = "SPIDER_DIALOG_LISTEN"
    private const val ENV_CONFIG_FILE = "SPIDER_DIALOG_CONFIG"

    // Загрузить конфиг со всех источников: файл -> системные свойства -> env.
    fun load(): DialogConfig {
        var config = DialogConfig()

        val filePath = envOrSys(ENV_CONFIG_FILE, KEY_CONFIG_FILE)
        if (filePath.isNotEmpty()) {
            config = loadFromFile(filePath, config)
        }
        config = loadFromSystemProperties(config)
        config = loadFromEnv(config)

        return config
    }

    // Только из переменных окружения.
    fun loadFromEnv(base: DialogConfig = DialogConfig()): DialogConfig =
        base.copy(
            identityIdHex = envOrDefault(ENV_IDENTITY, base.identityIdHex),
            deviceKeyHex = envOrDefault(ENV_DEVICE, base.deviceKeyHex),
            roomIdHex = envOrDefault(ENV_ROOM, base.roomIdHex),
            bootstrapAddrs = addrListOrDefault(ENV_BOOTSTRAP, base.bootstrapAddrs),
            relayAddrs = addrListOrDefault(ENV_RELAY, base.relayAddrs),
            listenAddrs = addrListOrDefault(ENV_LISTEN, base.listenAddrs)
        )

    // Из экземпляра java.util.Properties (например, из файла настроек).
    fun loadFromProperties(props: Properties, base: DialogConfig = DialogConfig()): DialogConfig =
        base.copy(
            identityIdHex = strPropOrDefault(props, KEY_IDENTITY, base.identityIdHex),
            deviceKeyHex = strPropOrDefault(props, KEY_DEVICE, base.deviceKeyHex),
            roomIdHex = strPropOrDefault(props, KEY_ROOM, base.roomIdHex),
            bootstrapAddrs = addrPropOrDefault(props, KEY_BOOTSTRAP, base.bootstrapAddrs),
            relayAddrs = addrPropOrDefault(props, KEY_RELAY, base.relayAddrs),
            listenAddrs = addrPropOrDefault(props, KEY_LISTEN, base.listenAddrs)
        )

    // Из properties-файла по пути (формат key=value, адреса через запятую или по одной на строку).
    fun loadFromFile(path: String, base: DialogConfig = DialogConfig()): DialogConfig =
        try {
            java.io.File(path).inputStream().use { stream ->
                val props = Properties()
                props.load(stream)
                loadFromProperties(props, base)
            }
        } catch (_: Exception) {
            base // файл не найден или битый — не ломаем загрузку, честная пометка через null/пусто
        }

    private fun loadFromSystemProperties(base: DialogConfig): DialogConfig =
        base.copy(
            identityIdHex = sysPropOrDefault(KEY_IDENTITY, base.identityIdHex),
            deviceKeyHex = sysPropOrDefault(KEY_DEVICE, base.deviceKeyHex),
            roomIdHex = sysPropOrDefault(KEY_ROOM, base.roomIdHex),
            bootstrapAddrs = sysAddrListOrDefault(KEY_BOOTSTRAP, base.bootstrapAddrs),
            relayAddrs = sysAddrListOrDefault(KEY_RELAY, base.relayAddrs),
            listenAddrs = sysAddrListOrDefault(KEY_LISTEN, base.listenAddrs)
        )

    // env перебивает системное свойство; оба перебивают default.
    private fun envOrSys(envKey: String, sysKey: String): String =
        envNonEmpty(envKey) ?: System.getProperty(sysKey) ?: ""

    private fun envNonEmpty(key: String): String? =
        System.getenv(key)?.takeIf { it.isNotEmpty() }

    private fun envOrDefault(key: String, default: String?): String? =
        envNonEmpty(key) ?: default

    private fun sysPropOrDefault(key: String, default: String?): String? =
        System.getProperty(key)?.takeIf { it.isNotEmpty() } ?: default

    private fun addrListOrDefault(envKey: String, default: List<String>): List<String> =
        envNonEmpty(envKey)?.let { addrLines(it) } ?: default

    private fun sysAddrListOrDefault(key: String, default: List<String>): List<String> =
        sysPropOrDefault(key, null)?.let { addrLines(it) } ?: default

    private fun strPropOrDefault(props: Properties, key: String, default: String?): String? =
        props.getProperty(key)?.takeIf { it.isNotEmpty() } ?: default

    private fun addrPropOrDefault(props: Properties, key: String, default: List<String>): List<String> =
        strPropOrDefault(props, key, null)?.let { addrLines(it) } ?: default

    // Адреса из текстового поля: по одной на строку или через запятую.
    fun addrLines(text: String): List<String> =
        text.split(',', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
}
