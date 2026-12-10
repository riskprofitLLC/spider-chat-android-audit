package spider.chat.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

// Тик watchdog'а выживания swarm: проверяет сервис и перезапускает его при необходимости.
class SwarmWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        SwarmWatchdog.onTick(context)
    }
}