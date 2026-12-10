package spider.chat.android.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import spider.chat.android.data.SpiderCoreRuntime
import spider.chat.android.notify.Notifications
import java.util.concurrent.TimeUnit

// Watchdog выживания swarm: страховка к START_STICKY сервиса — перезапуск по таймеру,
// если ОС убила процесс, а sticky-рестарт не сработал.
// AlarmManager вместо WorkManager намеренно: ноль новых зависимостей в скелете;
// в doze inexact-алармы откладываются до окон обслуживания — этого достаточно.
object SwarmWatchdog {

    const val ACTION_TICK = "spider.chat.android.action.WATCHDOG_TICK"
    // Дефолтный интервал; фактический берётся из профиля текущего режима ожидания.
    private val INTERVAL_MS = TimeUnit.MINUTES.toMillis(15)

    fun schedule(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        // Интервал watchdog'а — из профиля режима ожидания (Ф6): в IDLE он длиннее.
        val intervalMs = SpiderCoreRuntime.standbyPolicy.profile.watchdogMs
        alarmManager.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + intervalMs,
            intervalMs,
            tickIntent(context)
        )
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(tickIntent(context))
    }

    // Вызывается из фона по будильнику. Старт FGS из фона на API 31+ разрешён только
    // при исключении из батарейной оптимизации; отказ пользователя гасим перехватом.
    fun onTick(context: Context) {
        val action = watchdogAction(SwarmKeepAliveService.isRunning, SpiderCoreRuntime.isRunning)
        // Причина, по которой watchdog сработал, видна пользователю уведомлением,
        // а не только в logcat (F-17: убийство сервисa системой не должно молчать).
        survivalNotice(action)?.let { notice ->
            Log.i("spider-chat-swarm", "watchdog recovery: $notice")
            Notifications.showSurvival(context, notice)
        }
        when (action) {
            WatchdogAction.START_SERVICE -> {
                val intent = Intent(context, SwarmKeepAliveService::class.java)
                    .setAction(SwarmKeepAliveService.ACTION_START)
                try {
                    ContextCompat.startForegroundService(context, intent)
                } catch (e: RuntimeException) {
                    // Фоновый старт запрещён без исключения из оптимизации: поднимаем
                    // ядро напрямую (вызов идемпотентен), иначе тик не вернёт связь.
                    Log.w("spider-chat-swarm", "watchdog fgs start отклонён", e)
                    SpiderCoreRuntime.startWith(context.applicationContext)
                }
            }
            // Сервис жив, а ядро умерло (процесс пережил onDestroy либо core упал):
            // поднимаем swarm заново — иначе «выживание» держит одно уведомление.
            WatchdogAction.RESTART_CORE -> {
                val restarted = SpiderCoreRuntime.startWith(context)
                Log.d("spider-chat-swarm", "watchdog core restart: $restarted")
            }
            WatchdogAction.NONE -> Unit
        }
    }

    private fun tickIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, SwarmWatchdogReceiver::class.java).setAction(ACTION_TICK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
}

// Решение watchdog'а по живучести сервиса и ядра — чистая функция для тестов.
enum class WatchdogAction { NONE, START_SERVICE, RESTART_CORE }

// Текст уведомления о причине восстановления для действия watchdog'а; null —
// восстанавливать нечего, уведомление не нужно. Чистая функция для тестов.
internal fun survivalNotice(action: WatchdogAction): String? = when (action) {
    WatchdogAction.START_SERVICE ->
        "Фоновый сервис остановлен системой — перезапускаем узел"
    WatchdogAction.RESTART_CORE ->
        "Ядро swarm остановлено — перезапускаем связь"
    WatchdogAction.NONE -> null
}

internal fun watchdogAction(serviceRunning: Boolean, coreRunning: Boolean): WatchdogAction = when {
    // Сервис мёртв — стартуем FGS: его onStartCommand поднимет ядро.
    !serviceRunning -> WatchdogAction.START_SERVICE
    // Сервис жив, ядро нет — перезапуск swarm в живом процессе.
    !coreRunning -> WatchdogAction.RESTART_CORE
    else -> WatchdogAction.NONE
}