package spider.chat.android.data

import spider.chat.domain.Mnemonic

// Решение старта личности процесса (C2): валидная фраза в хранилище —
// восстановление личности ядром, иначе создание новой. Решение принимается до
// core_start: keypair транспорта берётся из личности и после старта не меняется.
object IdentityBootstrap {

    sealed interface Start {
        object CreateNew : Start

        data class Restore(val phrase: String) : Start
    }

    fun resolve(storedPhrase: String?): Start {
        if (storedPhrase.isNullOrBlank()) return Start.CreateNew
        // Невалидная фраза не должна порождать личность ни на одной платформе (F-27):
        // общая проверка домена — 24 слова, словарь BIP-39, контрольная сумма.
        if (Mnemonic.violation(storedPhrase) != null) return Start.CreateNew
        return Start.Restore(storedPhrase)
    }

    // Слова фразы для uniffi identity_restore.
    fun wordsOf(phrase: String): List<String> =
        phrase.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    // Явное разрешение эфемерной личности для автоматизации (паритет с desktop
    // SPIDER_ALLOW_EPHEMERAL): без него отсутствие фразы — не повод молча
    // создавать новую личность на каждый старт (F2 аудита 2026-12-02).
    fun ephemeralAllowed(env: Map<String, String> = System.getenv()): Boolean =
        env["SPIDER_ALLOW_EPHEMERAL"]?.trim()?.lowercase() in setOf("1", "true", "yes", "on")

    // Личность настроена: валидная фраза в хранилище либо явное разрешение эфемерной.
    // Невалидная фраза личностью не считается (паритет с desktop: онбординг).
    fun identityConfigured(storedPhrase: String?, env: Map<String, String> = System.getenv()): Boolean =
        resolve(storedPhrase) is Start.Restore || ephemeralAllowed(env)
}