package spider.chat.android.ui

import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.ui.components.StatusTone
import spider.chat.ui.theme.SpiderDarkColors
import spider.chat.ui.theme.SpiderLightColors

// Перевод UI зоны Android на токены дизайн-системы shared: чип соединения
// (офлайн не молчит), константы UiSpec и обе цветовые схемы темы.
class UiTokensTest {

    @Test
    fun connectionChipIsOfflineWarningWithoutPeers() {
        val (tone, text) = connectionChipState(ConnectionSnapshot())
        assertEquals(StatusTone.Warning, tone)
        assertTrue(text.contains("офлайн"), "офлайн-статус обязан нести текстовую причину: $text")
    }

    @Test
    fun connectionChipIsInfoWithPeers() {
        val (tone, text) = connectionChipState(ConnectionSnapshot(connectedPeers = 2))
        assertEquals(StatusTone.Info, tone)
        assertEquals("пиры: 2", text)
    }

    @Test
    fun touchTargetMeetsMinimum() {
        assertEquals(48.dp, UiSpec.MinTouchTarget)
    }

    @Test
    fun bubbleWidthFractionIsSane() {
        assertTrue(UiSpec.BubbleMaxWidthFraction in 0.5f..0.95f)
    }

    @Test
    fun bothColorSchemesAreDistinct() {
        // Светлая и тёмная схемы темы не совпадают: переключение режима реально меняет палитру.
        assertNotEquals(SpiderLightColors.surface, SpiderDarkColors.surface)
        assertNotEquals(SpiderLightColors.onSurface, SpiderDarkColors.onSurface)
        // Контраст пары surface/onSurface в обеих схемах: цвета разные.
        assertNotEquals(SpiderLightColors.surface, SpiderLightColors.onSurface)
        assertNotEquals(SpiderDarkColors.surface, SpiderDarkColors.onSurface)
    }
}
