package spider.chat.android.ui

import spider.chat.domain.Mnemonic

// Проверка seed-фразы восстановления личности (C2) общим кодом домена:
// 24 слова, словарь BIP-39, контрольная сумма (F-27 аудита). null — валидна.
fun seedPhraseViolation(phrase: String): String? = Mnemonic.violation(phrase)

fun seedPhraseWordCount(phrase: String): Int =
    phrase.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size

// Итог восстановления личности словами: сохранение фразы, ключ из ядра и отпечаток
// для сверки с экраном резервной копии. Чистая функция — проверяется без Compose.
internal fun restoreStatusText(
    saved: Boolean,
    restoredKeyHex: String?,
    fingerprint: String?,
    fingerprintRefusal: String?
): Pair<String, Boolean> {
    val base = when {
        !saved -> "не удалось сохранить фразу (keystore)" to true
        restoredKeyHex == null -> "ядро отвергло фразу восстановления" to true
        else ->
            "фраза сохранена; личность применится при следующем старте ядра " +
                "(ключ: ${restoredKeyHex.take(16)}…)" to false
    }
    val suffix = when {
        restoredKeyHex == null -> ""
        fingerprint != null -> "; отпечаток личности получен из ядра — сверьте с резервной копией"
        fingerprintRefusal != null -> "; отпечаток не получен: $fingerprintRefusal"
        else -> ""
    }
    return (base.first + suffix) to (base.second || fingerprintRefusal != null)
}