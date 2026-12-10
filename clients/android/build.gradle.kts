// clients/android — скелет Compose-приложения (A4).
// Версии согласованы с clients/android/DECISIONS.md и окружением:
// AGP 8.13.2 (JDK 17, compileSdk 36), Kotlin 2.4.21 как в корневом build.gradle.kts.
//
// Плагины берём без версий: корневой build.gradle.kts объявляет их все с apply false
// (kotlin multiplatform тянет KGP, плюс AGP и compose-плагин), поэтому модуль должен
// резолвить их из того же scope класссписка — иначе KGP не видит классы AGP и сборка
// падает с NoClassDefFoundError com/android/build/gradle/BaseExtension.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "spider.chat.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "spider.chat.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    // Подпись release из секретов CI/владельца (F-z57 аудита, F7): keystore и
    // пароли НЕ попадают в репозиторий — читаются из gradle-свойств либо переменных
    // окружения. Режимы: ни одного ввода нет — release unsigned (CI-путь, сборка
    // не падает); ввод частичный или keystore-файл отсутствует — явная ошибка
    // конфигурации с перечислением недостающих полей (publish-ready релиз не должен
    // тихо собираться unsigned).
    val keystorePath: String? =
        (findProperty("spider.keystorePath") as String?) ?: System.getenv("SPIDER_KEYSTORE_PATH")
    val keystorePassword: String? =
        (findProperty("spider.keystorePassword") as String?)
            ?: System.getenv("SPIDER_KEYSTORE_PASSWORD")
    val keyAlias: String? =
        (findProperty("spider.keyAlias") as String?) ?: System.getenv("SPIDER_KEY_ALIAS")
    val keyPassword: String? =
        (findProperty("spider.keyPassword") as String?) ?: System.getenv("SPIDER_KEY_PASSWORD")

    val signingInputs = listOf(
        "spider.keystorePath / SPIDER_KEYSTORE_PATH" to keystorePath,
        "spider.keystorePassword / SPIDER_KEYSTORE_PASSWORD" to keystorePassword,
        "spider.keyAlias / SPIDER_KEY_ALIAS" to keyAlias,
        "spider.keyPassword / SPIDER_KEY_PASSWORD" to keyPassword
    )

    signingConfigs {
        if (signingInputs.any { it.second != null }) {
            // Подпись запрошена: все четыре поля обязательны, иначе — явный отказ.
            val missing = signingInputs.filter { it.second == null }.map { it.first }
            check(missing.isEmpty()) {
                "Релизная подпись запрошена, но не заданы: ${missing.joinToString("; ")}. " +
                    "Задайте все четыре ввода (gradle-свойства spider.* или env SPIDER_*)."
            }
            val keystoreFile = file(keystorePath!!)
            check(keystoreFile.isFile) {
                "Keystore не найден: ${keystoreFile.absolutePath} — проверьте spider.keystorePath / SPIDER_KEYSTORE_PATH."
            }
            create("release") {
                storeFile = keystoreFile
                storePassword = keystorePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
            }
            logger.lifecycle("release будет подписан: keystore=${keystoreFile.name} alias=$keyAlias")
        } else {
            logger.lifecycle(
                "Вводы подписи не заданы — release собирается unsigned (CI-режим). " +
                    "Для signed-релиза задайте spider.keystorePath/keystorePassword/keyAlias/keyPassword или SPIDER_KEYSTORE_*/SPIDER_KEY_*"
            )
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // F7 релизная упаковка: минимизованный и shrinkнутый release-APK.
            // Правила сохранения uniffi/JNA — в proguard-rules.pro (подключён явно:
            // без proguardFiles AGP его не подхватывает сам).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Debug-отладка в релизе запрещена (дефолт, но фиксируем явно).
            isDebuggable = false
            isJniDebuggable = false
            // Подписываем, только если keystore задан; иначе unsigned (CI).
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // kotlinOptions { jvmTarget = String } в Kotlin 2.4.21 — ошибка компиляции скрипта,
    // целевой байткод выставляем через compilerOptions DSL.
    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    testOptions {
        unitTests.all { test ->
            // Нативный прогон крипто-API сопряжения в хост-тестах зоны: uniffi-биндинги
            // ищут libspider_core.so по этому свойству, а их дефолт — target/debug
            // относительно каталога модуля (которого нет). Общая тестовая JVM
            // инициализирует биндинги один раз: без свойства первый же контакт с ними
            // роняет их класс намертво, и настоящий прогон операций ядра в зоне
            // становится невозможен (диагноз сессии A9 2026-11-30).
            val coreLib = rootProject.layout.projectDirectory
                .file("target/debug/libspider_core.so").asFile
            if (coreLib.isFile) {
                test.systemProperty(
                    "uniffi.component.spider_core.libraryOverride",
                    coreLib.absolutePath
                )
            }
        }
    }

    buildFeatures {
        compose = true
        // BuildConfig.DEBUG нужен guarding'у стендовых intent-extra (F-15 аудита):
        // в release чужой intent не должен уводить swarm на свой bootstrap.
        buildConfig = true
    }

    sourceSets {
        // Сгенерированные uniffi-биндинги и адаптер UniffiCoreGateway приходят из
        // зависимости project(":shared") — она компилирует те же каталоги в свой
        // вариант. Свой srcDir на них здесь давал дубль классов
        // (uniffi.spider_core.* определен дважды) и ронял mergeDexRelease:
        // release-вариант до этой правки не собирался вовсе.
        named("release") {
            // Ядро release-варианта — из сгенерированного каталога (F-21 аудита):
            // debug-profile .so из main/jniLibs не должна попадать в поставку.
            jniLibs.srcDir(layout.buildDirectory.dir("generated/releaseJniLibs"))
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/LICENSE.md",
                "/META-INF/LICENSE-notice.md",
                "/META-INF/{ALIASES,NOTICE.md}"
            )
        }
    }
}

