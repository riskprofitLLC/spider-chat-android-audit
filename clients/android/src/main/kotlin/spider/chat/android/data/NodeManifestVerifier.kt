package spider.chat.android.data

import spider.chat.domain.InfraNodeKey
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64

// Подписанный список узлов плана §1 и Фазы 6 (F-z81 аудита): зона A6 раздаёт
// /manifest и /manifest.pub, но клиенты адреса не проверяли вовсе — подмена
// файла настроек уводила участника на узлы атакующего. Здесь клиентская половина:
// разбор документа, каноническая форма байт в байт как CanonicalJSON зоны A6,
// проверка ECDSA P-256/SHA-256 и срока действия.

// Алгоритм подписи манифеста (образец internal/manifest зоны A6).
const val MANIFEST_ALGORITHM = "SHA256withECDSA-P256"

// Потолок размера документа при загрузке — как maxManifestBytes у A6.
const val MANIFEST_MAX_BYTES = 1 shl 20

// Порядок группы P-256: закреплённый ключ обязан быть этой кривой.
private val P256_FIELD_PRIME = BigInteger(
    "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff",
    16
)


// Узел подписанного списка: multiaddr, публичный ключ узла и вид (bootstrap/relay).
data class ManifestNode(
    val addr: String,
    val pubkey: String,
    val kind: String = ""
)

// Разобранный подписанный список. expiresAtText хранится дословно из документа:
// каноническая форма отдаёт его обратно без переформатирования, поэтому подпись
// сходится с байтами, которые подписывал инструмент A6.
data class NodeManifest(
    val nodes: List<ManifestNode>,
    val version: Int,
    val expiresAtText: String,
    val expiresAtMs: Long,
    val algorithm: String,
    val keyId: String,
    val signatureValueB64: String
)

// Результат разбора документа: причина отказа либо готовый список.
sealed interface NodeManifestParse {
    data class Ok(val manifest: NodeManifest) : NodeManifestParse
    data class Bad(val reason: String) : NodeManifestParse
}

private class ManifestJsonError(message: String) : Exception(message)

// Минимальный разбор JSON фиксированной схемы манифеста. org.json в хостовых
// тестах зоны не работает (заглушка android.jar), а документ простой —
// свой разбор даёт полный контроль над строгостью и не тянет зависимостей.
private class ManifestJson(private val src: String) {
    private var pos = 0

    fun parseDocument(): Any? {
        skipWs()
        val value = parseValue()
        skipWs()
        if (pos != src.length) throw ManifestJsonError("лишние данные после документа")
        return value
    }

    private fun skipWs() {
        while (pos < src.length) {
            when (src[pos]) {
                ' ', '\t', '\n', '\r' -> pos++
                else -> return
            }
        }
    }

    private fun parseValue(): Any? {
        skipWs()
        if (pos >= src.length) throw ManifestJsonError("неожиданный конец документа")
        return when (val c = src[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else ->
                if (c == '-' || c in '0'..'9') parseNumber()
                else throw ManifestJsonError("неожиданный символ '$c'")
        }
    }

    private fun literal(word: String, value: Any?): Any? {
        if (!src.startsWith(word, pos)) throw ManifestJsonError("ожидалось $word")
        pos += word.length
        return value
    }

    private fun parseObject(): Map<String, Any?> {
        pos++ // '{'
        val out = LinkedHashMap<String, Any?>()
        skipWs()
        if (peek() == '}') {
            pos++
            return out
        }
        while (true) {
            skipWs()
            if (peek() != '"') throw ManifestJsonError("ключ объекта — строка")
            val key = parseString()
            skipWs()
            if (peek() != ':') throw ManifestJsonError("после ключа ожидалось ':'")
            pos++
            out[key] = parseValue()
            skipWs()
            when (peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return out
                }
                else -> throw ManifestJsonError("в объекте ожидалось ',' или '}'")
            }
        }
    }

