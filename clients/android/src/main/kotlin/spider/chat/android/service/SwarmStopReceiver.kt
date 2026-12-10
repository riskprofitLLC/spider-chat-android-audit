package spider.chat.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

// Остановка сервиса из уведомления: стоп из фона разрешён, старт foreground-сервиса — нет.
class SwarmStopReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_STOP) {
            context.stopService(Intent(context, SwarmKeepAliveService::class.java))
        }
    }

    companion object {
        const val ACTION_STOP = SwarmKeepAliveService.ACTION_STOP
    }
}