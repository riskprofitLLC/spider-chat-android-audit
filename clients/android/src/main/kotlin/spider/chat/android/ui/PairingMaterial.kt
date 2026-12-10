package spider.chat.android.ui

import spider.chat.android.data.PairingOutcome
import spider.chat.domain.RoomOpsCodec

// Формат текстового материала сопряжения (C2). Транспорт обмена вне спеки ядра —
// «invite-канал и UI спаривания» отданы зоне клиентов, поэтому клиент фиксирует свой
// формат блока и разбирает его строго: неизвестные и битые поля — отказ с причиной,
// а не молчаливое заполнение значениями по умолчанию.
internal const val PAIRING_OFFER_MAGIC = "SPIDER-PAIRING-OFFER v1"
internal const val PAIRING_RESPONSE_MAGIC = "SPIDER-PAIRING-RESPONSE v1"

// Материал кандидата доверенному устройству: сессию выдаёт ядро, ключи устройства —
// identity_device_keys ядра. Секретов здесь нет никогда.
data class PairingOffer(
    val sessionBytes32: ByteArray,
    // ed25519 кандидата — цель гранта связки (операция 1 спеки).
    val deviceKeyBytes32: ByteArray,
    // X25519 кандидата — адрес запечатанного ответа (операция 2 спеки).
    val x25519Bytes32: ByteArray,
    val deviceIndex: UInt
) {
    override fun equals(other: Any?): Boolean =
        other is PairingOffer &&
            sessionBytes32.contentEquals(other.sessionBytes32) &&
            deviceKeyBytes32.contentEquals(other.deviceKeyBytes32) &&
            x25519Bytes32.contentEquals(other.x25519Bytes32) &&
            deviceIndex == other.deviceIndex

    override fun hashCode(): Int =
        ((sessionBytes32.contentHashCode() * 31 + deviceKeyBytes32.contentHashCode()) * 31 +
            x25519Bytes32.contentHashCode()) * 31 + deviceIndex.hashCode()
}

// Ответ доверенного устройства кандидату: поля гранта для проверки вне конверта плюс
// полный payload операции 2 для открытия ответа секретом устройства кандидата.
data class PairingResponse(
    // ed25519 primary доверенного устройства — подпись гранта проверяется им.
    val primaryKeyBytes32: ByteArray,
    // X25519 primary — им кандидат открывает запечатанный ответ.
    val trustedX25519Bytes32: ByteArray,
    val linkedKeyBytes32: ByteArray,
    val deviceIndex: UInt,
    val timestampMs: Long,
    val signatureBytes64: ByteArray,
    val sessionBytes32: ByteArray,
    // Полный payload операции 2 спеки: префикс сессии + блоб seal_pairing_reply.
    val replyPayload: ByteArray
) {
    override fun equals(other: Any?): Boolean =
        other is PairingResponse &&
            primaryKeyBytes32.contentEquals(other.primaryKeyBytes32) &&
            trustedX25519Bytes32.contentEquals(other.trustedX25519Bytes32) &&
            linkedKeyBytes32.contentEquals(other.linkedKeyBytes32) &&
            deviceIndex == other.deviceIndex &&
            timestampMs == other.timestampMs &&
            signatureBytes64.contentEquals(other.signatureBytes64) &&
            sessionBytes32.contentEquals(other.sessionBytes32) &&
            replyPayload.contentEquals(other.replyPayload)

    override fun hashCode(): Int =
        ((((((primaryKeyBytes32.contentHashCode() * 31 +
            trustedX25519Bytes32.contentHashCode()) * 31 +
            linkedKeyBytes32.contentHashCode()) * 31 +
            deviceIndex.hashCode()) * 31 +
            timestampMs.hashCode()) * 31 +
            signatureBytes64.contentHashCode()) * 31 +
            sessionBytes32.contentHashCode()) * 31 +
            replyPayload.contentHashCode()
}

// Раскладка payload гранта (спека pairing-scheme.md §3): version(0x01) || op(0x01) ||
// index u32 LE || timestamp i64 LE || linked_key(32) || signature(64).
internal const val DEVICE_LINK_GRANT_PAYLOAD_LEN = 110
private const val DEVICE_LINK_PAYLOAD_VERSION = 0x01
private const val DEVICE_LINK_OP_GRANT = 0x01

// Поля гранта, извлечённые из payload'а ядра: trusted-сторона публикует их кандидату,
// чтобы проверка шла вне пути приёма конвертов (экспорт device_link_verify_grant).
data class GrantPayloadFields(
    val deviceIndex: UInt,
    val timestampMs: Long,
    val linkedDeviceKey: ByteArray,
    val signature: ByteArray
)

