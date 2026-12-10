package spider.chat.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

// Свойство пути к нативному ядру (фикс холодного старта из сервиса): без него
// uniffi-биндинги падали на хостовом /target/debug/libspider_core.so.
class NativeCoreLibTest {

    @Test
    fun setsBareLibraryNameWhenAbsent() {
        withProperty(NativeCoreLib.PROPERTY, null) {
            NativeCoreLib.ensureLibraryName()
            assertEquals(NativeCoreLib.LIBRARY_NAME, System.getProperty(NativeCoreLib.PROPERTY))
        }
    }

    @Test
    fun keepsExplicitlyConfiguredValue() {
        withProperty(NativeCoreLib.PROPERTY, "custom_core") {
            NativeCoreLib.ensureLibraryName()
            assertEquals("custom_core", System.getProperty(NativeCoreLib.PROPERTY))
        }
    }

    @Test
    fun applicationClassRegisteredInManifest() {
        // Любой вход в процесс (Activity, сервис, watchdog, BOOT_COMPLETED) проходит
        // через Application — иначе свойство выставлено не всегда.
        val manifest = File(manifestPath())
        assert(manifest.isFile) { "манифест не найден: $manifest" }
        assert("android:name=\".SpiderChatApplication\"" in manifest.readText()) {
            "манифест должен регистрировать SpiderChatApplication"
        }
    }

    private fun withProperty(key: String, value: String?, body: () -> Unit) {
        val old = System.getProperty(key)
        if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        try {
            body()
        } finally {
            if (old == null) System.clearProperty(key) else System.setProperty(key, old)
        }
    }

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