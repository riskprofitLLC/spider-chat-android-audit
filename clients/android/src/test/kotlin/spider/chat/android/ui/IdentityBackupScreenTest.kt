package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// Экран резервной копии личности (C2/F14): фраза и отпечаток берутся из ядра, поэтому
// тексты экрана обязаны называть источник и предупреждать о ценности секрета.
class IdentityBackupScreenTest {

    @Test
    fun seedWordsAreNumberedSixPerLine() {
        val words = List(24) { "word$it" }
        val text = seedWordsGridText(words)
        val lines = text.split("\n")
        assertEquals(4, lines.size, "24 слова по 6 в строке")
        assertTrue(lines[0].startsWith("1. word0"), lines[0])
        assertTrue(lines[0].contains("6. word5"), lines[0])
        assertTrue(lines[3].contains("24. word23"), lines[3])
    }

    @Test
    fun fingerprintCaptionNamesCanonAndValue() {
        val caption = fingerprintCaption("ab".repeat(32))
        assertTrue(caption.contains("ab".repeat(32)), caption)
        assertTrue(caption.contains("канона фразы", ignoreCase = true), caption)
    }

    @Test
    fun sourceNoticeSaysWordsComeFromCore() {
        val notice = backupSourceNotice()
        assertTrue(notice.contains("ядра", ignoreCase = true), notice)
        assertTrue(notice.contains("24 слова", ignoreCase = true), notice)
        // Экран не притворяется самостоятельным хранилищем фразы.
        assertFalse(notice.contains("сохранена в приложении", ignoreCase = true), notice)
    }

    @Test
    fun warningNoticeWarnsAboutSecretValue() {
        val notice = backupWarningNotice()
        assertTrue(notice.contains("восстанавливает личность", ignoreCase = true), notice)
        assertTrue(notice.contains("подсмотреть", ignoreCase = true), notice)
    }

    @Test
    fun shownNoticeCarriesTime() {
        val atMs = 1760000000000L
        val text = backupShownNotice(atMs)
        assertTrue(text.startsWith("показано:"), text)
        assertEquals(bubbleTimeText(atMs), text.removePrefix("показано: "))
    }
}
