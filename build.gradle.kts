// Корневой build: плагины объявляются здесь с apply false, чтобы модули
// подключали их явно. На Фазе 1 реальных KMP-таргетов ещё нет — только каркас.
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    kotlin("multiplatform") version "2.4.21" apply false
    kotlin("jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.9.3" apply false
}
