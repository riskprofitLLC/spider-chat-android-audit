package spider.chat.android.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// Решение watchdog'а выживания swarm (F-17): проверяет живучесть и сервиса, и ядра —
// раньше смотрел только на флаг сервиса, поэтому «выживание» держало уведомление,
// но не связь.
class SwarmWatchdogTest {

    @Test
    fun deadServiceStartsForegroundService() {
        assertEquals(
            WatchdogAction.START_SERVICE,
            watchdogAction(serviceRunning = false, coreRunning = false)
        )
    }

    @Test
    fun deadServiceWithLiveCoreStillStartsService() {
        // Ядро живо, а сервис мёртв: FGS нужен заново — он же держит foreground-режим.
        assertEquals(
            WatchdogAction.START_SERVICE,
            watchdogAction(serviceRunning = false, coreRunning = true)
        )
    }

    @Test
    fun liveServiceWithoutCoreRestartsSwarm() {
        assertEquals(
            WatchdogAction.RESTART_CORE,
            watchdogAction(serviceRunning = true, coreRunning = false)
        )
    }

    @Test
    fun liveServiceAndCoreDoNothing() {
        assertEquals(
            WatchdogAction.NONE,
            watchdogAction(serviceRunning = true, coreRunning = true)
        )
    }

    // F-17: причина восстановления watchdog'а видна пользователю уведомлением,
    // а не только в logcat — у каждого действия есть текст, у NONE его нет.
    @Test
    fun survivalNoticeTextForEachRecoveryAction() {
        assertEquals(
            "Фоновый сервис остановлен системой — перезапускаем узел",
            survivalNotice(WatchdogAction.START_SERVICE)
        )
        assertEquals(
            "Ядро swarm остановлено — перезапускаем связь",
            survivalNotice(WatchdogAction.RESTART_CORE)
        )
        assertEquals(null, survivalNotice(WatchdogAction.NONE))
    }
}