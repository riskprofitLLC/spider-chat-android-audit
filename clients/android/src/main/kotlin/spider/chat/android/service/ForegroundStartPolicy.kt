package spider.chat.android.service

import android.content.pm.ServiceInfo
import android.os.Build

// Порядок типов foreground-service при подъёме уведомления swarm.
// connectedDevice на API 36 требует одну из разрешающих permission'ов
// (BT/NFC/USB/сеть) — без них старт FGS бросает SecurityException и роняет
// процесс. dataSync предпосылок не имеет, поэтому всегда есть в цепи как откат.
object ForegroundStartPolicy {

    fun typeChain(sdkInt: Int): List<Int> =
        if (sdkInt >= Build.VERSION_CODES.Q) {
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            emptyList()
        }
}