// Репозитории не объявляем: корневой settings.gradle.kts даёт единый список
// через dependencyResolutionManagement (PREFER_SETTINGS).

// --- Нативное ядро для release-варианта (F-21 аудита) ---
// В src/main/jniLibs лежит debug-profile libspider_core.so (~14 МБ): её туда
// кладёт гейт phase3-gate для отладки на эмуляторе, и этот артефакт попадал
// во все варианты сборки, включая release. Release для x86_64-linux-android
// весит ~8 МБ и до этой правки никакой задачей клиента не собирался.
// Release-вариант теперь берёт ядро из сгенерированного каталога:
// cargo build --release + llvm-strip перед упаковкой.

// Корень SDK: окружение, затем local.properties, затем домашний каталог.
val androidSdkRoot: File =
    listOfNotNull(
        System.getenv("ANDROID_SDK_ROOT"),
        System.getenv("ANDROID_HOME"),
        rootProject.layout.projectDirectory.file("local.properties").asFile
            .takeIf { it.isFile }
            ?.readLines()
            ?.firstOrNull { it.startsWith("sdk.dir=") }
            ?.removePrefix("sdk.dir="),
        System.getProperty("user.home") + "/Android/Sdk"
    )
        .map(::File)
        .firstOrNull { it.isDirectory }
        ?: error("Android SDK не найден: задайте ANDROID_HOME или sdk.dir в local.properties")

// Каталог тулчейна NDK: версия гейта phase3-gate приоритетна, иначе новейшая.
val ndkToolchainBinaries: File =
    listOfNotNull(
        System.getenv("SPIDER_NDK_VERSION")
            ?.let { File(androidSdkRoot, "ndk/$it/toolchains/llvm/prebuilt/linux-x86_64/bin") },
        File(androidSdkRoot, "ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin")
    )
        .firstOrNull { it.isDirectory }
        ?: File(androidSdkRoot, "ndk")
            .listFiles { file -> file.isDirectory }
            ?.sortedByDescending { file -> file.name }
            ?.map { file -> File(file, "toolchains/llvm/prebuilt/linux-x86_64/bin") }
            ?.firstOrNull { it.isDirectory }
        ?: error("NDK не найден в ${androidSdkRoot}/ndk — сборка release-.so невозможна")

// Аудит A7 real-device 2026-11-28: APK обязан нести libspider_core.so для КАЖДОГО
// ABI целевого устройства (иначе UnsatisfiedLinkError на реальном железе, гейты
// на x86_64-эмуляторе этого не видят). Список ABI — единственный источник правды
// для guard'а verifyApkNativeLibs ниже и для scripts/ci/build-android-core-so.sh.
val requiredNativeAbis = listOf("x86_64", "arm64-v8a")

