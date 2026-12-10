package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

// Префикс identity-multihash ed25519-публичного ключа в PeerId (12D3KooW...) —
// тот же префикс закреплён в ядре и у A6 при извлечении ключа из peer ID.
private val ED25519_MH_PREFIX_TEST =
    byteArrayOf(0x00, 0x24, 0x08, 0x01, 0x12, 0x20)

private const val BASE58_ALPHABET_TEST =
    "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

// Ключ узла стенда: детерминированные 32 байта — пары адрес/pubkey связаны верно.
private fun nodeKey(tag: Int): ByteArray = ByteArray(32) { index -> (index + tag).toByte() }

private fun base58EncodeTest(bytes: ByteArray): String {
    var zeros = 0
    while (zeros < bytes.size && bytes[zeros] == 0.toByte()) zeros++
    var number = BigInteger(
        1,
        if (bytes.size > zeros) bytes.copyOfRange(zeros, bytes.size) else byteArrayOf(0)
    )
    val digits = StringBuilder()
    while (number > BigInteger.ZERO) {
        val (quotient, remainder) = number.divideAndRemainder(BigInteger.valueOf(58))
        digits.append(BASE58_ALPHABET_TEST[remainder.toInt()])
        number = quotient
    }
    repeat(zeros) { digits.append('1') }
    return digits.reverse().toString()
}

// PeerId инлайн-ключа ed25519: identity-multihash protobuf-обёртки ключа.
private fun peerIdOfKey(key32: ByteArray): String =
    base58EncodeTest(ED25519_MH_PREFIX_TEST + key32)

// Адрес узла с правильно связанным pubkey: /p2p/<peerId> того же ключа.
private fun boundAddr(key32: ByteArray, port: Int): String =
    "/ip4/10.0.2.2/tcp/$port/p2p/${peerIdOfKey(key32)}"

// Подписант документов теста: своя пара P-256, публичный PEM идёт в репозиторий
// как закреплённый ключ. Вектор межъязыковой совместимости с инструментом A6
// покрыт отдельно в NodeManifestVerifierTest.
private class ManifestSigner {
    private val keyPair: java.security.KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    val publicPem: String = buildString {
        append("-----BEGIN PUBLIC KEY-----\n")
        Base64.getMimeEncoder().encodeToString(keyPair.public.encoded)
            .chunked(64)
            .forEach { append(it).append('\n') }
        append("-----END PUBLIC KEY-----\n")
    }

    // Документ целиком: каноническая форма подписана приватным ключом, подпись
    // добавлена полем signature — порядок полей как у раздачи A6.
    fun sign(nodes: List<ManifestNode>, version: Int, expiresAtText: String): String {
        val canonical = canonicalNodeManifestJson(nodes, version, expiresAtText)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(canonical.toByteArray(Charsets.UTF_8))
        val valueB64 = Base64.getEncoder().encodeToString(signer.sign())
        return canonical.dropLast(1) +
            ",\"signature\":{\"algorithm\":\"SHA256withECDSA-P256\"," +
            "\"key_id\":\"a4-test\",\"value\":\"$valueB64\"}}"
    }
}

// Фиксированное «сейчас» теста: 2035 ещё не наступила, 2020 — давно прошло.
private const val NOW_MS = 1_800_000_000_000L

