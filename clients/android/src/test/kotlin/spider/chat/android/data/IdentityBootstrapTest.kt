package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

// Решение старта личности процесса (C2): валидная фраза в хранилище —
// восстановление, иначе создание новой. Фразы берутся из векторных кейсов ядра.
class IdentityBootstrapTest {

    @Test
    fun blankPhraseCreatesNewIdentity() {
        assertEquals(
            IdentityBootstrap.Start.CreateNew,
            IdentityBootstrap.resolve(null)
        )
        assertEquals(
            IdentityBootstrap.Start.CreateNew,
            IdentityBootstrap.resolve("   ")
        )
    }

    @Test
    fun validPhraseRestoresIdentity() {
        val phrase = vectorMnemonic("crypto-identity-from-seed-01.json")
        val start = IdentityBootstrap.resolve(phrase)
        assertTrue(start is IdentityBootstrap.Start.Restore, "валидная фраза -> восстановление")
        start as IdentityBootstrap.Start.Restore
        assertEquals(phrase.trim(), start.phrase)
    }

    @Test
    fun badChecksumPhraseDoesNotRestore() {
        // Фраза с неверной контрольной суммой не должна порождать личность (F-27).
        val phrase = vectorMnemonic("crypto-identity-from-seed-bad-checksum-01.json")
        assertEquals(
            IdentityBootstrap.Start.CreateNew,
            IdentityBootstrap.resolve(phrase),
            "битая контрольная сумма -> новая личность, а не молчаливый отказ"
        )
    }

    @Test
    fun shortPhraseDoesNotRestore() {
        val phrase = vectorMnemonic("crypto-identity-from-seed-short-phrase-01.json")
        assertEquals(
            IdentityBootstrap.Start.CreateNew,
            IdentityBootstrap.resolve(phrase)
        )
    }

    @Test
    fun wordsOfSplitsPhraseIgnoringExtraSpaces() {
        val words = IdentityBootstrap.wordsOf("  abandon   ability\nable ")
        assertEquals(listOf("abandon", "ability", "able"), words)
    }

    private fun vectorMnemonic(fileName: String): String {
        val file = File(vectorPath(fileName))
        assert(file.isFile) { "вектор не найден: $file" }
        val text = file.readText()
        // Значение поля "mnemonic" — многострочное в JSON; берём до закрывающей кавычки.
        val token = "\"mnemonic\""
        val start = text.indexOf(token).also { assert(it >= 0) { "нет поля mnemonic" } }
        val quoteStart = text.indexOf('"', start + token.length).also { assert(it >= 0) }
        val quoteEnd = text.indexOf('"', quoteStart + 1).also { assert(it >= 0) }
        return text.substring(quoteStart + 1, quoteEnd)
            .replace("\\n", " ").replace("\\\"", "\"")
    }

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