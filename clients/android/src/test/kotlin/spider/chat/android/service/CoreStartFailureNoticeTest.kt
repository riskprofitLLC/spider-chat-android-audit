package spider.chat.android.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// F15 аудита клиентов: падение старта ядра в foreground-сервисе гасилось в logcat,
// а постоянное уведомление продолжало утверждать «сервис жив». Причина отказа
// теперь называется пользователю — уведомлением и состоянием приложения.
class CoreStartFailureNoticeTest {

    @Test
    fun noticeNamesTheCoreFailureAndItsReason() {
        val notice = coreStartFailureNotice(IllegalStateException("ядро уже запущено"))
        assertTrue(notice.contains("Ядро swarm не запущено"), notice)
        assertTrue(notice.contains("ядро уже запущено"), notice)
    }

    @Test
    fun noticeFallsBackToExceptionKindWhenMessageIsEmpty() {
        // Исключение без сообщения не должно давать пустую причину.
        val notice = coreStartFailureNotice(RuntimeException())
        assertTrue(notice.contains("RuntimeException"), notice)
        assertFalse(notice.endsWith(": "), notice)
    }

    @Test
    fun blankMessageIsNotShownAsReason() {
        val notice = coreStartFailureNotice(RuntimeException("   "))
        assertEquals("Ядро swarm не запущено: RuntimeException", notice)
    }
}