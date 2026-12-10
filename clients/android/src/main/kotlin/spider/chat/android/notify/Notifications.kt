package spider.chat.android.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import spider.chat.android.MainActivity
import spider.chat.android.R
import spider.chat.android.service.SwarmKeepAliveService
import spider.chat.android.service.SwarmStopReceiver

// Каналы и уведомления клиента: входящие сообщения и постоянное уведомление сервиса.
object Notifications {

    const val CHANNEL_MESSAGES = "spider.messages"
    const val CHANNEL_SERVICE = "spider.service"
    const val SERVICE_NOTIFICATION_ID = 1
    const val SURVIVAL_NOTIFICATION_ID = 3

    // Каналы создаём на каждом старте сервиса: createNotificationChannel идемпотентно.
    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val messages = NotificationChannel(
            CHANNEL_MESSAGES,
            context.getString(R.string.channel_messages_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.channel_messages_desc)
        }

        val service = NotificationChannel(
            CHANNEL_SERVICE,
            context.getString(R.string.channel_service_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_service_desc)
            setShowBadge(false)
        }

        manager.createNotificationChannels(listOf(messages, service))
    }

    // Постоянное уведомление работающего сервиса с кнопкой «Стоп».
    // callActive — во время звонка (Ф5) сервис пинит высокий приоритет и
    // уведомление это показывает.
    fun buildOngoing(context: Context, callActive: Boolean = false): Notification {
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Остановка через broadcast: стоп сервиса из фона не ограничен, старт — да.
        val stopIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, SwarmStopReceiver::class.java).setAction(SwarmStopReceiver.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.service_title))
            .setContentText(
                context.getString(
                    if (callActive) R.string.service_text_call else R.string.service_text
                )
            )
            .setContentIntent(contentIntent)
            .addAction(0, context.getString(R.string.action_stop), stopIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    // Уведомление о входящем сообщении; тап открывает приложение.
    fun showIncoming(context: Context, title: String?, text: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        ) {
            return
        }

        val contentIntent = PendingIntent.getActivity(
            context,
            2,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title ?: context.getString(R.string.app_name))
            .setContentText(text ?: "")
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(contentIntent)
            .build()

        context.getSystemService(NotificationManager::class.java).notify(SERVICE_NOTIFICATION_ID + 1, notification)
    }

    // Уведомление о событии выживания (F-17/F6): система убила сервис/процесс или
    // устройство перезагрузилось — причина и попытка восстановления видны пользователю,
    // а не только в logcat. Канал сервиса (IMPORTANCE_LOW) — не будит экран.
    fun showSurvival(context: Context, text: String) {
        val contentIntent = PendingIntent.getActivity(
            context,
            3,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.survival_title))
            .setContentText(text)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(contentIntent)
            .build()
        context.getSystemService(NotificationManager::class.java)
            ?.notify(SURVIVAL_NOTIFICATION_ID, notification)
    }
}