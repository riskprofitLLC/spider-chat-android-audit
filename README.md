# spider-chat — Android-клиент (копия для стороннего аудита)

Вырезка из монорепозитория spider-chat: **только клиентская (Android) часть**.
Серверная/ядерная часть (Rust-ядро `core-rust`, JVM-таргет shared-модуля) в копию
не входит — аудит проводится именно клиентской части.

## Состав

| Путь | Что это |
|---|---|
| `clients/android/` | Android-приложение (Kotlin, Jetpack Compose): UI, звонки, модерация, хранилище |
| `shared/` | Общий KMP-модуль, только Android/common-части (`commonMain`, `androidMain`, `androidUnitTest`): домен, uniffi-биндинги к ядру, UI-компоненты |
| `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/wrapper/gradle-wrapper.properties` | Сборка Gradle (wrapper jar не включён — нужен системный Gradle ≥ 8.13) |

## Что намеренно исключено

- **Rust-ядро (`core-rust/`) и корневые Cargo-файлы** — серверная/ядерная часть, вне скоупа аудита.
- **JVM-таргет shared-модуля** (`jvmMain`/`jvmTest`) — десктопная часть, вне скоупа.
- Сторонние библиотеки и их исходники (androidx, compose и т.д.) — только манифесты зависимостей в `*.gradle.kts`.
- Артефакты сборки (`build/`, `.gradle/`, `jniLibs/*.so`), сгенерированные uniffi-биндинги (`shared/generated/`).
- Ключи, keystore, `local.properties`, CI-секреты — в репозитории их нет.
- Внутренние рабочие материалы (operator/, promts/, keet-reference/).

## Сборка

Требования: JDK 17, Android SDK (compileSdk 36), Gradle ≥ 8.13.
Ядро (`core-rust`) в копию не входит — для полной сборки APK нужен основной репозиторий;
для аудита кода достаточно этой копии.

Тесты клиента: `./gradlew :clients:android:testDebugUnitTest` (потребует ядро из основного репозитория).

## Замечания для аудитора

- Криптографические вызовы идут через uniffi-биндинги к ядру (`shared/src/uniffi/`); само ядро в копию не входит.
- Формат конверта и инварианты описаны в `shared/docs/` — **не входят** (серверная часть); запросить у владельца при необходимости.
- Решения по дизайну клиента — в `clients/android/DECISIONS.md` и `shared/DECISIONS.md` (если присутствует).
- Известные ограничения — в `clients/android/READINESS.md`, `AUDIT-FINDINGS.md`.
- Версия: 0.1.0 (versionCode 1).
