// shared — KMP домен (A3). jvm-таргет рабочий (зелёный); android-таргет добавлен ниже.
// AGP 8.13.2 + Kotlin MPP 2.4.21 — совместимые версии (кэш Gradle, сеть не нужна);
// версия тянется из корневого constraint (com.android.* 8.13.2, apply false).
plugins {
    id("com.android.library")
    kotlin("multiplatform") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose") version "1.9.3"
}

repositories {
    mavenCentral()
    google()
}

android {
    compileSdk = 36
    namespace = "spider.chat.shared"

    defaultConfig {
        minSdk = 24
        targetSdk = 36
    }

    sourceSets {
        named("main") {
            // jniLibs с нативной частью uniffi-биндингов — каталог появится после
            // scripts/gen-bindings.sh (владелец A8); защита «если существует»,
            // иначе сборка падает до первой генерации.
            val jniDir = file("build/generated/uniffi/jniLibs")
            if (jniDir.exists()) {
                jniLibs.srcDirs(jniDir)
            }
        }
    }
}

kotlin {
    jvm {}
    androidTarget { }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
                // JNA API требуется сгенерированным uniffi-биндингам (com.sun.jna.*) для компиляции на всех таргетах.
                // Нативная часть объявляется отдельно по таргетам: jvmMain — обычный jar,
                // androidMain — @aar с .so (иначе UnsatisfiedLinkError libjnidispatch.so на Android).
                compileOnly("net.java.dev.jna:jna:5.12.0")
                // Compose Multiplatform для общих UI-компонентов (VoiceMessageCard, FileTransferScreen и т.п.).
                implementation(compose.runtime)
                implementation(compose.material3)
                implementation(compose.ui)
                implementation(compose.foundation)
                // Только API драйвера (SqlDriver/QueryResult) — в commonMain, чтобы клиенты
                // создавали хранилище через фабрику и никогда не импортировали SQLDelight.
                // Конкретные драйверы подключены по source set ниже: jdbc — только jvm,
                // android-driver — только android (никакого JVM/sqlite-jdbc артефакта
                // на classpath Android-приложения, R8/proguard не ругается).
                api("app.cash.sqldelight:runtime:2.4.1")
            }
            // Сгенерированные uniffi-биндинги (скрипт scripts/gen-bindings.sh, вызывается из ci.sh до gradle-шага).
            kotlin.srcDir("${rootProject.projectDir}/shared/generated/uniffi")
            // Адаптер над биндингами (shared/src/uniffi/kotlin) — подключается сразу, так как
            // библиотека uniffi.spider_core уже доступна через kotlin.srcDir выше.
            val adapterDir = file("${rootProject.projectDir}/shared/src/uniffi/kotlin")
            if (adapterDir.exists()) {
                kotlin.srcDir(adapterDir)
            }
        }
        val jvmMain by getting {
            dependencies {
                implementation(kotlin("test-junit5"))
                // JNA runtime для JVM: обычный jar, нативная библиотека грузится из jar-ресурсов.
                implementation("net.java.dev.jna:jna:5.12.0")
                // sqlite-driver в jvmMain: его JVM-вариант несёт JdbcSqliteDriver + sqlite-jdbc
                // (desktop, jvmTest). Только jvm — на Android этот артефакт не попадает.
                implementation("app.cash.sqldelight:sqlite-driver:2.4.1")
            }
        }
        val jvmTest by getting {
            dependencies {
                implementation(kotlin("test-junit5"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
                // Разбор JSON тест-векторов tests/vectors/envelope
                implementation("org.json:json:20240303")
                // Argon2id только для прогона вектора storage_kdf_argon2id (D12): тестовый scope, продакшн не трогаем
                implementation("org.bouncycastle:bcprov-jdk18on:1.79")
            }
        }
        val androidUnitTest by getting {
            dependencies {
                // Robolectric: androidUnitTest на JVM — позволяет прогонять AndroidSqliteDriver
                // (android.database.sqlite) в юнит-тестах, включая конкурентные сценарии.
                implementation("org.robolectric:robolectric:4.18.1")
                implementation("androidx.test:core:1.6.1")
                implementation("junit:junit:4.13.2")
                implementation("org.junit.vintage:junit-vintage-engine:5.10.1")
                implementation(kotlin("test-junit5"))
            }
        }
        val androidMain by getting {
            dependsOn(commonMain)
            dependencies {
                // JNA для Android: @aar — в AAR нативные .so под все ABIs,
                // Gradle_packager упаковывает нужные в APK под архитектуру устройства/эмулятора.
                implementation("net.java.dev.jna:jna:5.12.0@aar")
                // AndroidSqliteDriver — платформенный SqlDriver поверх android.database.sqlite.
                // Только android: jdbc-артефакты сюда не попадают.
                implementation("app.cash.sqldelight:android-driver:2.4.1")
            }
        }
    }
}

// Без этого Gradle берёт JUnit 4-раннер и тесты Jupiter молча не запускаются
tasks.withType<Test> {
    useJUnitPlatform()
    // Robolectric: androidUnitTest исполняет android-драйверы на JVM (SDK 35).
    systemProperty("robolectric.sdk", "35")
    // Векторы лежат в tests/vectors относительно корня репозитория
    workingDir = rootProject.projectDir
}
