package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

// Межъязыковой вектор зоны A6 (tools/netinfra/testdata/manifest_vector.json):
// документ, подписанный инструментом Go, и ожидаемые канонические байты. Тест
// доказывает, что клиентская каноническая форма совпадает байт в байт.
private const val VECTOR_DOC =
    "{\"nodes\":[{\"addr\":\"/ip4/203.0.113.10/tcp/4001/p2p/" +
        "12D3KooWExampleBootstrapPeer000000000000000000000001\"," +
        "\"pubkey\":\"CAESQFB1YmxpY2tleQ==\"}," +
        "{\"addr\":\"/ip4/203.0.113.11/tcp/4001/p2p/" +
        "12D3KooWExampleRelayPeer0000000000000000000000002\"," +
        "\"pubkey\":\"CAESQFJlbGF5a2V5MQ==\"}]," +
        "\"version\":1,\"expires_at\":\"2027-06-01T12:00:00Z\"," +
        "\"signature\":{\"algorithm\":\"SHA256withECDSA-P256\",\"key_id\":\"a6-test-2026\"," +
        "\"value\":\"MEYCIQDY7mB3tvVTohGaSpNpwRWaK0bxFQKE1jY8c80nzLcY3AIhAOD1LcxmkIuF9" +
        "vlptAWSM2a1m09egdyHXBHJAQOfFBaj\"}}"

private const val EXPECTED_CANONICAL =
    "{\"nodes\":[{\"addr\":\"/ip4/203.0.113.10/tcp/4001/p2p/" +
        "12D3KooWExampleBootstrapPeer000000000000000000000001\"," +
        "\"pubkey\":\"CAESQFB1YmxpY2tleQ==\"}," +
        "{\"addr\":\"/ip4/203.0.113.11/tcp/4001/p2p/" +
        "12D3KooWExampleRelayPeer0000000000000000000000002\"," +
        "\"pubkey\":\"CAESQFJlbGF5a2V5MQ==\"}]," +
        "\"version\":1,\"expires_at\":\"2027-06-01T12:00:00Z\"}"

// Публичный ключ вектра (seed 0123...cdef), PKIX PEM.
private const val PINNED_KEY_PEM =
    "-----BEGIN PUBLIC KEY-----\n" +
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE2M0S6lxn8vigDBEkiT7c+mdUxNbO\n" +
        "3mvhO98ilcgQqX+lqJ0tKjYMDKmk1sfJ7Uso0+GZ1mJ/LmltaJwxClsPSA==\n" +
        "-----END PUBLIC KEY-----\n"

// Другой ключ P-256 (seed fedc...3210): подпись вектра им не проверяется.
private const val OTHER_KEY_PEM =
    "-----BEGIN PUBLIC KEY-----\n" +
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEVXsRkGPPfKnxMbTE42kX6bLFP5eZ\n" +
        "ogB+e/7ARL4e1UEEGXodyKfxQwuHeMKQTUSMdlS527GdcZDkn+JxU3ykng==\n" +
        "-----END PUBLIC KEY-----\n"

// Канонический боевой ключ подписи манифеста раздачи (решение оператора по
// F-z98, коммит A6 b817151): умолчание key_id bootstrap, детерминированный seed
// стенда. Байты сняты с /manifest.pub живого стенда зоны A6 и сверены с
// контрактным этапом 49 (стабильность между перезапусками).
private const val CANONICAL_STAND_PUBKEY_PEM =
    "-----BEGIN PUBLIC KEY-----\n" +
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEXToXrqFRMADccH2YwYNs8ymKryKu\n" +
        "ke5qeRGUaTK+JNu9Bj60Bct/0WmPI9eJ7p/T4JQ2/9j+1CGmJTkrrqUchQ==\n" +
        "-----END PUBLIC KEY-----"

