package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.security.KeyPairGenerator

// Верификатор подписи автора конверта (C1, остаток F-25): чистый Ed25519 без
// провайдера JCA «EdDSA» (его нет на Android младше API 33 при minSdk 26).
// Доказательства: эталонные векторы ядра + сверка с JDK на случайных ключах.
class Ed25519VerifierTest {

    @Test
    fun repositoryVectorWithValidSignaturePasses() {
        val vector = vector("crypto-ed25519-verify-01.json")
        assertTrue(
            Ed25519Verifier.verify(
                vector.publicKey,
                vector.message,
                vector.signature
            ),
            "эталонная подпись ядра должна проходить проверку"
        )
    }

    @Test
    fun repositoryVectorWithForgedSignatureIsRejected() {
        val vector = vector("crypto-ed25519-verify-bad-01.json")
        assertFalse(
            Ed25519Verifier.verify(
                vector.publicKey,
                vector.message,
                vector.signature
            ),
            "подделанная подпись обязана отвергаться"
        )
    }

    @Test
    fun agreesWithJdkOnRandomKeysAndMessages() {
        val generator = KeyPairGenerator.getInstance("EdDSA")
        generator.initialize(255)
        repeat(8) { attempt ->
            val keyPair = generator.generateKeyPair()
            // SubjectPublicKeyInfo -> сырые 32 байта: последние 32 байта ключа.
            val authorKey = keyPair.public.encoded.takeLast(32).toByteArray()
            val message = "spider-chat f25 $attempt".toByteArray()
            val signature = java.security.Signature.getInstance("EdDSA").run {
                initSign(keyPair.private)
                update(message)
                sign()
            }
            assertTrue(
                Ed25519Verifier.verify(authorKey, message, signature),
                "JDK-подпись должна проходить (попытка $attempt)"
            )
            // Подделка: флип бита в сообщении и в подписи.
            assertFalse(Ed25519Verifier.verify(authorKey, "tampered".toByteArray(), signature))
            val brokenSig = signature.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            assertFalse(Ed25519Verifier.verify(authorKey, message, brokenSig))
        }
    }

    @Test
    fun wrongSizesAreRejected() {
        val vector = vector("crypto-ed25519-verify-01.json")
        assertFalse(Ed25519Verifier.verify(ByteArray(31), vector.message, vector.signature))
        assertFalse(Ed25519Verifier.verify(vector.publicKey, vector.message, ByteArray(63)))
    }

    private data class Vector(
        val publicKey: ByteArray,
        val message: ByteArray,
        val signature: ByteArray
    )

    private fun vector(fileName: String): Vector {
        val file = File(vectorPath(fileName))
        assert(file.isFile) { "вектор не найден: $file" }
        // Мини-разбор JSON без зависимости от сериализатора в тесте зоны.
        val text = file.readText()
        fun field(name: String): String =
            Regex("\"$name\"\\s*:\\s*\"([0-9a-fA-F]*)\"").find(text)?.groupValues?.get(1)
                ?: error("поле $name не найдено в $fileName")
        return Vector(
            publicKey = hexToBytes(field("public_key_hex")),
            message = hexToBytes(field("message_hex")),
            signature = hexToBytes(field("signature_hex"))
        )
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // Юнит-тест идёт из каталога модуля; fallback ищет каталог vectors вверх по дереву.
    private fun vectorPath(fileName: String): String {
        val direct = File("../../tests/vectors/crypto/$fileName")
        if (direct.isFile) return direct.path
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (true) {
            val candidate = File(dir, "tests/vectors/crypto/$fileName")
            if (candidate.isFile) return candidate.path
            val parent = dir.parentFile ?: break
            dir = parent
        }
        return direct.path
    }
}