    private fun parseArray(): List<Any?> {
        pos++ // '['
        val out = mutableListOf<Any?>()
        skipWs()
        if (peek() == ']') {
            pos++
            return out
        }
        while (true) {
            out.add(parseValue())
            skipWs()
            when (peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return out
                }
                else -> throw ManifestJsonError("в массиве ожидалось ',' или ']'")
            }
        }
    }

    private fun peek(): Char? = if (pos < src.length) src[pos] else null

    private fun parseNumber(): Any {
        val start = pos
        if (peek() == '-') pos++
        while (pos < src.length && src[pos] in '0'..'9') pos++
        var integral = true
        if (peek() == '.') {
            integral = false
            pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
        }
        if (peek() == 'e' || peek() == 'E') {
            integral = false
            pos++
            if (peek() == '+' || peek() == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
        }
        val text = src.substring(start, pos)
        return if (integral) text.toLong() else text.toDouble()
    }

    // Разбор строки JSON с раскрытием escape-последовательностей.
    private fun parseString(): String {
        pos++ // '"'
        val out = StringBuilder()
        while (true) {
            if (pos >= src.length) throw ManifestJsonError("строка не закрыта")
            when (val c = src[pos]) {
                '"' -> {
                    pos++
                    return out.toString()
                }
                '\\' -> {
                    pos++
                    if (pos >= src.length) throw ManifestJsonError("escape в конце строки")
                    when (val esc = src[pos]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (pos + 4 >= src.length) throw ManifestJsonError("\\u без четырёх цифр")
                            val hex = src.substring(pos + 1, pos + 5)
                            val code = hex.toIntOrNull(16)
                                ?: throw ManifestJsonError("\\u с неверными цифрами")
                            out.append(code.toChar())
                            pos += 4
                        }
                        else -> throw ManifestJsonError("неизвестный escape \\$esc")
                    }
                    pos++
                }
                else -> {
                    out.append(c)
                    pos++
                }
            }
        }
    }
}

// Разбор документа манифеста со строгими проверками схемы.
fun parseNodeManifest(json: String): NodeManifestParse =
    try {
        NodeManifestParse.Ok(parseStrict(json))
    } catch (e: ManifestJsonError) {
        NodeManifestParse.Bad(e.message ?: "манифест не разбирается")
    } catch (e: Exception) {
        // Неожиданная форма документа не должна ронять вызывающий поток.
        NodeManifestParse.Bad(e.message ?: "манифест не разбирается")
    }

private fun parseStrict(json: String): NodeManifest {
    if (json.length > MANIFEST_MAX_BYTES + 1) {
        throw ManifestJsonError("манифест больше $MANIFEST_MAX_BYTES байт")
    }
    val root = ManifestJson(json).parseDocument() as? Map<*, *>
        ?: throw ManifestJsonError("корень манифеста — объект")

    val nodesRaw = root["nodes"] as? List<*>
        ?: throw ManifestJsonError("список nodes отсутствует")
    if (nodesRaw.isEmpty()) throw ManifestJsonError("пустой список узлов")
    val nodes = nodesRaw.map { nodeRaw ->
        val node = nodeRaw as? Map<*, *> ?: throw ManifestJsonError("узел — объект")
        val addr = node["addr"] as? String ?: throw ManifestJsonError("у узла нет addr")
        if (addr.isEmpty()) throw ManifestJsonError("пустой addr узла")
        val pubkey = node["pubkey"] as? String ?: throw ManifestJsonError("у узла нет pubkey")
        if (pubkey.isEmpty()) throw ManifestJsonError("пустой pubkey узла")
        ManifestNode(addr = addr, pubkey = pubkey, kind = node["kind"] as? String ?: "")
    }

    val version = when (val raw = root["version"]) {
        is Long ->
            if (raw <= 0 || raw > Int.MAX_VALUE) {
                throw ManifestJsonError("version должен быть положительным целым")
            } else {
                raw.toInt()
            }
        else -> throw ManifestJsonError("version — целое число")
    }

    val expiresAtText = root["expires_at"] as? String
        ?: throw ManifestJsonError("expires_at обязателен")
    val expiresAtMs = try {
        Instant.parse(expiresAtText).toEpochMilli()
    } catch (e: Exception) {
        throw ManifestJsonError("expires_at не разбирается как RFC3339: ${e.message}")
    }

    val signature = root["signature"] as? Map<*, *>
        ?: throw ManifestJsonError("подпись отсутствует")
    val algorithm = signature["algorithm"] as? String ?: ""
    if (algorithm != MANIFEST_ALGORITHM) {
        throw ManifestJsonError("неподдерживаемый алгоритм \"$algorithm\"")
    }
    val signatureValueB64 = signature["value"] as? String ?: ""
    if (signatureValueB64.isEmpty()) throw ManifestJsonError("пустая подпись")

    return NodeManifest(
        nodes = nodes,
        version = version,
        expiresAtText = expiresAtText,
        expiresAtMs = expiresAtMs,
        algorithm = algorithm,
        keyId = signature["key_id"] as? String ?: "",
        signatureValueB64 = signatureValueB64
    )
}