// Пары «cargo target -> ABI-каталог jniLibs» для release-сборки ядра.
val releaseNativeTargets = listOf(
    "x86_64-linux-android" to "x86_64",
    "aarch64-linux-android" to "arm64-v8a"
)

val buildNativeCoreReleaseTasks = releaseNativeTargets.map { (cargoTarget, _) ->
    tasks.register("buildNativeCoreRelease${cargoTarget.replace('-', '_')}", Exec::class.java) {
        group = "spider-chat"
        description = "Собирает libspider_core.so в release-профиле под $cargoTarget"
        workingDir = rootProject.layout.projectDirectory.asFile
        // Линкер таргета Android берем из NDK (как в scripts/ci/phase3-gate.sh).
        // В NDK 28 у aarch64 нет versionless-ссылки — берём версионированный под minSdk=26.
        val linkerEnv = "CARGO_TARGET_${cargoTarget.replace('-', '_').uppercase()}_LINKER"
        val linker = if (File(ndkToolchainBinaries, "$cargoTarget-clang").canExecute()) {
            "$cargoTarget-clang"
        } else {
            "${cargoTarget}26-clang"
        }
        environment(linkerEnv, linker)
        environment("PATH", "$ndkToolchainBinaries:" + System.getenv("PATH"))
        commandLine("cargo", "build", "-p", "spider-core", "--target", cargoTarget, "--release")
    }
}

// Обратная совместимость: прежнее имя задачи теперь собирает ОБА ABI.
val buildNativeCoreRelease by tasks.registering {
    group = "spider-chat"
    description = "Собирает libspider_core.so в release-профиле под все requiredNativeAbis"
    dependsOn(buildNativeCoreReleaseTasks)
}

// Сгенерированный jniLibs только для release: debug по-прежнему берёт .so из
// src/main/jniLibs (её туда кладёт гейт), поведение гейта не меняется.
val prepareReleaseJniLibs by tasks.registering {
    group = "spider-chat"
    description = "Собирает, снимает символы и выкладывает release-profile libspider_core.so для всех ABI (release-вариант)"
    dependsOn(buildNativeCoreReleaseTasks)
    val outDir = layout.buildDirectory.dir("generated/releaseJniLibs")
    outputs.dir(outDir)
    doLast {
        // Отладочные символы на устройстве не нужны: strip уменьшает .so примерно
        // вдвое, динамические символы (uniffi-экспорт для JNI) сохраняются.
        val strip = File(ndkToolchainBinaries, "llvm-strip")
        releaseNativeTargets.forEach { (cargoTarget, abiDir) ->
            val built = rootProject.layout.projectDirectory
                .file("target/$cargoTarget/release/libspider_core.so").asFile
            check(built.isFile) {
                "Нет нативного ядра ${built.absolutePath}: сборка release-.so ($cargoTarget) не удалась"
            }
            val destDir = outDir.get().asFile.resolve(abiDir).apply { mkdirs() }
            val dest = File(destDir, "libspider_core.so")
            built.copyTo(dest, overwrite = true)
            if (strip.canExecute()) {
                val process = ProcessBuilder(strip.absolutePath, "--strip-unneeded", dest.absolutePath)
                    .inheritIO()
                    .start()
                check(process.waitFor() == 0) { "llvm-strip не справился с ${dest.name}" }
            }
            logger.lifecycle("release jniLibs: $abiDir ${dest.length() / 1024 / 1024} МБ, $dest")
        }
    }
}

