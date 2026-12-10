package spider.chat.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import spider.chat.android.data.SpiderCoreRuntime

// Приёмник условий режима ожидания (Ф6, экономия батареи): экран вкл/выкл и
// подключение/отключение зарядки обновляют процесс-широкую StandbyPolicy, а та
// пересчитывает режим swarm. Тонкий адаптер — вся логика в StandbyPolicy,
// хост-тесты покрывают standbyModeFor и update.
class StandbyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val policy = SpiderCoreRuntime.standbyPolicy
        when (intent.action) {
            Intent.ACTION_SCREEN_ON -> policy.update(screenOn = true)
            Intent.ACTION_SCREEN_OFF -> policy.update(screenOn = false)
            Intent.ACTION_POWER_CONNECTED -> policy.update(isCharging = true)
            Intent.ACTION_POWER_DISCONNECTED -> policy.update(isCharging = false)
            else -> return
        }
        // Зарядка проверяем и по фактическому состоянию батареи (sticky-интенты
        // для POWER_CONNECTED могут не приходить на всех устройствах).
        if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_SCREEN_OFF) {
            val bm = context.getSystemService(BatteryManager::class.java)
            if (bm != null) policy.update(isCharging = bm.isCharging)
        }
    }
}
