// Корневой settings: KMP-модуль общего домена + клиентские модули.
// clients/android и clients/desktop подключены как подмодули заранее:
// пока в них только README, Gradle создаст проекты, когда появятся build-файлы.
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

// Единые репозитории для всех модулей: проектные repositories{} игнорируются,
// чтобы модули не дублировали список.
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "spider-chat"

include(":shared")
include(":clients:android")
include(":clients:desktop")