// Текст блока материала кандидата: по строкам «ключ=значение», без переносов значений.
fun encodePairingOffer(offer: PairingOffer): String = buildString {
    appendLine(PAIRING_OFFER_MAGIC)
    appendLine("session=" + RoomOpsCodec.bytesToHex(offer.sessionBytes32))
    appendLine("device-key=" + RoomOpsCodec.bytesToHex(offer.deviceKeyBytes32))
    appendLine("x25519=" + RoomOpsCodec.bytesToHex(offer.x25519Bytes32))
    append("index=" + offer.deviceIndex.toString())
}

// Текст блока ответа доверенного устройства.
fun encodePairingResponse(response: PairingResponse): String = buildString {
    appendLine(PAIRING_RESPONSE_MAGIC)
    appendLine("primary-key=" + RoomOpsCodec.bytesToHex(response.primaryKeyBytes32))
    appendLine("trusted-x25519=" + RoomOpsCodec.bytesToHex(response.trustedX25519Bytes32))
    appendLine("linked-key=" + RoomOpsCodec.bytesToHex(response.linkedKeyBytes32))
    appendLine("index=" + response.deviceIndex.toString())
    appendLine("timestamp-ms=" + response.timestampMs.toString())
    appendLine("signature=" + RoomOpsCodec.bytesToHex(response.signatureBytes64))
    appendLine("session=" + RoomOpsCodec.bytesToHex(response.sessionBytes32))
    append("reply-payload=" + RoomOpsCodec.bytesToHex(response.replyPayload))
}

