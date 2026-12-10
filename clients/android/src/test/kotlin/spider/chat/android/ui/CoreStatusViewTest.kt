package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// F10 аудита клиентов: отказ ядра на Android показывался обычным текстом
// второстепенным цветом и не отличался от информационной строки. Состояние статуса
// типизировано: FAILED несёт причину и признак ошибки для ошибко-тона.
class CoreStatusViewTest {

    @Test
    fun runningStatusIsNotAnError() {
        val view = coreStatusRunning()
        assertEquals(CoreStatusKind.RUNNING, view.kind)
        assertFalse(view.isError)
        assertEquals("ядро запущено", view.text)
    }

    @Test
    fun idleStatusIsNotAnError() {
        val view = coreStatusIdle()
        assertEquals(CoreStatusKind.IDLE, view.kind)
        assertFalse(view.isError)
        assertEquals("ядро не запущено", view.text)
    }

    @Test
    fun failedStatusCarriesReasonAndErrorTone() {
        val view = coreStatusFailed("нет маршрута до bootstrap")
        assertEquals(CoreStatusKind.FAILED, view.kind)
        assertTrue(view.isError, "отказ ядра обязан отличаться от информационной строки")
        assertEquals("ядро: нет маршрута до bootstrap", view.text)
    }

    @Test
    fun failedStatusWithoutReasonStillReadsAsError() {
        // Пустая причина не должна делать отказ невидимым.
        val view = coreStatusFailed("")
        assertTrue(view.isError)
        assertEquals("ядро: отказ без причины", view.text)
    }
}