// --- ABI-гард (аудит A7 real-device 2026-11-28) ---
// APK, который не несёт libspider_core.so для ABI целевого устройства, на реальном
// железе падает с UnsatisfiedLinkError — та же класс дефекта, что молча пропущенный
// тест. Гард падает со сборкой, если в APK нет .so хотя бы для одного requiredNativeAbis.
fun sha256OfBytes(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { byte ->
            Integer.toHexString(byte.toInt() and 0xFF).padStart(2, '0')
        }

fun registerApkAbiGuard(guardName: String, variant: String, packageTaskName: String) {
    tasks.register(guardName) {
        group = "verification"
        description = "Гард: $variant APK обязан нести libspider_core.so для всех ABI из requiredNativeAbis"
        dependsOn(packageTaskName)
        doLast {
            val apkDir = layout.buildDirectory.dir("outputs/apk/$variant").get().asFile
            val apk = apkDir.listFiles()?.filter { it.extension == "apk" }?.maxByOrNull { it.lastModified() }
                ?: error("$variant APK не найден в $apkDir — сначала выполните $packageTaskName")
            // Источники, из которых ядро законно попадает в APK этого варианта.
            val strippedDirName = "strip${variant.replaceFirstChar { it.titlecase() }}DebugSymbols"
            val candidateDirs = listOf(
                File(projectDir, "src/main/jniLibs"),
                layout.buildDirectory.dir("generated/releaseJniLibs").get().asFile,
                layout.buildDirectory.dir("intermediates/merged_native_libs/$variant/out/lib").get().asFile,
                layout.buildDirectory.dir("intermediates/stripped_native_libs/$variant/$strippedDirName/out/lib").get().asFile
            )
            ZipFile(apk).use { zip ->
                val missing = requiredNativeAbis.filter { abi ->
                    zip.getEntry("lib/$abi/libspider_core.so") == null
                }
                check(missing.isEmpty()) {
                    "APK ${apk.name} не содержит libspider_core.so для ABI: ${missing.joinToString()}. " +
                        "Соберите ядро под эти ABI (scripts/ci/build-android-core-so.sh для debug, " +
                        "buildNativeCoreRelease* для release) — иначе на устройстве с таким ABI будет " +
                        "UnsatisfedLinkError (дефект real-device 2026-11-28)."
                }
                // Баиты .so в APK обязаны совпадать с проверенным гардом свежести артефактом:
                // иначе в APK уезжает ядро из непроверенного источника (например одноимённая
                // библиотека из зависимости), а freshness-гард такого не видит.
                requiredNativeAbis.forEach { abi ->
                    val entry = zip.getEntry("lib/$abi/libspider_core.so")
                    val apkHash = sha256OfBytes(zip.getInputStream(entry).readBytes())
                    val candidates = candidateDirs.map { File(it, "$abi/libspider_core.so") }.filter { it.isFile }
                    val matched = candidates.firstOrNull { sha256OfBytes(it.readBytes()) == apkHash }
                    check(matched != null) {
                        "APK ${apk.name} несёт libspider_core.so ($abi), не совпадающую ни с одним " +
                            "проверенным источником (хеш в APK $apkHash; источники: " +
                            "${candidates.joinToString { "${it.absolutePath}=${sha256OfBytes(it.readBytes())}" }}). " +
                            "В APK уехало ядро из непроверенного места — сборка не может считаться свежей."
                    }
                }
            }
            logger.lifecycle(
                "ABI-гард $variant: ${apk.name} несёт libspider_core.so для " +
                    "${requiredNativeAbis.joinToString()} из проверенных источников"
            )
        }
    }
}

registerApkAbiGuard("verifyDebugApkNativeLibs", "debug", "packageDebug")
registerApkAbiGuard("verifyReleaseApkNativeLibs", "release", "packageRelease")
// assemble* тянет guard лениво (variants регистрируются AGP после apply плагина).
tasks.matching { it.name == "assembleDebug" }.configureEach {
    dependsOn("verifyDebugApkNativeLibs")
}
tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn("verifyReleaseApkNativeLibs")
}

