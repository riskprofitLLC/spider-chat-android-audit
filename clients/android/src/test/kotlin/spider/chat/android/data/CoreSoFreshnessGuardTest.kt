package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit

// Сессия A9 (2026-11-30): гард свежести libspider_core.so против исходников ядра.
// Дыра, которую он закрывает: .so в jniLibs оставалась от старой сборки ядра, когда
// HEAD ядра сдвинулся позже её коммита и дерево чистое — APK уезжал с устаревшим
// ядром. Тесты гоняют настоящий scripts/ci/core-so-freshness.sh на временном дереве
// (SPIDER_REPO_ROOT), поэтому проверяется именно тот код, что зовёт сборка.
class CoreSoFreshnessGuardTest {

    private fun repoRoot(): File {
        val userDir = System.getProperty("user.dir") ?: error("user.dir не задан")
        var dir: File? = File(userDir).absoluteFile
        while (dir != null && !File(dir, "scripts/ci/core-so-freshness.sh").isFile) dir = dir.parentFile
        return dir ?: error("корень репозитория не найден")
    }

    private val script: File get() = File(repoRoot(), "scripts/ci/core-so-freshness.sh")

    private data class Run(val exitCode: Int, val output: String)

    private fun runScript(root: File, vararg args: String, abis: String? = null): Run {
        val process = ProcessBuilder("bash", script.absolutePath, *args)
            .directory(root)
            .redirectErrorStream(true)
            .apply {
                environment()["SPIDER_REPO_ROOT"] = root.absolutePath
                abis?.let { environment()["SPIDER_SO_ABIS"] = it }
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "гард свежести не ответил за 120с")
        return Run(process.exitValue(), output)
    }

    // Временное дерево-двойник репозитория: исходники ядра + jniLibs с отметками.
    private fun fakeRoot(stamps: Map<String, String?>): File {
        val root = File.createTempFile("so-freshness", ".d").let { it.delete(); it.mkdirs(); it }
        File(root, "core-rust/spider-core/src").mkdirs()
        File(root, "core-rust/spider-core/src/lib.rs").writeText("pub fn core_marker() -> u8 { 1 }\n")
        File(root, "Cargo.toml").writeText("[workspace]\n")
        File(root, "Cargo.lock").writeText("# lock\n")
        for ((abi, stamp) in stamps) {
            val dir = File(root, "clients/android/src/main/jniLibs/$abi").apply { mkdirs() }
            File(dir, "libspider_core.so").writeText("so-bytes-$abi\n")
            if (stamp != null) File(dir, "libspider_core.so.fingerprint").writeText("$stamp\n")
        }
        return root
    }

    private fun fingerprintOf(root: File): String =
        runScript(root, "fingerprint").output.trim()

    @Test
    fun freshStampsPassCheck() {
        val root = fakeRoot(mapOf("x86_64" to null, "arm64-v8a" to null))
        val fp = fingerprintOf(root)
        for (abi in listOf("x86_64", "arm64-v8a")) {
            runScript(root, "stamp", abi)
        }
        val run = runScript(root, "check")
        assertEquals(0, run.exitCode, run.output)
        assertTrue(run.output.contains("SO-FRESHNESS OK"), run.output)
        assertTrue(run.output.contains(fp), run.output)
    }

    @Test
    fun staleStampFailsLoudlyAndActionable() {
        val root = fakeRoot(mapOf("x86_64" to null))
        // Отметка от другой сборки ядра — ровно случай дефекта сессии A9.
        File(root, "clients/android/src/main/jniLibs/x86_64/libspider_core.so.fingerprint")
            .writeText("0".repeat(64) + "\n")
        val run = runScript(root, abis = "x86_64")
        assertNotEquals(0, run.exitCode)
        assertTrue(run.output.contains("[x86_64]"), run.output)
        assertTrue(run.output.contains("устарела"), run.output)
        assertTrue(run.output.contains("build-android-core-so.sh"), "сообщение actionable: ${run.output}")
    }

    @Test
    fun missingStampFailsLoudly() {
        val root = fakeRoot(mapOf("x86_64" to null))
        val run = runScript(root, abis = "x86_64")
        assertNotEquals(0, run.exitCode)
        assertTrue(run.output.contains("нет отметки свежести"), run.output)
    }

    @Test
    fun missingSoFailsLoudly() {
        val root = fakeRoot(mapOf("arm64-v8a" to null))
        File(root, "clients/android/src/main/jniLibs/arm64-v8a/libspider_core.so").delete()
        val run = runScript(root, abis = "arm64-v8a")
        assertNotEquals(0, run.exitCode)
        assertTrue(run.output.contains("[arm64-v8a] нет"), run.output)
    }

    @Test
    fun fingerprintFollowsCoreSourcesNotGitState() {
        val root = fakeRoot(mapOf("x86_64" to null))
        val before = fingerprintOf(root)
        // Правка исходника ядра обязана менять отпечаток без какого-либо git.
        File(root, "core-rust/spider-core/src/lib.rs").writeText("pub fn core_marker() -> u8 { 2 }\n")
        val after = fingerprintOf(root)
        assertNotEquals(before, after)
    }

    @Test
    fun stampWritesCurrentFingerprintAndHealsCheck() {
        val root = fakeRoot(mapOf("x86_64" to null))
        assertNotEquals(0, runScript(root, abis = "x86_64").exitCode)
        val fp = fingerprintOf(root)
        val stampRun = runScript(root, "stamp", "x86_64")
        assertEquals(0, stampRun.exitCode, stampRun.output)
        assertEquals(
            fp,
            File(root, "clients/android/src/main/jniLibs/x86_64/libspider_core.so.fingerprint")
                .readText().trim()
        )
        assertEquals(0, runScript(root, abis = "x86_64").exitCode)
    }

   // Контракт сборки ядра: пересборка штампует свежесть и умеет принудительную
   // чистку кэша cargo (пересборка по гарду не имеет права брать старые артефакты).
   @Test
   fun buildScriptStampsAndCanForceRebuild() {
       val text = File(repoRoot(), "scripts/ci/build-android-core-so.sh").readText()
       assertTrue(text.contains("core-so-freshness.sh stamp"), text.lines().first())
       assertTrue(text.contains("SPIDER_SO_FORCE_REBUILD"), text.lines().first())
       assertTrue(text.contains("rm -rf \"target/"), text.lines().first())
       assertTrue(text.contains("/debug\" \"target/"), text.lines().first())
   }

   // Контракт gradle зоны: гард висит на assemble* и на package* (F17 аудита
   // 2026-12-02: прямой вызов packageDebug/installDebug не должен обходить гард).
   @Test
   fun gradleWiresFreshnessGuardBeforePackaging() {
       val text = File(repoRoot(), "clients/android/build.gradle.kts").readText()
       assertTrue(text.contains("\"verifyCoreSoFreshness\""), text.lines().first())
       assertTrue(text.contains("dependsOn(verifyCoreSoFreshness)"), text.lines().first())
       assertTrue(text.contains("\"scripts/ci/core-so-freshness.sh\", \"check\""), text.lines().first())
       // package* обязаны зависеть от гарда, а не только упорядочиваться после него.
       val packageBlock = text.substringAfter("\"packageDebug\" || it.name == \"packageRelease\"")
       assertTrue(packageBlock.contains("dependsOn(verifyCoreSoFreshness)"), text.lines().first())
       assertTrue(!packageBlock.substringBefore("dependencies {").contains("mustRunAfter(verifyCoreSoFreshness)"), text.lines().first())
   }
}