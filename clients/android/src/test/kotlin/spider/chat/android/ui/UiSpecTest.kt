package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.domain.MediaStatus

// Чистые хелперы локальной UI-спецификации (UiSpec): бейдж непрочитанных и
// признак ошибочного статуса передачи — хост-тесты, компоузблы не покрываем.
class UiSpecTest {

    @Test
    fun unreadBadgeShowsCountAsIs() {
        assertEquals("1", unreadBadgeText(1))
        assertEquals("7", unreadBadgeText(7))
        assertEquals("99", unreadBadgeText(99))
    }

    @Test
    fun unreadBadgeCapsAtNinetyNinePlus() {
        assertEquals("99+", unreadBadgeText(100))
        assertEquals("99+", unreadBadgeText(1000))
    }

    @Test
    fun onlyFailedTransferIsError() {
        assertTrue(transferStatusIsError(MediaStatus.FAILED))
        assertFalse(transferStatusIsError(MediaStatus.PENDING))
        assertFalse(transferStatusIsError(MediaStatus.RECEIVING))
        assertFalse(transferStatusIsError(MediaStatus.RECEIVED))
        assertFalse(transferStatusIsError(MediaStatus.DELETED))
    }
}

// Время пузыря и значок статуса доставки: смысл несут значок и подпись,
// поэтому проверяем и то, и другое на чистом коде без устройства.
class UiSpecDeliveryVisualTest {

    @Test
    fun bubbleTimeUsesExplicitZone() {
        // 2026-11-30T18:33:00Z в UTC — метка не зависит от часов машины.
        val ms = 1764441180000L
        assertEquals("18:33", bubbleTimeText(ms, java.time.ZoneOffset.UTC))
    }

    @Test
    fun bubbleTimePadsHoursAndMinutes() {
        val ms = java.time.ZonedDateTime.of(
            2026, 1, 2, 3, 5, 0, 0, java.time.ZoneOffset.UTC
        ).toInstant().toEpochMilli()
        assertEquals("03:05", bubbleTimeText(ms, java.time.ZoneOffset.UTC))
    }

    @Test
    fun deliveryIconDiffersByState() {
        assertEquals("⏳", deliveryStatusIcon(null, sfWaiting = false))
        // Отданное транспорту без подтверждения — «отправлено» (одна галочка).
        assertEquals("✓", deliveryStatusIcon(spider.chat.domain.MessageDelivery.Sent, sfWaiting = false))
        assertEquals("⏳", deliveryStatusIcon(null, sfWaiting = true))
        assertEquals(
            "✓✓",
            deliveryStatusIcon(spider.chat.domain.MessageDelivery.Delivered(1L), sfWaiting = false)
        )
        assertEquals(
            "✕",
            deliveryStatusIcon(spider.chat.domain.MessageDelivery.Failed("повторы исчерпаны"), sfWaiting = false)
        )
    }

    @Test
    fun failedStatusKeepsErrorIconEvenWhenSfWaiting() {
        // Ошибка терминальна: она не должна выглядеть как «ждёт».
        assertEquals(
            "✕",
            deliveryStatusIcon(spider.chat.domain.MessageDelivery.Failed("нет маршрута"), sfWaiting = true)
        )
    }
}