// Каноническая форма манифеста байт в байт как CanonicalJSON зоны A6 (Go):
// порядок полей структур nodes/version/expires_at и addr/pubkey/kind в узле,
// компактные разделители, HTML-экранирование выключено, пустой kind опускается
// (omitempty), завершающего перевода строки нет.
fun canonicalNodeManifestJson(
    nodes: List<ManifestNode>,
    version: Int,
    expiresAtText: String
): String = buildString {
    append("{\"nodes\":[")
    nodes.forEachIndexed { index, node ->
        if (index > 0) append(',')
        append("{\"addr\":").append(goJsonString(node.addr))
        append(",\"pubkey\":").append(goJsonString(node.pubkey))
        if (node.kind.isNotEmpty()) append(",\"kind\":").append(goJsonString(node.kind))
        append('}')
    }
    append("],\"version\":").append(version)
    append(",\"expires_at\":").append(goJsonString(expiresAtText))
    append('}')
}

// Кодирование строки по правилам Go json с SetEscapeHTML(false): кавычки и
// обратный слэш экранируются, управляющие символы — короткой формой либо
// \u00xx со строчным hex, < > & проходят как есть, U+2028/U+2029 экранируются
// всегда (так делает Go независимо от escapeHTML).
internal fun goJsonString(value: String): String {
    val out = StringBuilder(value.length + 2)
    out.append('"')
    var index = 0
    while (index < value.length) {
        val c = value[index]
        when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' -> out.append(String.format("\\u%04x", c.code))
            c == '\u2028' -> out.append("\\u2028")
            c == '\u2029' -> out.append("\\u2029")
            else -> out.append(c)
        }
        index++
    }
    out.append('"')
    return out.toString()
}

// Разбор закреплённого публичного ключа манифеста из PEM (PKIX). Причина отказа
// либо null — тогда ключ на руках.
fun parseManifestPublicKey(pem: String): PublicKey? {
    val body = pem.substringAfter("-----BEGIN PUBLIC KEY-----", "")
        .substringBefore("-----END PUBLIC KEY-----")
        .replace("\n", "").replace("\r", "").trim()
    if (body.isEmpty()) return null
    val der = try {
        Base64.getDecoder().decode(body)
    } catch (e: IllegalArgumentException) {
        return null
    }
    val key = try {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    } catch (e: Exception) {
        return null
    }
    // Кривая обязана быть P-256: иначе подпись проверяется не той группой.
    val ecKey = key as? java.security.interfaces.ECPublicKey ?: return null
    val field = ecKey.params.curve.field as? java.security.spec.ECFieldFp ?: return null
    if (field.getP() != P256_FIELD_PRIME) return null
    return key
}

// Проверка подписи разобранного манифеста закреплённым ключом. Причина отказа
// либо null.
fun nodeManifestSignatureReason(manifest: NodeManifest, publicKey: PublicKey): String? {
    val signatureBytes = try {
        Base64.getDecoder().decode(manifest.signatureValueB64)
    } catch (e: IllegalArgumentException) {
        return "подпись не base64: ${e.message}"
    }
    if (signatureBytes.isEmpty()) return "пустая подпись"
    val canonical = canonicalNodeManifestJson(
        manifest.nodes,
        manifest.version,
        manifest.expiresAtText
    ).toByteArray(Charsets.UTF_8)
    val verifier = try {
        Signature.getInstance("SHA256withECDSA")
    } catch (e: Exception) {
        return "верификатор ECDSA недоступен: ${e.message}"
    }
    verifier.initVerify(publicKey)
    verifier.update(canonical)
    return if (verifier.verify(signatureBytes)) {
        null
    } else {
        "подпись манифеста не сходится"
    }
}

// Проверка срока действия по времени вызывающего. Причина отказа либо null.
fun nodeManifestFreshnessReason(manifest: NodeManifest, nowMs: Long): String? =
    if (manifest.expiresAtMs > nowMs) {
        null
    } else {
        "срок действия манифеста истёк: ${manifest.expiresAtText}"
    }

// Компонент /p2p/<peerID> ищется по протоколу, а не с конца: у relay-адреса
// после него идёт /p2p-circuit (такой поиск сделан у A6 в pubkeyBase64FromAddr).
internal fun peerIdOfNodeAddr(addr: String): String? {
    val parts = addr.split('/')
    var index = 1
    while (index + 1 < parts.size) {
        if (parts[index] == "p2p" && parts[index + 1].isNotEmpty()) return parts[index + 1]
        index += 2
    }
    return null
}