private class FakeStore : KeyValueStore {
    val values = LinkedHashMap<String, String>()
    override fun getString(key: String): String? = values[key]
    override fun putString(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

private class Fixture {
    val signer = ManifestSigner()
    private val keyA = nodeKey(1)
    private val keyB = nodeKey(7)

    // Связанные пары адрес/pubkey двух узлов списка.
    private fun nodes(): List<ManifestNode> = listOf(
        ManifestNode(boundAddr(keyA, 4011), Base64.getEncoder().encodeToString(keyA)),
        ManifestNode(boundAddr(keyB, 4012), Base64.getEncoder().encodeToString(keyB))
    )

    // Документ с правильно связанными парами и верной подписью закреплённым ключом.
    fun signedDoc(version: Int = 1, expiresAtText: String = "2035-01-01T00:00:00Z"): String =
        signer.sign(nodes(), version, expiresAtText)

    // Документ с верной подписью, но pubkey одного узла не совпадает с peer ID.
    fun unboundPubkeyDoc(): String {
        val nodes = listOf(
            ManifestNode(boundAddr(keyA, 4011), Base64.getEncoder().encodeToString(keyB)),
            ManifestNode(boundAddr(keyB, 4012), Base64.getEncoder().encodeToString(keyB))
        )
        return signer.sign(nodes, version = 1, expiresAtText = "2035-01-01T00:00:00Z")
    }

    // Подписанный документ с подменённым адресом узла — подпись перестаёт сходиться.
    fun tamperedDoc(): String =
        signedDoc().replace("/tcp/4011/", "/tcp/4999/")

    // Просроченный документ с верной подписью и связанными парами.
    fun expiredDoc(): String =
        signer.sign(nodes(), version = 7, expiresAtText = "2020-01-01T00:00:00Z")

    // Адреса связанных узлов в порядке документа — эталон для verifiedBootstrapAddrs.
    fun addrs(): List<String> =
        nodes().map { it.addr }}

private fun repository(
    fixture: Fixture,
    store: KeyValueStore,
    fetcher: (String) -> Pair<String?, String?>
): NodeListRepository =
    NodeListRepository(
        store = store,
        pinnedKeyPem = { fixture.signer.publicPem },
        nowMs = { NOW_MS },
        fetcher = fetcher
    )

class NodeListRepositoryTest {

    // Пустой кэш — честный «не проверен», адресов нет.
    @Test
    fun emptyCacheIsNotVerified() {
        val fixture = Fixture()
        val repo = repository(fixture, FakeStore()) { _, -> Pair(null, "сеть недоступна") }
        val status = repo.cachedStatus()
        assertFalse(status.verified)
        assertEquals("нет", status.source)
        assertTrue(status.reason.isNotEmpty())
        assertTrue(repo.verifiedBootstrapAddrs().isEmpty())
    }

    // Проверенный кэш отдаёт состав списка и его адреса для конфига ядра.
    @Test
    fun verifiedCacheProvidesAddrsAndStatus() {
        val fixture = Fixture()
        val doc = fixture.signedDoc()
        val store = FakeStore().apply {
            putString(NodeListRepository.KEY_MANIFEST_JSON, doc)
        }
        val repo = repository(fixture, store) { _, -> Pair(null, "нет") }
        val status = repo.cachedStatus()
        assertTrue(status.verified)
        assertEquals(2, status.nodeCount)
        assertEquals(1, status.version)
        assertEquals("2035-01-01T00:00:00Z", status.expiresAtText)
        assertEquals(fixture.addrs(), repo.verifiedBootstrapAddrs())
    }

    // Подменённый узел ломает подпись: адреса из такого документа не выдаются.
    @Test
    fun tamperedCacheIsRejected() {
        val fixture = Fixture()
        val store = FakeStore().apply {
            putString(NodeListRepository.KEY_MANIFEST_JSON, fixture.tamperedDoc())
        }
        val repo = repository(fixture, store) { _, -> Pair(null, "нет") }
        assertFalse(repo.cachedStatus().verified)
        assertTrue(repo.cachedStatus().reason.isNotEmpty())
        assertTrue(repo.verifiedBootstrapAddrs().isEmpty())
    }

    // Просроченный список не используется даже с верной подписью.
    @Test
    fun expiredCacheIsRejected() {
        val fixture = Fixture()
        val store = FakeStore().apply {
            putString(NodeListRepository.KEY_MANIFEST_JSON, fixture.expiredDoc())
        }
        val repo = repository(fixture, store) { _, -> Pair(null, "нет") }
        assertFalse(repo.cachedStatus().verified)
        assertTrue(repo.cachedStatus().reason.isNotEmpty())
        assertTrue(repo.verifiedBootstrapAddrs().isEmpty())
    }

    // Успешное обновление по сети проверяет документ и пишет его в кэш.
    @Test
    fun refreshSuccessCachesAndVerifies() {
        val fixture = Fixture()
        val doc = fixture.signedDoc()
        val store = FakeStore()
        var requestedUrl = ""
        val repo = repository(fixture, store) { url ->
            requestedUrl = url
            Pair(doc, null)
        }
        val status = repo.refresh("http://127.0.0.1:18080/manifest")
        assertTrue(status.verified)
        assertEquals("сеть", status.source)
        assertEquals(2, status.nodeCount)
        assertEquals("http://127.0.0.1:18080/manifest", requestedUrl)
        assertEquals(doc, store.values[NodeListRepository.KEY_MANIFEST_JSON])
        assertTrue(repo.cachedStatus().verified)
    }

    // Неудача сети не трогает кэш: клиент остаётся на последнем проверенном списке.
    @Test
    fun refreshFailureKeepsPreviousCache() {
        val fixture = Fixture()
        val doc = fixture.signedDoc()
        val store = FakeStore().apply {
            putString(NodeListRepository.KEY_MANIFEST_JSON, doc)
        }
        val repo = repository(fixture, store) { _, -> Pair(null, "HTTP 500") }
        val status = repo.refresh("http://127.0.0.1:18080/manifest")
        assertFalse(status.verified)
        assertEquals("HTTP 500", status.reason)
        assertTrue(repo.cachedStatus().verified)
    }

    // Подменённый документ из сети не попадает в кэш вовсе.
    @Test
    fun refreshRejectsTamperedWithoutCaching() {
        val fixture = Fixture()
        val store = FakeStore()
        val repo = repository(fixture, store) { _, -> Pair(fixture.tamperedDoc(), null) }
        val status = repo.refresh("http://127.0.0.1:18080/manifest")
        assertFalse(status.verified)
        assertTrue(status.reason.isNotEmpty())
        assertTrue(store.values.isEmpty())
    }

    // Просроченный документ из сети не попадает в кэш.
    @Test
    fun refreshRejectsExpired() {
        val fixture = Fixture()
        val store = FakeStore()
        val repo = repository(fixture, store) { _, -> Pair(fixture.expiredDoc(), null) }
        val status = repo.refresh("http://127.0.0.1:18080/manifest")
        assertFalse(status.verified)
        assertTrue(status.reason.isNotEmpty())
        assertTrue(store.values.isEmpty())
    }

    // Пустой адрес манифеста отсекается без обращения к сети.
    @Test
    fun blankUrlDoesNotFetch() {
        val fixture = Fixture()
        var calls = 0
        val repo = repository(fixture, FakeStore()) { _, ->
            calls += 1
            Pair(fixture.signedDoc(), null)
        }
        val status = repo.refresh("   ")
        assertFalse(status.verified)
        assertTrue(status.reason.isNotEmpty())
        assertEquals(0, calls)
    }

    // F-z100: документ с верной подписью, но pubkey узла не совпадает с ключом
    // peer ID его адреса, отвергается и в кэш не пишется.
    @Test
    fun refreshRejectsUnboundPubkey() {
        val fixture = Fixture()
        val store = FakeStore()
        val repo = repository(fixture, store) { _, -> Pair(fixture.unboundPubkeyDoc(), null) }
        val status = repo.refresh("http://127.0.0.1:18080/manifest")
        assertFalse(status.verified)
        assertTrue(status.reason.contains("pubkey"), status.reason)
        assertTrue(store.values.isEmpty())
    }

    // Тот же документ в кэше не выдаёт адреса: перепроверка на каждое чтение.
    @Test
    fun unboundPubkeyCacheIsRejected() {
        val fixture = Fixture()
        val store = FakeStore().apply {
            putString(NodeListRepository.KEY_MANIFEST_JSON, fixture.unboundPubkeyDoc())
            putString(NodeListRepository.KEY_MANIFEST_SOURCE, "сеть")
        }
        val repo = repository(fixture, store) { _, -> Pair(null, "нет") }
        assertFalse(repo.cachedStatus().verified)
        assertTrue(repo.cachedStatus().reason.contains("pubkey"), repo.cachedStatus().reason)
        assertTrue(repo.verifiedBootstrapAddrs().isEmpty())
    }

    // F-z99: старый подписанный документ в окне TTL не вытесняет новый кэш —
    // клиент остаётся на проверенном списке с отказом в пояснении статуса.
    @Test
    fun refreshRefusesVersionRollback() {
        val fixture = Fixture()
        val cachedDoc = fixture.signedDoc(version = 5)
        val oldDoc = fixture.signedDoc(version = 1)
        val store = FakeStore().apply {
            putString(NodeListRepository.KEY_MANIFEST_JSON, cachedDoc)
            putString(NodeListRepository.KEY_MANIFEST_SOURCE, "сеть")
        }
        val repo = repository(fixture, store) { _, -> Pair(oldDoc, null) }
        val status = repo.refresh("http://127.0.0.1:18080/manifest")
        assertTrue(status.verified)
        assertEquals(5, status.version)
        assertTrue(status.note.contains("откат версии"), status.note)
        assertEquals(cachedDoc, store.values[NodeListRepository.KEY_MANIFEST_JSON])
    }

    // Документ той же или новой версии кэш обновляет — список растёт.
    @Test
    fun refreshAcceptsSameOrNewerVersion() {
        val fixture = Fixture()
        val cachedDoc = fixture.signedDoc(version = 1)
        val newerDoc = fixture.signedDoc(version = 5)
        val store = FakeStore().apply {
            putString(NodeListRepository.KEY_MANIFEST_JSON, cachedDoc)
            putString(NodeListRepository.KEY_MANIFEST_SOURCE, "сеть")
        }
        val repo = repository(fixture, store) { _, -> Pair(newerDoc, null) }
        val status = repo.refresh("http://127.0.0.1:18080/manifest")
        assertTrue(status.verified)
        assertEquals(5, status.version)
        assertTrue(status.note.isEmpty(), status.note)
        assertEquals(newerDoc, store.values[NodeListRepository.KEY_MANIFEST_JSON])
    }
}
