# F7 — runbook релиза Android (исполняемый)

Один скрипт: `clients/android/scripts/release.sh` (есть `--dry-run`). Ключи — только через
env/файлы вне репозитория; владение ключами — решение владельца, в репо ничего не вшито.

## Обязательные вводы (env, даёт владелец)

| env | смысл | отказ при неверном вводе |
|---|---|---|
| `SPIDER_KEYSTORE_PATH` | keystore (JKS/PKCS12) вне репо | `FAIL|keystore не найден: …` |
| `SPIDER_KEYSTORE_PASSWORD` | пароль хранилища | `FAIL|keystore не открылся…` (keytool) |
| `SPIDER_KEY_ALIAS` | alias ключа | `FAIL|alias … не найден в keystore` |
| `SPIDER_KEY_PASSWORD` | пароль ключа | падает на подписи с внятной ошибкой gradle |

Частичный ввод без остальных → падение конфигурации с перечислением недостающих полей.

## Runbook (все шаги внутри release.sh, каждый печатает артефакт/проверку)

| Шаг | Что делает | Артефакт | Проверка |
|---|---|---|---|
| 0 | preflight: java/keytool/apksigner/aapt + 4 ввода | — | каждый FAIL громкий и ранний |
| 1 | `gen-bindings.sh` + `prepareReleaseJniLibs` (свежие биндинги и release .so, BLOCKER #24) | `shared/generated/uniffi`, `build/generated/releaseJniLibs` | падение = FAIL |
| 2 | `assembleRelease` signed+minified | `build/outputs/apk/release/android-release.apk` | BUILD SUCCESSFUL |
| 3 | `apksigner verify -v` + `--print-certs` | — | `Verifies`, v2=true, 1 signer, DN == keytool Owner |
| 4 | `aapt badging` + dexdump | — | launchable-activity; uniffi>1000 refs; JNA>500; `Pointer.peer` сохранён |
| 5 | `bundleRelease` signed | `build/outputs/bundle/release/android-release.aab` | файл на месте |

## Доказано исполнением (2026-11-27, throwaway keystore в /tmp, удалён после)

`SPIDER_KEYSTORE_PATH=/tmp/rel-run/ks.jks … bash clients/android/scripts/release.sh` →
`РЕЛИЗ ГОТОВ`: APK 8 549 899 байт, AAB 6 572 256 байт; `apksigner: Verifies, v2=true, 1 signer,
DN совпал: CN=spider-chat-rel-runbook…`; dex: uniffi=3923, jna=2911, Pointer.peer сохранён.
Dry-run без ключа → план шагов; неверный путь keystore → `FAIL|keystore не найден`.

Что ждёт реальных ключей: только шаг 0 (вводы владельца) и шаг 3 (сверка DN с боевым cert).

## Что нужно поставить (все четыре ввода, иначе явная ошибка конфигурации)

Либо gradle-свойства, либо env-переменные:

| gradle -P | env | смысл |
|---|---|---|
| `spider.keystorePath` | `SPIDER_KEYSTORE_PATH` | путь к keystore-файлу (JKS/PKCS12) |
| `spider.keystorePassword` | `SPIDER_KEYSTORE_PASSWORD` | пароль хранилища |
| `spider.keyAlias` | `SPIDER_KEY_ALIAS` | alias ключа подписи |
| `spider.keyPassword` | `SPIDER_KEY_PASSWORD` | пароль ключа |

Команда: `./gradlew :clients:android:assembleRelease -Pspider.keystorePath=... -Pspider.keystorePassword=... -Pspider.keyAlias=... -Pspider.keyPassword=...`
→ `clients/android/build/outputs/apk/release/android-release.apk` (подписанный, minify+shrink, release-`.so` внутри).
AAB: `./gradlew :clients:android:bundleRelease` → `android-release.aab`.

Ни одного ввода нет → `android-release-unsigned.apk` (CI-путь, сборка не падает, в логе
явное сообщение «unsigned (CI-режим)»). Частичный ввод или отсутствующий файл keystore →
сборка падает с перечислением недостающих полей (проверено: «Релизная подпись запрошена,
но не заданы: ...», «Keystore не найден: ...»).

## Доказательства (2026-11-26, throwaway keystore вне репозитория, удалён после проверки)

Signed: `assembleRelease` с тестовым keystore → `apksigner verify -v`:
`Verifies`, `v2 scheme: true`, `Number of signers: 1`,
cert DN `CN=spider-chat-e2e-test, OU=e2e, O=throwaway, C=RU`,
SHA-256 `9e5d69c4a49558901634b4d3f54561189b25eee542b0c7ab0e3bdb7592276a93`.

Unsigned CI: `assembleRelease` без ввода → `android-release-unsigned.apk`,
`apksigner verify` → «DOES NOT VERIFY / Missing META-INF/MANIFEST.MF» (ожидаемо).

Минимизация: R8 minify + shrink resources включены, `proguard-rules.pro` держит
uniffi/JNA; в dex после R8 — 1254 refs на `uniffi/spider_core` (ядро не вырезано).

## Блокер вне зоны на момент аудита

HEAD `19e9dfd`: `:shared:compileReleaseKotlinAndroid` падает — `RoomEngine.kt:43` when
не исчерпывающий после добавления `EnvelopeType.EPOCH_KEYS` (ветка есть в строке 81,
нет в строке 43). Зона shared (A3/A5) — эскалировано; из-за этого
`:clients:android:testReleaseUnitTest` (тесты на release-варианте) сейчас не стартует.
Хост-тесты на debug-варианте зелёные: 282/0.

## Выживание после minify (доказано 2026-11-26)

- `testReleaseUnitTest`: 297/0 на release-варианте (но unit-тесты не гоняют minified dex).
- `assembleRelease` + dex-проверка: uniffi/JNA на месте (keep-rules), app-классы в mapping.txt,
  launchable-activity в badging. Рефлексия в зоне — только framework-kontrакты; сериализация —
  текст/бинарники без имён классов. Не покрыто: прогон minified dex на реальном устройстве.

## Signed+minified release end-to-end на эмуляторе (2026-11-27, эмулятор bob36:5594)

ВЫПОЛНЕНО:
- signed+minified `assembleRelease` (throwaway keystore вне репо) — `apksigner verify -v`:
  `Verifies`, v2 scheme true, 1 signer, cert `CN=spider-chat-final-e2e, OU=e2e, O=throwaway, C=RU`,
  SHA-256 `7de8eaaf9f3c208a00b682d2d181356a601ec81869be5687498a900f6dcbc549`.
- install на эмуляторе (после uninstall старой debug-подписи — UPDATE_INCOMPATIBLE иначе), launch MainActivity.
- identity создан на устройстве: logcat `identity: авторский ключ ядра c19bb1a7…`.
- durable БД открыта без падений: `core started`, процесс жив (pidof), host-тесты
  (`RealDatabasePersistenceTest`) доказывают создание файла БД через тот же шов.
- Найдены и закрыты 2 настоящих release-only дефекта (см. DECISIONS п.163):
  schema.version=0 в драйвере (обход в своём шве, version=1; в shared — эскалировано A3)
  и proguard-rules.pro не подключался (proguardFiles не был объявлен) — JNA Pointer.peer
  переименовывался, UnsatisfiedLinkError на устройстве.

НЕ ВЫПОЛНЕНО / блокеры:
- прямой листинг файла БД на устройстве — release-пакет не debuggable, run-as запрещён, root нет;
  компенсировано: нет краша SQLiteOpenHelper + host-тесты на реальном файле БД.