// Связывание pubkey узла с идентичностью адреса (F-z100): base64(pubkey) обязан
// совпасть с 32-байтовым ключом ed25519, извлечённым из peer ID адреса. Пока
// ключ подписи манифеста доверенный, поле декоративное; при компрометации ключа
// подпись сможет направить peer ID на произвольный адрес — это ловит проверка.
// Сама сверка — общая точка домена (InfraNodeKey.declaredPubkeyMatchesAddr);
// компонент /p2p/<peerID> ищется здесь по протоколу, потому что разбор общего
// домена берёт последний /p2p/ и не принимает хвост /p2p-circuit relay-адреса.
internal fun nodePubkeyBindingReason(node: ManifestNode): String? {
    val peerId = peerIdOfNodeAddr(node.addr)
        ?: return "в адресе узла нет peer ID: ${node.addr}"
    val marker = "/p2p/$peerId"
    val cut = node.addr.indexOf(marker)
    // Адрес до компонента peer ID включительно: общему домену хвост /p2p-circuit мешает.
    val canonicalAddr = if (cut >= 0) node.addr.substring(0, cut + marker.length) else node.addr
    return if (InfraNodeKey.declaredPubkeyMatchesAddr(node.pubkey, canonicalAddr)) {
        null
    } else {
        "pubkey узла не совпадает с ключом peer ID ${node.addr}"
    }
}

// Первый узел документа, чей pubkey не связан с адресом. Причина либо null.
fun nodeManifestNodesBindingReason(manifest: NodeManifest): String? =
    manifest.nodes.firstNotNullOfOrNull { node -> nodePubkeyBindingReason(node) }

// Загрузка документа по HTTP с потолком размера и таймаутами. Тело либо причина.
fun fetchNodeManifestBody(
    urlString: String,
    connectTimeoutMs: Int = 3000,
    readTimeoutMs: Int = 3000
): Pair<String?, String?> {
    return try {
        val url = URL(urlString)
        val connection = url.openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.instanceFollowRedirects = false
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                return Pair(null, "HTTP $code")
            }
            val stream = connection.inputStream ?: return Pair(null, "пустой ответ")
            // Потолок проверяем на ходе чтения: readBytes(limit) в Kotlin читает
            // до конца потока, а параметр — только намёк на размер буфера.
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val read = stream.read(chunk)
                if (read < 0) break
                if (buffer.size() + read > MANIFEST_MAX_BYTES) {
                    return Pair(null, "манифест больше $MANIFEST_MAX_BYTES байт")
                }
                buffer.write(chunk, 0, read)
            }
            Pair(String(buffer.toByteArray(), Charsets.UTF_8), null)
        } finally {
            connection.disconnect()
        }
    } catch (e: IOException) {
        Pair(null, e.message ?: "сеть недоступна")
    } catch (e: Exception) {
        Pair(null, e.message ?: "загрузка не удалась")
    }
}

// Полный клиентский путь F-z81 одним вызовом: загрузка, разбор, проверка подписи
// закреплённым ключом и срока действия. Проверенный список либо причина отказа —
// вызывающий при отказе обязан оставить прежние адреса, а не подменять их.
fun fetchVerifiedNodeManifest(
    urlString: String,
    publicKeyPem: String,
    nowMs: Long,
    connectTimeoutMs: Int = 3000,
    readTimeoutMs: Int = 3000
): Pair<NodeManifest?, String?> {
    val publicKey = parseManifestPublicKey(publicKeyPem)
        ?: return Pair(null, "закреплённый ключ манифеста не разбирается как P-256")
    val (body, fetchReason) = fetchNodeManifestBody(urlString, connectTimeoutMs, readTimeoutMs)
    if (body == null) return Pair(null, fetchReason ?: "загрузка не удалась")
    return when (val parsed = parseNodeManifest(body)) {
        is NodeManifestParse.Bad -> Pair(null, parsed.reason)
        is NodeManifestParse.Ok -> {
            val manifest = parsed.manifest
            nodeManifestSignatureReason(manifest, publicKey)?.let { reason ->
                return Pair(null, reason)
            }
            nodeManifestFreshnessReason(manifest, nowMs)?.let { reason ->
                return Pair(null, reason)
            }
            nodeManifestNodesBindingReason(manifest)?.let { reason ->
                return Pair(null, reason)
            }
            Pair(manifest, null)
        }
    }
}
