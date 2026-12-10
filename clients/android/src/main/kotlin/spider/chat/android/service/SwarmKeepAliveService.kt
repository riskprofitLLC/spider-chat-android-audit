package spider.chat.android.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import spider.chat.android.data.SpiderCoreRuntime
import spider.chat.android.notify.Notifications

// Фоновое выживание swarm: foreground-service под uid приложения (модель virtual-phone).
// Тип connectedDevice — p2p-связь с пирами; объявлен в манифесте для API 34+.
class SwarmKeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
        SwarmWatchdog.schedule(this)
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Sticky-рестарт после убийства процесса системой приходит с intent == null
        // (явные старты всегда несут ACTION_START): причина и факт восстановления
        // видны пользователю уведомлением, а не только в logcat (F-17).
        if (intent == null) {
            Log.i("spider-chat-swarm", "service restarted by system after process kill")
            Notifications.showSurvival(this, "Процесс остановлен системой — сервис перезапущен")
        }

        // Во время активного звонка (Ф5) уведомление FGS показывает приоритет
        // «идёт звонок» — сервис запинен на ACTIVE и не уходит в дешёвый режим.
        val callActive = try {
            SpiderCoreRuntime.stackFor(applicationContext).controller.callActive
        } catch (e: Exception) {
            false
        }
        val notification = Notifications.buildOngoing(this, callActive)
        startForegroundWithFallback(notification)

        // План восстановления после убийства процесса (F-17/F6): START_STICKY
        // вернул сервис, его шаги события PROCESS_KILL исполняются здесь.
        val plan = recoveryPlan(SurvivalEvent.PROCESS_KILL)
        if (RecoveryStep.START_CORE in plan) {
            // Ядро поднимается здесь, а не только в MainActivity (F-17): после
            // убийства процесса связь возвращается вместе с сервисом; coreStart
            // внутри исполняет шаги outbox-плана (recoverInterrupted + дренаж).
            try {
                val started = SpiderCoreRuntime.startWith(applicationContext)
                Log.d("spider-chat-swarm", "core start from service: $started")
                // Отказ старта (например, личность не настроена) — не исключение:
                // показываем причину уведомлением, а не только в logcat (F15).
                if (started is spider.chat.domain.DomainResult.Error) {
                    val notice = coreStartFailureNoticeText(started.error.message)
                    SpiderCoreRuntime.reportCoreFailure(notice)
                    Notifications.showSurvival(this, notice)
                }
            } catch (e: Exception) {
                // Падение в onStartCommand убивает процесс и гасит связь целиком.
                Log.e("spider-chat-swarm", "core start from service failed", e)
                // Причина видна пользователю (F15): уведомление выживания называет её,
                // и она же попадает в состояние приложения — иначе постоянное
                // уведомление врёт «сервис жив» без связи.
                val notice = coreStartFailureNotice(e)
                SpiderCoreRuntime.reportCoreFailure(notice)
                Notifications.showSurvival(this, notice)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        SwarmWatchdog.cancel(this)
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Уведомление обязано быть поднято до выхода из onStartCommand, но тип connectedDevice
    // на API 36 требует одну из разрешающих permission'ов (BT/NFC/USB/сеть) — без них
    // система бросает SecurityException и роняет процесс (замер гейта Ф3: падение на am
    // start). Поэтому тип берётся по цепи с откатом на dataSync, у которого предпосылок нет.
    private fun startForegroundWithFallback(notification: Notification) {
        val types = ForegroundStartPolicy.typeChain(Build.VERSION.SDK_INT)
        if (types.isEmpty()) {
            startForeground(Notifications.SERVICE_NOTIFICATION_ID, notification)
            return
        }
        for (type in types) {
            try {
                startForeground(Notifications.SERVICE_NOTIFICATION_ID, notification, type)
                return
            } catch (e: Exception) {
                Log.w("spider-chat-swarm", "FGS тип $type отклонён (${e.javaClass.simpleName}), откат")
            }
        }
        try {
            startForeground(Notifications.SERVICE_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e("spider-chat-swarm", "foreground-уведомление swarm не поднято", e)
            stopSelf()
        }
    }

    companion object {
        const val ACTION_START = "spider.chat.android.action.START_SWARM"
        const val ACTION_STOP = "spider.chat.android.action.STOP_SWARM"

        // Признак жизни для watchdog'а; процесс мог быть убит ОС без onDestroy.
        @Volatile
        var isRunning = false
            private set
    }
}