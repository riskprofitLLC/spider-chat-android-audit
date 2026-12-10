package spider.chat.android.service

// События, после которых swarm обязан вернуть связь сам (F-17/F6): убийство
// процесса ОС, перезагрузка устройства и возврат соединения с пирами.
enum class SurvivalEvent { PROCESS_KILL, DEVICE_REBOOT, CONNECTION_RETURN }

// Шаг восстановления связи после события выживания.
enum class RecoveryStep {
    START_FOREGROUND_SERVICE,
    SCHEDULE_WATCHDOG,
    START_CORE,
    RECOVER_INTERRUPTED_OUTBOX,
    REQUEUE_FAILED_OUTBOX,
    DRAIN_PENDING_OUTBOX
}

// План восстановления для события — чистая функция: по ней работают FGS,
// boot-receiver и контроллер комнаты, её же проверяют хост-тесты.
fun recoveryPlan(event: SurvivalEvent): List<RecoveryStep> = when (event) {
    // Убийство процесса: START_STICKY поднимает сервис заново, его onStartCommand
    // стартует ядро; прерванная на середине отправка (SENDING) возвращается в
    // очередь и дренаж повторяет доставку — без потери и без дублей.
    SurvivalEvent.PROCESS_KILL -> listOf(
        RecoveryStep.START_CORE,
        RecoveryStep.RECOVER_INTERRUPTED_OUTBOX,
        RecoveryStep.DRAIN_PENDING_OUTBOX
    )
    // Перезагрузка: BOOT_COMPLETED поднимает FGS и watchdog напрямую (система
    // может молча отклонить фоновый старт), ядро — тем же идемпотентным путём.
    SurvivalEvent.DEVICE_REBOOT -> listOf(
        RecoveryStep.START_FOREGROUND_SERVICE,
        RecoveryStep.SCHEDULE_WATCHDOG,
        RecoveryStep.START_CORE,
        RecoveryStep.RECOVER_INTERRUPTED_OUTBOX,
        RecoveryStep.DRAIN_PENDING_OUTBOX
    )
    // Возврат соединения без смерти процесса: failed по потолку попыток явно
    // возвращаются в очередь (F-z101), pending уходят повтором.
    SurvivalEvent.CONNECTION_RETURN -> listOf(
        RecoveryStep.REQUEUE_FAILED_OUTBOX,
        RecoveryStep.DRAIN_PENDING_OUTBOX
    )
}