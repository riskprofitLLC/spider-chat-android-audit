package spider.chat.android.service

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

// Цепь типов foreground-service swarm (фикс падения на старте, замер гейта Ф3):
// connectedDevice запрещён без разрешающих permission'ов, поэтому в цепи всегда
// есть откат на dataSync.
class ForegroundStartPolicyTest {

    @Test
    fun modernSdkFallsBackFromConnectedDeviceToDataSync() {
        assertEquals(
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            ),
            ForegroundStartPolicy.typeChain(Build.VERSION_CODES.Q)
        )
    }

    @Test
    fun targetSdkChainKeepsBothTypes() {
        val chain = ForegroundStartPolicy.typeChain(36)
        assertTrue(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE in chain)
        assertTrue(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC in chain)
    }

    @Test
    fun legacySdkNeedsNoExplicitType() {
        assertTrue(ForegroundStartPolicy.typeChain(Build.VERSION_CODES.P).isEmpty())
    }

    @Test
    fun manifestDeclaresBothForegroundTypesAndPermissions() {
        val manifest = File(manifestPath())
        assertTrue(manifest.isFile, "манифест не найден: $manifest")
        val text = manifest.readText()
        assertTrue(
            "android:foregroundServiceType=\"connectedDevice|dataSync\"" in text,
            "сервис swarm должен объявлять connectedDevice и откат dataSync"
        )
        assertTrue("android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" in text)
        assertTrue("android.permission.FOREGROUND_SERVICE_DATA_SYNC" in text)
    }

    // Юнит-тест идёт из каталога модуля; fallback ищет манифест вверх по дереву.
    private fun manifestPath(): String {
        val direct = File("src/main/AndroidManifest.xml")
        if (direct.isFile) return direct.path
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (true) {
            val candidate = File(dir, "clients/android/src/main/AndroidManifest.xml")
            if (candidate.isFile) return candidate.path
            val parent = dir.parentFile ?: break
            dir = parent
        }
        return direct.path
    }
}