// Значения полей манифеста для тестов связывания: подпись и срок в них не
// проверяются, важны только узлы.
private const val MANIFEST_EXPIRES_TEST = "2035-01-01T00:00:00Z"
private const val MANIFEST_EXPIRES_MS_TEST = 2050000000000L
private const val MANIFEST_KEY_ID_TEST = "a4-test"
private const val MANIFEST_SIGNATURE_TEST = "MEUCIQ=="

class NodeManifestVerifierTest {

    // F-z98: закреплённый в assets ключ обязан побайтово совпадать с каноническим
    // ключом раздачи — иначе клиент отвергает каждый настоящий манифест. Прежний
    // ключ (key_id spider-netinfra-2026) этим гардом заменён на канонический.
    @Test
    fun pinnedAssetMatchesCanonicalStandKey() {
        val asset = locatePinnedAsset()
        val pem = asset.readText().replace("\r\n", "\n").trim()
        assertEquals(
            CANONICAL_STAND_PUBKEY_PEM.replace("\r\n", "\n").trim(),
            pem,
            "assets/manifest.pub обязан быть каноническим ключом раздачи (F-z98)"
        )
        assertNotNull(parseManifestPublicKey(pem), "канонический ключ разбирается как P-256")
    }

    // Файл ассета ищем от рабочего каталога теста вверх: хост-тест не умеет
    // читать Android-assets, поэтому сверяется сам файл на диске.
    private fun locatePinnedAsset(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "clients/android/src/main/assets/manifest.pub")
            if (candidate.isFile) return candidate
            val same = File(dir, "src/main/assets/manifest.pub")
            if (same.isFile) return same
            dir = dir.parentFile
        }
        throw AssertionError("не найден clients/android/src/main/assets/manifest.pub")
    }

    // Каноническая форма разобранного вектра — байт в байт как ожидает Go (A6).
    @Test
    fun canonicalFormMatchesGoVector() {
        val parsed = parseNodeManifest(VECTOR_DOC)
        assertTrue(parsed is NodeManifestParse.Ok, parsed.toString())
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        assertEquals(
            EXPECTED_CANONICAL,
            canonicalNodeManifestJson(manifest.nodes, manifest.version, manifest.expiresAtText)
        )
    }

    // Подпись вектра сходится с закреплённым ключом — путь приёма рабочий.
    @Test
    fun vectorSignatureVerifiesWithPinnedKey() {
        val parsed = parseNodeManifest(VECTOR_DOC)
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        val key = requireNotNull(parseManifestPublicKey(PINNED_KEY_PEM)) { "закреплённый ключ разбирается" }
        assertNull(nodeManifestSignatureReason(manifest, key))
    }

    // Подменённый узел ломает подпись: адреса из документа менять нельзя.
    @Test
    fun tamperedNodeBreaksSignature() {
        val parsed = parseNodeManifest(VECTOR_DOC)
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        val tampered = manifest.copy(
            nodes = listOf(
                ManifestNode(
                    addr = "/ip4/203.0.113.10/tcp/4001/p2p/12D3KooWAttackerPeer00000000000000000000001",
                    pubkey = "CAESQFB1YmxpY2tleQ=="
                ),
                manifest.nodes[1]
            )
        )
        val key = requireNotNull(parseManifestPublicKey(PINNED_KEY_PEM)) { "закреплённый ключ разбирается" }
        assertNotNull(nodeManifestSignatureReason(tampered, key))
    }

    // Чужой ключ P-256 подпись не подтверждает.
    @Test
    fun wrongKeyRejectsSignature() {
        val parsed = parseNodeManifest(VECTOR_DOC)
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        val key = requireNotNull(parseManifestPublicKey(OTHER_KEY_PEM)) { "другой ключ разбирается" }
        assertNotNull(nodeManifestSignatureReason(manifest, key))
    }

    // Срок действия: непросроченный вектор проходит, просроченный — нет.
    @Test
    fun freshnessChecksExpiry() {
        val parsed = parseNodeManifest(VECTOR_DOC)
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        assertNull(nodeManifestFreshnessReason(manifest, manifest.expiresAtMs - 1000L))
        assertNotNull(nodeManifestFreshnessReason(manifest, manifest.expiresAtMs + 1000L))
    }

    // Непросроченность по документу из будущего не зависит от времени теста.
    @Test
    fun vectorIsFreshAtAnyReasonableNow() {
        val parsed = parseNodeManifest(VECTOR_DOC)
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        assertNull(nodeManifestFreshnessReason(manifest, System.currentTimeMillis()))
    }

    // Пустой список узлов отклоняется.
    @Test
    fun emptyNodesRejected() {
        val doc =
            "{\"nodes\":[],\"version\":1,\"expires_at\":\"2027-06-01T12:00:00Z\"," +
                "\"signature\":{\"algorithm\":\"SHA256withECDSA-P256\",\"key_id\":\"x\"," +
                "\"value\":\"MEUCIQ==\"}}"
        assertTrue(parseNodeManifest(doc) is NodeManifestParse.Bad)
    }

    // Неположительный version отклоняется.
    @Test
    fun nonPositiveVersionRejected() {
        val doc =
            "{\"nodes\":[{\"addr\":\"/ip4/1.2.3.4/tcp/1/p2p/x\",\"pubkey\":\"QQ==\"}]," +
                "\"version\":0,\"expires_at\":\"2027-06-01T12:00:00Z\"," +
                "\"signature\":{\"algorithm\":\"SHA256withECDSA-P256\",\"key_id\":\"x\"," +
                "\"value\":\"MEUCIQ==\"}}"
        assertTrue(parseNodeManifest(doc) is NodeManifestParse.Bad)
    }
    // --- F-z100: связывание pubkey узла с peer ID адреса ---

    // Префикс identity-multihash ed25519-ключа в PeerId (как в ядре и у A6).
    private val mhPrefix = byteArrayOf(0x00, 0x24, 0x08, 0x01, 0x12, 0x20)

    private val alphabet =
        "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    private fun b58(bytes: ByteArray): String {
        var zeros = 0
        while (zeros < bytes.size && bytes[zeros] == 0.toByte()) zeros++
        var number = java.math.BigInteger(
            1,
            if (bytes.size > zeros) bytes.copyOfRange(zeros, bytes.size) else byteArrayOf(0)
        )
        val out = StringBuilder()
        while (number > java.math.BigInteger.ZERO) {
            val (q, r) = number.divideAndRemainder(java.math.BigInteger.valueOf(58))
            out.append(alphabet[r.toInt()])
            number = q
        }
        repeat(zeros) { out.append('1') }
        return out.reverse().toString()
    }

    private fun peerIdOf(key32: ByteArray): String = b58(mhPrefix + key32)

    private fun b64(bytes: ByteArray): String =
        java.util.Base64.getEncoder().encodeToString(bytes)

    // Связанная пара проходит: base64(pubkey) равен ключу из peer ID адреса.
    @Test
    fun boundPubkeyPassesBinding() {
        val key = ByteArray(32) { (it + 3).toByte() }
        val node =
            ManifestNode("/ip4/10.0.2.2/tcp/4011/p2p/${peerIdOf(key)}", b64(key))
        assertNull(nodePubkeyBindingReason(node))
    }

    // Чужой pubkey у того же адреса отклоняется с причиной про pubkey.
    @Test
    fun mismatchedPubkeyRejectedByBinding() {
        val keyA = ByteArray(32) { (it + 3).toByte() }
        val keyB = ByteArray(32) { (it + 9).toByte() }
        val node =
            ManifestNode("/ip4/10.0.2.2/tcp/4011/p2p/${peerIdOf(keyA)}", b64(keyB))
        val reason = nodePubkeyBindingReason(node)
        assertNotNull(reason)
        assertTrue(reason!!.contains("pubkey"), reason)
    }

    // Адрес без компонента /p2p/ связать нечем.
    @Test
    fun addrWithoutPeerIdRejectedByBinding() {
        val key = ByteArray(32) { (it + 3).toByte() }
        val node = ManifestNode("/ip4/10.0.2.2/tcp/4011", b64(key))
        assertNotNull(nodePubkeyBindingReason(node))
    }

    // PeerId не от инлайн-ключа ed25519 (мультихэш sha256) отклоняется.
    @Test
    fun nonEd25519PeerIdRejectedByBinding() {
        val key = ByteArray(32) { (it + 3).toByte() }
        val sha256Multihash = byteArrayOf(0x12, 0x20) + key
        val node =
            ManifestNode("/ip4/10.0.2.2/tcp/4011/p2p/${b58(sha256Multihash)}", b64(key))
        assertNotNull(nodePubkeyBindingReason(node))
    }

    // Relay-адрес с /p2p-circuit после /p2p/<id> разбирается по протоколу.
    @Test
    fun relayCircuitAddrStillFindsPeerId() {
        val key = ByteArray(32) { (it + 3).toByte() }
        val node =
            ManifestNode(
                "/ip4/10.0.2.2/tcp/4011/p2p/${peerIdOf(key)}/p2p-circuit",
                b64(key)
            )
        assertNull(nodePubkeyBindingReason(node))
    }

    // Документ целиком: причина указывает на первый несвязанный узел.
    @Test
    fun manifestNodesBindingReasonReportsFirstBadNode() {
        val keyA = ByteArray(32) { (it + 3).toByte() }
        val keyB = ByteArray(32) { (it + 9).toByte() }
        val good =
            ManifestNode("/ip4/10.0.2.2/tcp/4011/p2p/${peerIdOf(keyA)}", b64(keyA))
        val bad =
            ManifestNode("/ip4/10.0.2.2/tcp/4012/p2p/${peerIdOf(keyB)}", b64(keyA))
        val manifest =
            NodeManifest(
                nodes = listOf(good, bad),
                version = 1,
                expiresAtText = MANIFEST_EXPIRES_TEST,
                expiresAtMs = MANIFEST_EXPIRES_MS_TEST,
                algorithm = MANIFEST_ALGORITHM,
                keyId = MANIFEST_KEY_ID_TEST,
                signatureValueB64 = MANIFEST_SIGNATURE_TEST
            )
        // D4 (аудит AUDIT-deep-step5-2026-11-27): раньше тест только собирал
        // фикстуры без вызова и assert — физически не мог упасть.
        val reason = nodeManifestNodesBindingReason(manifest)
        assertNotNull(reason, "манифест с несвязанным узлом обязан отклоняться")
        assertTrue(reason!!.contains("pubkey"), reason)
        assertNull(nodeManifestNodesBindingReason(manifest.copy(nodes = listOf(good))))
    }

    // --- D4 (аудит AUDIT-deep-step5-2026-11-27): вакуумные входы верификатора ---

    private fun assertParseBad(doc: String, reasonPart: String) {
        val parsed = parseNodeManifest(doc)
        assertTrue(parsed is NodeManifestParse.Bad, "ожидался отказ разбора: $doc")
        val reason = (parsed as NodeManifestParse.Bad).reason
        assertTrue(reason.contains(reasonPart), "причина \"$reason\" должна содержать \"$reasonPart\"")
    }

    // Отсутствующий манифест: загрузка не удалась — вызывающий обязан оставить
    // прежние адреса, вернув (null, причина), а не бросить исключение.
    @Test
    fun absentManifestFailsAtFetch() {
        val (manifest, reason) =
            fetchVerifiedNodeManifest("not-a-url", PINNED_KEY_PEM, System.currentTimeMillis())
        assertNull(manifest)
        assertNotNull(reason)
    }

    // Пустой документ (в т.ч. из пустого тела ответа) — отказ с конкретной причиной.
    @Test
    fun emptyManifestRejected() {
        assertParseBad("", "неожиданный конец документа")
        assertParseBad("   \n ", "неожиданный конец документа")
    }

    // Пустой объект: обязательного списка nodes нет.
    @Test
    fun emptyObjectManifestRejected() {
        assertParseBad("{}", "список nodes отсутствует")
    }

    // Битый JSON: обрезанный документ, мусор вместо JSON, данные после корня.
    @Test
    fun malformedManifestRejected() {
        assertParseBad("{\"nodes\":[", "неожиданный конец документа")
        assertParseBad("это не json", "неожиданный символ")
        assertParseBad("{} {}", "лишние данные после документа")
    }

    // Битое значение обязательного поля: expires_at не RFC3339.
    @Test
    fun malformedExpiresAtRejected() {
        val doc =
            "{\"nodes\":[{\"addr\":\"/ip4/1.2.3.4/tcp/1/p2p/x\",\"pubkey\":\"QQ==\"}]," +
                "\"version\":1,\"expires_at\":\"не-дата\"," +
                "\"signature\":{\"algorithm\":\"SHA256withECDSA-P256\",\"value\":\"MEUCIQ==\"}}"
        assertParseBad(doc, "expires_at")
    }

    // Неожиданные поля (контракт C1: игнорируются): разбор Ok, каноническая
    // форма их не включает, подпись вектора сходится — лишние поля не ломают
    // ни канонизацию, ни проверку подписи.
    @Test
    fun unexpectedFieldsIgnored() {
        val withExtras = VECTOR_DOC
            .replace("{\"addr\":", "{\"note\":\"лишнее\",\"addr\":")
            .replace("\"version\":1", "\"version\":1,\"comment\":\"лишний корневой\"")
            .replace("\"signature\":{", "\"signature\":{\"extra\":42,")
        val parsed = parseNodeManifest(withExtras)
        assertTrue(parsed is NodeManifestParse.Ok, parsed.toString())
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        assertEquals(
            EXPECTED_CANONICAL,
            canonicalNodeManifestJson(manifest.nodes, manifest.version, manifest.expiresAtText)
        )
        val key = requireNotNull(parseManifestPublicKey(PINNED_KEY_PEM)) { "ключ разбирается" }
        assertNull(nodeManifestSignatureReason(manifest, key))
    }

    // Манифест, подписанный неизвестным ключом: отказ с точной причиной, а не
    // молчаливый проход или исключение.
    @Test
    fun unknownSigningKeyRejectedWithExactReason() {
        val parsed = parseNodeManifest(VECTOR_DOC)
        val manifest = (parsed as NodeManifestParse.Ok).manifest
        val key = requireNotNull(parseManifestPublicKey(OTHER_KEY_PEM)) { "чужой ключ разбирается" }
        assertEquals("подпись манифеста не сходится", nodeManifestSignatureReason(manifest, key))
    }

    // --- F-z97: позиция Android по полю pubkey ---

    // Пустой pubkey узла отклоняется на разборе: узел без публичного ключа
    // неидентифицируем (его же нельзя связать с peer ID адреса, F-z100).
    @Test
    fun emptyPubkeyRejected() {
        val doc =
            "{\"nodes\":[{\"addr\":\"/ip4/1.2.3.4/tcp/1/p2p/x\",\"pubkey\":\"\"}]," +
                "\"version\":1,\"expires_at\":\"2027-06-01T12:00:00Z\"," +
                "\"signature\":{\"algorithm\":\"SHA256withECDSA-P256\",\"key_id\":\"x\"," +
                "\"value\":\"MEUCIQ==\"}}"
        assertTrue(parseNodeManifest(doc) is NodeManifestParse.Bad)
    }

    // Отсутствие самого поля pubkey у узла — тот же отказ, позиция не зависит
    // от формы документа.
    @Test
    fun missingPubkeyFieldRejected() {
        val doc =
            "{\"nodes\":[{\"addr\":\"/ip4/1.2.3.4/tcp/1/p2p/x\"}]," +
                "\"version\":1,\"expires_at\":\"2027-06-01T12:00:00Z\"," +
                "\"signature\":{\"algorithm\":\"SHA256withECDSA-P256\",\"key_id\":\"x\"," +
                "\"value\":\"MEUCIQ==\"}}"
        assertTrue(parseNodeManifest(doc) is NodeManifestParse.Bad)
    }

}
