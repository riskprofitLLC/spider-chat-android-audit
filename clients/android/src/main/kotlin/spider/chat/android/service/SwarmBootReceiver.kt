package spider.chat.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import spider.chat.android.data.SpiderCoreRuntime
import spider.chat.android.notify.Notifications

// Подъём swarm после перезагрузки устройства (F-17): без него ядро ждало, пока
// пользователь откроет приложение, и гейт Ф6 «выживание под давлением ОС» не
// выполнялся.
class SwarmBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED &&
            intent?.action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        val appContext = context.applicationContext
        // Перезагрузка — событие выживания: причина и попытка восстановления видны
        // уведомлением, а не только в logcat (F-17).
        Log.i("spider-chat-swarm", "boot recovery: устройство перезагружено, поднимаем узел")
        Notifications.showSurvival(appContext, "Устройство перезагружено — поднимаем узел заново")
        // План восстановления после перезагрузки (F-17/F6): шаги события
        // DEVICE_REBOOT, которые исполняет boot-receiver.
        val plan = recoveryPlan(SurvivalEvent.DEVICE_REBOOT)
        if (RecoveryStep.START_FOREGROUND_SERVICE in plan) {
            val service = Intent(appContext, SwarmKeepAliveService::class.java)
                .setAction(SwarmKeepAliveService.ACTION_START)
            try {
                ContextCompat.startForegroundService(appContext, service)
            } catch (e: RuntimeException) {
                // Система отказала в фоновом старте исключением.
                Log.w("spider-chat-swarm", "boot fgs start отклонён", e)
            }
        }
        if (RecoveryStep.SCHEDULE_WATCHDOG in plan) {
            SwarmWatchdog.schedule(appContext)
        }
        if (RecoveryStep.START_CORE in plan) {
            // Холодный пуск на API 36 система может молча отклонить («startForegroundService()
            // not allowed», замер на эмуляторе): сервис не получит onStartCommand и связи не
            // будет до открытия приложения. Поэтому ядро поднимается и напрямую — вызов
            // идемпотентен, лишний старт отдаёт живой стек без отказа; coreStart внутри
            // исполняет шаги outbox-плана (recoverInterrupted + дренаж).
            val started = SpiderCoreRuntime.startWith(appContext)
            Log.d("spider-chat-swarm", "boot core start: $started")
        }
    }
}