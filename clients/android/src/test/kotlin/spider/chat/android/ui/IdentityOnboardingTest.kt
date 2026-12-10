package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.Mnemonic

// Генерация seed-фразы общим кодом домена (C2): сгенерированная фраза должна
// проходить валидацию экрана личности и содержать 24 слова — иначе цикл
// «создать → показать → сохранить» на клиенте не замкнется.
class IdentityOnboardingTest {

    @Test
    fun generatedPhrasePassesScreenValidation() {
        val phrase = Mnemonic.generate()
        assertNull(seedPhraseViolation(phrase), phrase)
        assertEquals(24, seedPhraseWordCount(phrase))
    }

    // Восстановление из фразы: итог называет и ключ из ядра, и отпечаток для сверки
    // с экраном резервной копии — успех не имитируется.
    @Test
    fun restoreStatusNamesKeyAndFingerprintForComparison() {
        val (text, isError) = restoreStatusText(
            saved = true,
            restoredKeyHex = "aabbccddeeff00112233445566778899",
            fingerprint = "f0".repeat(32),
            fingerprintRefusal = null
        )
        assertFalse(isError, text)
        assertTrue(text.contains("aabbccddeeff0011"), text)
        assertTrue(text.contains("отпечаток личности получен из ядра"), text)
    }

    // Отпечаток из ядра не получен — причина названа, исход остаётся ошибкой.
    @Test
    fun restoreStatusSurfacesFingerprintRefusal() {
        val (text, isError) = restoreStatusText(
            saved = true,
            restoredKeyHex = "aabbccddeeff00112233445566778899",
            fingerprint = null,
            fingerprintRefusal = "личность в ядре не создана"
        )
        assertTrue(isError, text)
        assertTrue(text.contains("отпечаток не получен"), text)
        assertTrue(text.contains("личность в ядре не создана"), text)
    }

    // Фраза не сохранена либо отвергнута ядром — отказ словами, без ключа и отпечатка.
    @Test
    fun restoreStatusRefusesWithoutSavedPhraseOrCoreKey() {
        val (keystoreText, keystoreError) =
            restoreStatusText(false, null, null, null)
        assertTrue(keystoreError, keystoreText)
        assertTrue(keystoreText.contains("keystore"), keystoreText)

        val (coreText, coreError) = restoreStatusText(true, null, null, null)
        assertTrue(coreError, coreText)
        assertTrue(coreText.contains("ядро отвергло фразу"), coreText)
    }
}