// --- Гард свежести ядра в APK (сессия A9, 2026-11-30) ---
// Закрытая дыра: закоммиченная .so в src/main/jniLibs оставалась от старой сборки
// ядра, когда HEAD ядра сдвинулся позже её коммита и дерево чистое — эвристика
// «git diff по jniLibs» это не видит, APK уезжал с устаревшим ядром. Гард сверяет
// содержимое исходников ядра с отметкой, записанной при сборке .so, и роняет
// assemble* до упаковки APK. Автопересборка из текущего HEAD (с чисткой кэша
// cargo) — по явному разрешению SPIDER_SO_AUTOREBUILD=1.
val verifyCoreSoFreshness by tasks.register<Exec>("verifyCoreSoFreshness") {
    group = "verification"
    description = "Гард: libspider_core.so в src/main/jniLibs соответствует текущим исходникам ядра"
    workingDir = rootProject.layout.projectDirectory.asFile
    commandLine("bash", "scripts/ci/core-so-freshness.sh", "check")
}
tasks.matching { it.name == "assembleDebug" || it.name == "assembleRelease" }.configureEach {
    dependsOn(verifyCoreSoFreshness)
}
// Гард обязан отработать до упаковки: иначе APK уже собран к моменту отказа.
// dependsOn, а не mustRunAfter — иначе прямой вызов packageDebug/installDebug
// собирал APK мимо проверки свежести ядра (F17 аудита 2026-12-02).
tasks.matching { it.name == "packageDebug" || it.name == "packageRelease" }.configureEach {
    dependsOn(verifyCoreSoFreshness)
}
// installDebug тянет packageDebug, но ABI-гард висит на assemble* — подключаем
// его и сюда, чтобы установка на устройство тоже не прошла мимо проверки APK.
tasks.matching { it.name == "installDebug" }.configureEach {
    dependsOn("verifyDebugApkNativeLibs")
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    // compose-runtime явно: mutableStateOf в RoomController и экранах.
    implementation("androidx.compose.runtime:runtime")
    implementation("androidx.compose.material3:material3")

    // QR своего публичного ключа для blind-pairing: рендер BitMatrix на Canvas,
    // javase-модуль zxing не нужен.
    implementation("com.google.zxing:core:3.5.3")

    // Общий домен из shared/ (A3): uniffi-биндинги + домен (каталог clients/android — зона A4).
    // shared не publieт consommable AAR для android-варианта, поэтому jar подключаем
    // напрямую — иначе в APК не попадают классы uniffi.spider_core.* и ядро не стартует.
    implementation(project(":shared")) {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-test-junit5")
        exclude(group = "org.junit.jupiter")
        exclude(group = "org.junit.platform")
        exclude(group = "org.opentest4j")
        exclude(group = "org.apiguardian")
        exclude(group = "net.java.dev.jna", module = "jna")
        // F-26: shared тянет sqlite-driver (JVM-артефакт -> jdbc-driver/org.sqlite.jdbc3),
        // на Android не нужен и ломает R8 (java.sql/slf4j отсутствуют). Durable-хранилище
        // идёт поверх android-driver, объявленного ниже.
        exclude(group = "app.cash.sqldelight", module = "jdbc-driver")
        exclude(group = "org.xerial", module = "sqlite-jdbc")
    }

    // JNA с нативной частью под Android: в AAR лежат libjnidispatch.so для всех ABI
    // (иначе UnsatisfiedLinkError com/sun/jna/android-x86-64/libjnidispatch.so при старте).
    implementation("net.java.dev.jna:jna:5.12.0@aar")

    // F-26: durable-хранилище (SqliteStorageRepository из shared) поверх SQLDelight —
    // API SqlDriver и AndroidSqliteDriver нужны на compile classpath модуля (shared
    // объявляет их как implementation и не отдаёт наружу). Только android-driver:
    // sqlite-driver (JVM-артефакт с org.sqlite.jdbc3) на Android не нужен и ломает R8.
    implementation("app.cash.sqldelight:android-driver:2.4.1")

    testImplementation(kotlin("test-junit5"))
    // Хост-тесты собираются на JVM: там нативники JNA не нужны, plain jar достаточно.
    testImplementation("net.java.dev.jna:jna:5.12.0")
    // F-26: хост-тесты шва StorageFactory гоняют настоящий SqliteStorageRepository
    // (shared) поверх JdbcSqliteDriver с файловой БД (класс в sqlite-driver, JVM-тесты).
    testImplementation("app.cash.sqldelight:sqlite-driver:2.4.1")
    // Чтение core-векторов tests/vectors/crypto (group_apply) в хост-тестах: org.json
    // из android.jar в юнит-тестах — заглушка, нужен настоящий jar.
    testImplementation("org.json:json:20240303")
}

// JUnit Jupiter (JUnit 5) для хост-тестов модуля.
tasks.withType<Test> {
    useJUnitPlatform()
}

// Упаковка release ждёт подготовки ядра: иначе в APK уедет .so из main/jniLibs.
tasks.matching { it.name == "mergeReleaseJniLibFolders" }.configureEach {
    dependsOn(prepareReleaseJniLibs)
}
