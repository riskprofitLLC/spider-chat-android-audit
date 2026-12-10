package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

// Паритет уборки прогресса отправки с десктопом (§Ф5, A5 2081c665): клиентский
// файловый шлюз функций прогресса не объявляет — единственная точка прогресса
// доменный CoreGateway, к которому драйвер обращается напрямую.
class UniffiCoreFileGatewayProgressTest {

    private fun dataDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "clients/android/src/main").isDirectory) {
            dir = dir.parentFile
        }
        return File(dir, "clients/android/src/main/kotlin/spider/chat/android/data")
    }

    private fun source(name: String): String = File(dataDir(), name).readText()

    // Шлюз файлового слоя не объявляет функций прогресса отправки (§Ф5): фасад
    // над доменом без своей логики, дубль поверхности прогресса не возвращается.
    @Test
    fun fileGatewayDeclaresNoProgressFunctions() {
        val text = source("CoreFileGateway.kt")
        for (name in listOf("exportSentProgress", "restoreSentProgress", "resumeFromChunk")) {
            assertTrue(
                !text.contains("fun $name"),
                "шлюз файлового слоя снова объявляет $name — дубль поверхности прогресса"
            )
        }
    }

    // Реализация шлюза не зовёт uniffi для прогресса напрямую (§Ф5): проводка
    // через домен держится целиком, а не частично.
    @Test
    fun fileGatewayImplementationHasNoDirectUniffiProgressCalls() {
        val text = source("CoreFileGateway.kt")
        for (name in listOf("fileExportSentProgress", "fileRestoreSentProgress", "fileResumeFromChunk")) {
            assertTrue(
                !text.contains("uniffi.spider_core.$name"),
                "шлюз клиента зовёт uniffi.$name напрямую — дубль проводки"
            )
        }
    }

    // Прогресс проведён в драйвере через домен (§Ф5): доменный шлюз и три его
    // функции зовёт драйвер, файловый шлюз прогресса не ведёт.
    @Test
    fun driverConductsProgressThroughDomain() {
        val text = source("FileTransferDriver.kt")
        assertTrue(text.contains("progressGateway"), "драйвер не держит доменный шлюз прогресса")
        for (name in listOf("fileExportSentProgress", "fileRestoreSentProgress", "fileResumeFromChunk")) {
            assertTrue(text.contains(name), "драйвер не проводит $name через домен")
        }
    }
}
