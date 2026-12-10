package spider.chat.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

// Порядок инициализации главного экрана (диагноз A7): применение конфига ядра —
// побочный эффект старта активности, он не должен зависеть от состояния PIN-гейта.
// Композицию на хосте не поднять, поэтому правила и строки лога вынесены в чистые
// функции и проверяются здесь; порядок вызовов в MainActivity держит onCreate.
class CoreConfigApplyTest {

    private val standAddr = "/ip4/10.0.2.54/tcp/4011/p2p/12D3KooWSdjYX"
    private val defaultAddr = "/ip4/10.0.2.2/tcp/4011/p2p/12D3KooWGda"

    // Строка адресов в логе всегда содержит применённый конфиг: пустая строка
    // означала бы «применение произошло молча», чем и жил дефект A7.
    @Test
    fun bootstrapLogLineCarriesAppliedAddrs() {
        val line = bootstrapAddrsLogLine(listOf(standAddr))
        assertTrue(line.startsWith("bootstrap_addrs="), "маркер адресов потерян: $line")
        assertTrue(line.contains(standAddr), "адрес стенда не попал в лог: $line")
        assertFalse(bootstrapAddrsLogLine(emptyList()).isEmpty(), "пустой список тоже строка лога")
    }

    // Результат применения конфига печатается всегда: успех и отказ различимы.
    @Test
    fun coreStartLogLineIsNeverBlank() {
        assertTrue(coreStartLogLine("Success").contains("Success"))
        assertTrue(coreStartLogLine("Error: нет маршрута").contains("Error"))
        assertFalse(coreStartLogLine("").trim().isEmpty())
    }

    // Конфиг применён на старте активности и настройки не ушли: после разблокировки
    // PIN повторное применение не нужно — иначе оно приходит с опозданием.
    @Test
    fun unlockAfterUnchangedConfigDoesNotReapply() {
        val action = unlockCoreConfigAction(listOf(standAddr), listOf(standAddr))
        assertEquals(UnlockCoreConfigAction.AlreadyApplied, action)
    }

    // Настройки ушли за время PIN-гейта: догоняем конфиг, а не надеемся на старт.
    @Test
    fun unlockAfterDriftedConfigReapplies() {
        val action = unlockCoreConfigAction(listOf(defaultAddr), listOf(standAddr))
        assertTrue(action is UnlockCoreConfigAction.Reapply, "дрейф конфига не замечен: $action")
        val reapply = action as UnlockCoreConfigAction.Reapply
        assertEquals(listOf(defaultAddr), reapply.fromAddrs)
        assertEquals(listOf(standAddr), reapply.toAddrs)
    }

    // Дефолт активности (настройки ещё не читаны) против адреса стенда — это дрейф:
    // ровно ветка A7, где ядро оставалось на эмуляторном адресе.
    @Test
    fun emptyStartupAddrsCountAsDriftAgainstStandConfig() {
        assertTrue(unlockCoreConfigAction(emptyList(), listOf(standAddr)) is UnlockCoreConfigAction.Reapply)
        assertEquals(
            UnlockCoreConfigAction.AlreadyApplied,
            unlockCoreConfigAction(emptyList(), emptyList())
        )
    }

    // Порядок в MainActivity: применение конфига зовётся в onCreate ДО setContent,
    // поэтому ранний выход по PIN-гейту его не гасит (собственно дефект A7).
    @Test
    fun coreConfigAppliedInOnCreateBeforeComposition() {
        val text = mainActivitySource()
        val applyIndex = text.indexOf("applyCoreConfig()")
        val contentIndex = text.indexOf("setContent {")
        assertTrue(applyIndex >= 0, "вызов применения конфига не найден")
        assertTrue(contentIndex >= 0, "setContent не найден")
        assertTrue(
            applyIndex < contentIndex,
            "применение конфига обязано идти до композиции — иначе гейт экрана его гасит"
        )
    }

    // В композиции применения конфига не осталось: побочный эффект живёт в Activity.
    // Границу композиции берём по следующему методу Activity — onNewIntent законно
    // переприменяет конфиг сам, но он вне setContent.
    @Test
    fun compositionHasNoCoreConfigSideEffect() {
        val text = mainActivitySource()
        val start = text.indexOf("setContent {")
        val end = text.indexOf("override fun onNewIntent")
        assertTrue(start >= 0 && end > start, "границы композиции не найдены")
        val composition = text.substring(start, end)
        assertFalse(
            composition.contains("reapplyConfigIfChanged"),
            "переприменение конфига снова внутри композиции — гейт экрана сможет его гасить"
        )
    }

    // Наблюдатель отказа ядра стоит до ранних выходов по гейтам: статус обязан
    // обновляться и на запертом хранилище.
    @Test
    fun coreFailureObserverStandsBeforeScreenGates() {
        val text = mainActivitySource()
        val observer = text.indexOf("SpiderCoreRuntime.coreFailure.collect")
        val pinGate = text.indexOf("if (pinGateOpen) {")
        assertTrue(observer >= 0 && pinGate >= 0, "наблюдатель отказа или PIN-гейт не найдены")
        assertTrue(observer < pinGate, "статус ядра обязан обновляться и на запертом хранилище")
    }

    // Наблюдаемость в единой точке жизни ядра: строки применения конфига печатает
    // она сама, поэтому их видно независимо от того, кто стартовал ядро.
    @Test
    fun runtimeLogsEveryConfigApplication() {
        val path =
            "clients/android/src/main/kotlin/spider/chat/android/data/SpiderCoreRuntime.kt"
        val text = File(repoRoot(), path).readText()
        assertTrue(text.contains("core start config: "), "старт ядра без строки конфига в логе")
        assertTrue(text.contains("config reapply: "), "переприменение без строки в логе")
        assertTrue(
            text.contains("coreStartLogLine(\"Success\")"),
            "успешный старт без строки результата в логе"
        )
        assertTrue(
            text.contains("bootstrapAddrsLogLine(settings.bootstrapAddrs)"),
            "адреса конфига не печатаются при старте"
        )
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        return dir ?: error("корень репозитория не найден")
    }

    private fun mainActivitySource(): String =
        File(repoRoot(), "clients/android/src/main/kotlin/spider/chat/android/MainActivity.kt").readText()
}