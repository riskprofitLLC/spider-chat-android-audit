package spider.chat.android

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

// F-z63 аудита: приложение хранит материал личности (SeedVault — ciphertext
// seed-фразы в преференсах), поэтому бэкап данных приложения выключен. Иначе на
// разблокированном или отладочном устройстве секрет извлекается через adb.
class ManifestBackupTest {

    @Test
    fun allowBackupIsDisabled() {
        val manifest = manifestFile()
        assertTrue(manifest.isFile, "манифест не найден: ${manifest.absolutePath}")
        val text = manifest.readText()
        assertTrue(
            text.contains("android:allowBackup=\"false\""),
            "allowBackup обязан быть выключен у приложения с материалом личности"
        )
    }

    // Хост-тест читает манифест из исходников; рабочая папка модуля clients/android,
    // но на случай иного корня теста ищем ещё и от каталога сборки.
    private fun manifestFile(): File {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("clients/android/src/main/AndroidManifest.xml")
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }
}