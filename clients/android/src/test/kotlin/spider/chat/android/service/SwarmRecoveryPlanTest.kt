package spider.chat.android.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// План восстановления связи после событий выживания (F-17/F6): по нему работают
// FGS, boot-receiver и контроллер — тест фиксирует состав шагов каждого события.
class SwarmRecoveryPlanTest {

    // Убийство процесса: сервис поднимается заново (START_STICKY), его onStartCommand
    // стартует ядро, прерванная отправка возвращается в очередь и дренаж повторяет.
    @Test
    fun processKillRestartsCoreAndResumesOutbox() {
        val plan = recoveryPlan(SurvivalEvent.PROCESS_KILL)
        assertTrue(RecoveryStep.START_CORE in plan)
        assertTrue(RecoveryStep.RECOVER_INTERRUPTED_OUTBOX in plan)
        assertTrue(RecoveryStep.DRAIN_PENDING_OUTBOX in plan)
        // Сервис уже поднят системой — свой старт и watchdog план не требует.
        assertFalse(RecoveryStep.START_FOREGROUND_SERVICE in plan)
        assertFalse(RecoveryStep.SCHEDULE_WATCHDOG in plan)
    }

    // Перезагрузка: кроме ядра план обязан поднять FGS и watchdog — холодный пуск
    // системы может молча отклонить фоновый старт сервиса.
    @Test
    fun deviceRebootStartsServiceWatchdogAndCore() {
        val plan = recoveryPlan(SurvivalEvent.DEVICE_REBOOT)
        assertTrue(RecoveryStep.START_FOREGROUND_SERVICE in plan)
        assertTrue(RecoveryStep.SCHEDULE_WATCHDOG in plan)
        assertTrue(RecoveryStep.START_CORE in plan)
        assertTrue(RecoveryStep.RECOVER_INTERRUPTED_OUTBOX in plan)
        assertTrue(RecoveryStep.DRAIN_PENDING_OUTBOX in plan)
    }

    // Возврат соединения без смерти процесса: failed явно возвращаются в очередь
    // (F-z101), pending уходят повтором; ядро и так живо — перезапуск не нужен.
    @Test
    fun connectionReturnOnlyRequeuesAndDrains() {
        assertEquals(
            listOf(
                RecoveryStep.REQUEUE_FAILED_OUTBOX,
                RecoveryStep.DRAIN_PENDING_OUTBOX
            ),
            recoveryPlan(SurvivalEvent.CONNECTION_RETURN)
        )
    }
}