// Разбор блока материала: строгий, с причиной отказа. Неизвестные и повторные ключи —
fun decodePairingOffer(text: String): PairingOutcome<PairingOffer> {
    val map = when (val fields = parseFields(text, PAIRING_OFFER_MAGIC)) {
        is PairingOutcome.Done -> fields.value
        is PairingOutcome.Refused -> return fields
    }
    val session = when (val v = hexField(map, "session", 32)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val deviceKey = when (val v = hexField(map, "device-key", 32)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val x25519 = when (val v = hexField(map, "x25519", 32)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val index = when (val v = uintField(map, "index")) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    return PairingOutcome.Done(
        PairingOffer(
            sessionBytes32 = session,
            deviceKeyBytes32 = deviceKey,
            x25519Bytes32 = x25519,
            deviceIndex = index
        )
    )
}

fun decodePairingResponse(text: String): PairingOutcome<PairingResponse> {
    val map = when (val fields = parseFields(text, PAIRING_RESPONSE_MAGIC)) {
        is PairingOutcome.Done -> fields.value
        is PairingOutcome.Refused -> return fields
    }
    val primaryKey = when (val v = hexField(map, "primary-key", 32)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val trustedX25519 = when (val v = hexField(map, "trusted-x25519", 32)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val linkedKey = when (val v = hexField(map, "linked-key", 32)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val index = when (val v = uintField(map, "index")) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val timestampMs = when (val v = longField(map, "timestamp-ms")) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val signature = when (val v = hexField(map, "signature", 64)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val session = when (val v = hexField(map, "session", 32)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val replyPayload = when (val v = bytesField(map, "reply-payload")) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    return PairingOutcome.Done(
        PairingResponse(
            primaryKeyBytes32 = primaryKey,
            trustedX25519Bytes32 = trustedX25519,
            linkedKeyBytes32 = linkedKey,
            deviceIndex = index,
            timestampMs = timestampMs,
            signatureBytes64 = signature,
            sessionBytes32 = session,
            replyPayload = replyPayload
        )
    )
}

// Разбор полей блока: первая строка — магический заголовок с версией формата.
private fun parseFields(text: String, magic: String): PairingOutcome<Map<String, String>> {
    val lines = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) {
        return PairingOutcome.Refused("материал пуст: вставьте блок сопряжения целиком")
    }
    if (lines.first() != magic) {
        return PairingOutcome.Refused(
            "материал не этого шага или другой версии: первая строка должна быть «$magic»"
        )
    }
    val map = LinkedHashMap<String, String>()
    for (line in lines.drop(1)) {
        val at = line.indexOf('=')
        if (at <= 0 || at == line.length - 1) {
            return PairingOutcome.Refused("строка материала не вида «ключ=значение»: $line")
        }
        val key = line.substring(0, at)
        val value = line.substring(at + 1)
        if (key in map) {
            return PairingOutcome.Refused("поле «$key» повторяется в материале")
        }
        map[key] = value
    }
    val unknown = map.keys - KNOWN_OFFER_KEYS - KNOWN_RESPONSE_KEYS
    if (unknown.isNotEmpty()) {
        return PairingOutcome.Refused(
            "неизвестные поля материала: " + unknown.sorted().joinToString(", ")
        )
    }
    return PairingOutcome.Done(map)
}

private val KNOWN_OFFER_KEYS = setOf("session", "device-key", "x25519", "index")
private val KNOWN_RESPONSE_KEYS = setOf(
    "primary-key", "trusted-x25519", "linked-key", "index", "timestamp-ms", "signature",
    "session", "reply-payload"
)

// Поле обязано быть: отсутствие named причины лучше молчащего значения по умолчанию.
private fun required(map: Map<String, String>, key: String): PairingOutcome<String> {
    val value = map[key]
        ?: return PairingOutcome.Refused("в материале нет обязательного поля «$key»")
    return PairingOutcome.Done(value)
}

// Hex-поле точной длины в байтах: регистр любой, разделители и пробелы не принимаются.
private fun hexField(map: Map<String, String>, key: String, byteLength: Int): PairingOutcome<ByteArray> {
    val raw = when (val v = required(map, key)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    if (raw.length != byteLength * 2 || !isHexDigits(raw)) {
        return PairingOutcome.Refused(
            "поле «$key»: ожидается $byteLength байт hex (${byteLength * 2} символов), получено ${raw.length}"
        )
    }
    return PairingOutcome.Done(RoomOpsCodec.hexToBytes(raw))
}

// Hex-поле произвольной длины (payload ответа): только чётное число hex-символов.
private fun bytesField(map: Map<String, String>, key: String): PairingOutcome<ByteArray> {
    val raw = when (val v = required(map, key)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    if (raw.isEmpty() || raw.length % 2 != 0 || !isHexDigits(raw)) {
        return PairingOutcome.Refused("поле «$key»: ожидается hex без пробелов, получено «$raw»")
    }
    return PairingOutcome.Done(RoomOpsCodec.hexToBytes(raw))
}

// Целое без знака: строго цифры, иначе отказ (знак и мусор не молчаливое ноль).
private fun uintField(map: Map<String, String>, key: String): PairingOutcome<UInt> {
    val raw = when (val v = required(map, key)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val parsed = raw.toUIntOrNull()
        ?: return PairingOutcome.Refused("поле «$key»: ожидается целое число 0..4294967295, получено «$raw»")
    return PairingOutcome.Done(parsed)
}

private fun longField(map: Map<String, String>, key: String): PairingOutcome<Long> {
    val raw = when (val v = required(map, key)) {
        is PairingOutcome.Done -> v.value
        is PairingOutcome.Refused -> return v
    }
    val parsed = raw.toLongOrNull()
        ?: return PairingOutcome.Refused("поле «$key»: ожидается целое число, получено «$raw»")
    return PairingOutcome.Done(parsed)
}

internal fun isHexDigits(value: String): Boolean =
    value.isNotEmpty() && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

// Разбор payload'а гранта по раскладке спеки §3: trusted-сторона извлекает из выхода
// ядра поля, которые кандидат проверит вне пути приёма конвертов.
fun parseGrantPayload(payload: ByteArray): PairingOutcome<GrantPayloadFields> {
    if (payload.size != DEVICE_LINK_GRANT_PAYLOAD_LEN) {
        return PairingOutcome.Refused(
            "payload гранта должен быть ровно $DEVICE_LINK_GRANT_PAYLOAD_LEN байт, " +
                "получено ${payload.size}"
        )
    }
    if (payload[0] != DEVICE_LINK_PAYLOAD_VERSION.toByte()) {
        return PairingOutcome.Refused(
            "неизвестная версия payload гранта: ${payload[0].toInt() and 0xFF}"
        )
    }
    if (payload[1] != DEVICE_LINK_OP_GRANT.toByte()) {
        return PairingOutcome.Refused(
            "payload не операции grant: op=${payload[1].toInt() and 0xFF}"
        )
    }
    val index = readU32Le(payload, 2)
    val timestampMs = readI64Le(payload, 6)
    val linkedKey = payload.copyOfRange(14, 46)
    val signature = payload.copyOfRange(46, DEVICE_LINK_GRANT_PAYLOAD_LEN)
    return PairingOutcome.Done(
        GrantPayloadFields(
            deviceIndex = index,
            timestampMs = timestampMs,
            linkedDeviceKey = linkedKey,
            signature = signature
        )
    )
}

// little-endian чтение целых из payload'а (спека §3: мультибайтовые поля LE).
private fun readU32Le(bytes: ByteArray, at: Int): UInt =
    (((bytes[at].toInt() and 0xFF)) or
        ((bytes[at + 1].toInt() and 0xFF) shl 8) or
        ((bytes[at + 2].toInt() and 0xFF) shl 16) or
        ((bytes[at + 3].toInt() and 0xFF) shl 24)).toUInt()

private fun readI64Le(bytes: ByteArray, at: Int): Long {
    var value = 0L
    for (i in 7 downTo 0) {
        value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
    }
    return value
}
