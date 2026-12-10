# A4 — таблица находок самоаудита зоны (для release-вердикта)

HEAD на момент аудита: `001f03f` (+ мои коммиты до `274f154`). Зона: `clients/android/**`.
Полный текст аудита — `DECISIONS.md` пп. 152–157; F-26 анализ — `DURABLE-STORAGE.md`.

| ID | Severity | План-строка | Находка | Код | Статус | Регресс-тест / доказательство |
|---|---|---|---|---|---|---|
| A4-F3-NOTIFY | HIGH | Ф3 «уведомления о входящих при работающем сервисе» | `Notifications.showIncoming` был мёртвым кодом — ни одного вызова | `notify/Notifications.kt` → проводка в `ui/RoomController.kt` (`incomingNotifier` в `applyReceivedEnvelope`), `data/SpiderCoreRuntime.kt` | **CLOSED** `44e793d` | `IncomingNotificationTest` (2 теста: уведомление на входящем incl. из SF-блоба; нет уведомления на своё эхо) |
| A4-F4-PIN | MEDIUM | Ф4 «модерация (pin/mute/remove)» | операции pin нет в общей модели — `ModerationAction` = Mute/Kick/Ban только | `shared/.../ModerationAction.kt` (вне зоны) | **OPEN → A3 (shared)**, evidence на HEAD `001f03f`: enum без Pin; Android UI покрывает mute/kick/ban (`ui/ModerationScreen.kt`) | нет (вне зоны); при появлении Pin в домене — тест паритета как в `CallScreenParityTest` |
| A4-F7-PACK | INFO | Ф7 «релизная упаковка APK/AAB с минимализацией» | проверка: minify+shrink включены, proguard держит uniffi/JNA; `assembleRelease` → APK, `bundleRelease` → `android-release.aab` | `clients/android/build.gradle.kts`, `proguard-rules.pro` | **CLOSED** `e639dec` (сборки зелёные, apksigner проверен на signed/unsigned путях) | сборка `assembleRelease`/`bundleRelease` в CI; signed-путь — ручная проверка с временным keystore |
| A4-B1-RELAY-ADDR | HIGH | Ф1 «при запрете прямого пути работает relay»; e2e B1 positive (A7-b1-e2e-2026-11-29) | устройство публиковало в DHT только LAN-адрес, закрытый снаружи: relay-адреса контракта стенда клиент не принимал и не передавал в ядро, circuit не резервировался; ключ desktop, инъецированный после старта ядра, не доходил до контроллера («peer lookup desktop:» пусто) | **CLOSED** `clients/android/**`: EXTRA_RELAY_ADDRS -> NetworkSettingsStore -> CoreConfigRecord.relayAddrs; пере-анонс за infra-connected и потолок свежести записи DHT 30 c; applyDesktopPeerKey к живому контроллеру + применение сохранённого ключа в ветке «ядро уже запущено» | `RelayReachabilityTest` 5/5; прогон зоны 342/0; DECISIONS п.205–208 |
| A4-F21-SIGN | MEDIUM (old, F-21) | Ф7 «подпись релиза» | signingConfig не был настроен | `build.gradle.kts` signingConfigs | **CLOSED (механизм)** `e639dec`: keystore из свойств/env, явные ошибки при частичном вводе, unsigned CI-путь сохранён. **Хранение ключей — решение владельца** (флагнуто оператору) | негативные кейсы конфигурации проверены вручную (частичные вводы → clear error) |

## Покрытие фазовых строк зоны A4 тестами (все зелёные на момент до блокера shared)

- Ф3: FGS + share-интенты — `MainActivity`/`SwarmKeepAliveService`; guard extras — тесты F-15 (п.93–96 DECISIONS).
- Ф4: участники/роли/модерация — `ModerationActionsTest`, `RoomControllerTest`.
- Ф5: звонок/аудио/голос — `CallScreenParityTest` (7), `CallAudioSelectionTest` (5), `AudioDevicesTest` (4), `VoiceRobustnessTest` (8).
- Ф6: выживание/standby/SF-resume — `SurvivalEventResumeTest` (3), `SfResumeAfterKillTest` (3), `SfClientCoordinatorTest` (5), `SfDeliveryStatusTest` (3), `StandbyPolicyTest` (5), `StandbyDeliveryProofTest` (3), `CallStandbyGuardTest` (6).
- Ф7: упаковка/подпись — см. таблицу выше.

Итого хост-тестов зоны на последнем зелёном прогоне: **269, 0 падений**
(`:clients:android:testDebugUnitTest --rerun-tasks`).

## Блокер вне зоны (не влияет на таблицу, но блокирует свежий прогон)

`:shared:compileDebugKotlinAndroid` на HEAD падает: код A3 под SQLDelight API 2.0,
в `shared/build.gradle.kts` версии 2.4.1 (`SqlSchema<T>` generic, нет `SqlDriver.transaction`).
Эскалировано оператору → A3. До фикса `:clients:android:*` не собирается; тесты зоны
будут перепрогнаны сразу после.

## Интеграционный аудит (2026-11-26, после всех дневных инкрементов)

Проверены взаимодействия: durable storage (SqliteStorageRepository через шов
StorageFactory) × outbox/SF × standby × уведомления × голос × звонки.

| ID | Severity | Находка | Статус |
|---|---|---|---|
| A4-INT-01 | INFO | `DurableOutboxStorage` больше не используется в prod (шов ведёт на durable напрямую); остаётся как fallback/в тестах, hazard дублирования задокументирован и покрыт тестом | CLOSED (проверено grep: в main только сам класс и комментарии) |
| A4-INT-02 | HIGH (класс «silently does nothing») | каждый notification/standby/SF путь имеет тест, доказывающий что он fires: `NotificationPathsTest` 4/4, `IncomingNotificationTest` 2/2, `CallStandbyGuardTest` 6/6, SF-resume тесты | CLOSED |
| A4-INT-03 | INFO | сквозной сценарий на НАСТОЯЩЕМ durable-репозитории: офлайн→SF→ack→уведомление→reopen (история/sent/журнал/голосовое на месте), звонок пинит standby+уведомляет, модерация на себя уведомляет | CLOSED, `ZoneIntegrationTest` 1/1 |
| A4-EXT-01 | BLOCKER (вне зоны) | HEAD `19e9dfd`: `:shared:compileReleaseKotlinAndroid` падает — `RoomEngine.kt:43` when без ветки `EPOCH_KEYS`; блокирует `testReleaseUnitTest` и свежий `assembleRelease` | OPEN → shared (A3/A5) |

Прогон: `:clients:android:testDebugUnitTest --rerun-tasks` — **283 теста, 0 падений**.

## Финальный интеграционный аудит (2026-11-26, HEAD `7749223` + фикс ниже)

Матрица «все дневные фичи × durable storage»: `ZoneFinalAuditTest` 1/1 на настоящем
SqliteStorageRepository через шов — e2e-маркеры (room joined, deliver/outbox),
уведомления (входящее, звонок, доставка после офлайна), SF (seal/push/ack), эпохи
(view из shared, переживают reopen), история/sent после reopen — все вместе fires.

| ID | Severity | Находка | Статус |
|---|---|---|---|
| A4-FIN-01 | LOW | `SfClientCoordinator.heldLen()` не имел вызовов в main (диагностика «молчащая») | CLOSED: выводится в лог `core started` (sf held blobs) |
| A4-FIN-02 | INFO | durable × уведомления × SF × эпохи × e2e-маркеры × reopen — матрица зелёная | CLOSED, `ZoneFinalAuditTest` |
| A4-EXT-01 | BLOCKER (вне зоны, из прошлого аудита) | `:shared:compileReleaseKotlinAndroid` падает на `RoomEngine.kt:43` (нет ветки `EPOCH_KEYS`) | OPEN → shared (A3/A5) |

Прогон: `:clients:android:testDebugUnitTest --rerun-tasks` — **297 тестов, 0 падений**.

## Финальный аудит #2 (2026-11-27, HEAD `93314f6` + фикс ниже)

| ID | Severity | Находка | Статус |
|---|---|---|---|
| A4-FIN2-01 | MEDIUM (класс «silently does nothing») | шов `MediaChunkStoreFactory` и `MediaTransferPolicy` после приземления не вызывались из main — «заготовленные» пути молчали | CLOSED: шов подключён в `VoiceMessageStorage`, `transferStatusLabel` — в `MediaTransfersPanel`, `decideTransferOutcome` — в log восстановления после смерти процесса в `coreStart` |
| A4-FIN2-02 | INFO | интеграция: durable × медиа-шов × политика × уведомления × эпохи × standby — все пути имеют тест fires/не-fires | CLOSED, 305/0 |

Прогон: `:clients:android:testDebugUnitTest --rerun-tasks` — **305 тестов, 0 падений**.

## Re-verify против текущего HEAD (2026-11-27, HEAD `b7033eb`)

| Шаг | Статус |
|---|---|
| Host suite (все proof сегодня: SF, standby, уведомления, эпохи, медиа, файлы, сигналинг, e2e-readiness) | PASS, 312/0 |
| Signed+minified release: сборка + apksigner (v2, 1 signer) + dex (uniffi/JNA/peer) + badging | PASS |
| Device dry run: assembleDebug + SKIP обоих сценариев + install/launch signed release на bob36 (identity, core started, процесс жив) | PASS после ремонта |
| РЕГРЕССИЯ: stale release .so (нет экспортов A1) → UnsatisfiedLinkError | CLOSED: пересборка prepareReleaseJniLibs, повторная проверка на эмуляторе зелёная |

## Readiness statement (HEAD `92215a8`, 2026-11-27)

Полный statement — `READINESS.md` в зоне. Кратко: host-proven 315/0 (все фичи с
тестами-citations), device-proven: signed+minified release на эмуляторе bob36
(install/launch/identity/core started/БД). Не доказано: device-gated e2e сценарии
(ждут стенд), GUI-прогон minified dex, file-backed v5 (ждёт владельца), pin (OPEN→A3),
хранение release-ключей (владелец). Внешний блокер: локальный gradle не форсит
перегенерацию биндингов (правка в shared/build.gradle.kts).

## Текущее состояние (HEAD `98b9237`, 2026-11-27)

- Host suite: 315/0 зелёные.
- Device: signed+minified release на bob36 (install/launch/identity/core/БД); device-gated
  сценарии dialog-apps + room-moderation — **2/2 полных прогона с чистого эмулятора PASS**
  через `clients/android/scripts/device-run.sh` (`068fdb7`, `d552dec`).
- Регрессия stale release .so после роста экспортов A1 — найдена на устройстве, закрыта
  пересборкой `prepareReleaseJniLibs` (`7829ac1`); binding freshness guard — `4cca537`.
- Не доказано на устройстве: GUI-скриншоты minified dex (зона A5), живое железо (владелец).
  OPEN вне зоны: pin в модерации (A3), file-backed v5 (владелец), порядок gen-bindings
  в локальном gradle (shared/build.gradle.kts).

## Финальная верификация против текущего HEAD (`1e98d90`, 2026-11-27)

| Шаг | Статус |
|---|---|
| Host suite debug + release variants | PASS, 317/0 на обеих |
| Release runbook (`scripts/release.sh`, throwaway key) | PASS: APK+AAB подписаны, apksigner v2 DN совпал, dex uniffi=3923/jna=2911/peer ок |
| Device run (`scripts/device-run.sh`, fresh emulator) | PASS: dialog-apps OK + room-moderation OK |
| Binding freshness guard | PASS (`BindingsFreshnessTest` в suite) |
| Регрессия: desktop dist пустой → preflight FAIL (громко, как задумано); починено fallback в своём скрипте + dist заполнен задачей A5 | CLOSED |

## Device-proof запечатанного хранилища (2026-11-28, ZENO 1 + SM-S936B, HEAD 392a543f)

| ID | Severity | Находка | Статус | Доказательство |
|---|---|---|---|---|
| A4-DEV-01 | HIGH | Sealed-файл перезаписывается только в lock()/create: после РЕБУТА устройства при unlocked теряется pending-запись outbox (гейт «survives reboot» не выполняется) | **OPEN → shared (A3)**, фикс вне зоны: checkpoint/seal в StorageRepository | ZENO 1: md5 sealed-файла не менялся при записи; после reboot outbox=[] (было pending), текст сообщения остался в envelopes; DECISIONS п.188–189 |
| A4-DEV-02 | MEDIUM | device-gated e2e-сценарии не знают о PIN-гейте и будут висеть на экране разблокировки | **OPEN → A7/A8 (вне зоны)**: tests/e2e/dialog-apps, room-moderation, scripts/ci/device-gated.sh, clients/android/scripts/device-run.sh | grep: нет PIN/uiautomator в сценариях; на устройстве после force-stop стартует экран «Разблокировка», ядро не стартует до unlock; DECISIONS п.193 |
| A4-DEV-03 | MEDIUM | 11 хост-тестов зоны падали от незакоммиченного B1 (SfAddressBook) в shared — seal без X25519-адреса отклоняется | **CLOSED в зоне**: SfClientCoordinator пробрасывает SfAddressBook, тесты регистрируют адресата; 331/0 | DECISIONS п.192 |
| A4-DEV-04 | INFO | PIN-джорни, wrong-PIN («осталось попыток: 4»), wipe (image+sidecar стёрты) — на железе PASS | CLOSED | DECISIONS п.186–187, 190 |

## B1 клиентская половина Android (2026-11-29, ZENO 1 = 192.168.1.76)

| ID | Severity | Находка | Статус | Доказательство |
|---|---|---|---|---|
| A4-B1-01 | HIGH | SF-путь клиента адресовал ed25519 author keys в recipient_key — ядро отклоняет (CryptoIdentityMismatch) | **CLOSED в зоне**: адресаты резолвятся через SfAddressBook в общем SfClientFlow; self-пара из core_x25519_public/core_author_key при coreStart; hook registerRoomMemberAddress для участников | host 336/0; на .76 logcat «своя пара зарегистрирована (x25519 100b4a70…)»; DECISIONS п.194 |
| A4-B1-02 | HIGH | отказ seal был невидим — статус оставался «ждёт» | **CLOSED в зоне**: отказ для всех адресатов → MessageDelivery.Failed «нельзя доставить», никогда не «доставлено» | тесты unregisteredMemberRefusesSealLoudlyAndDeliveryShowsCannotDeliver, sealEntryReportsLoudRefusalForUnregisteredRecipient; DECISIONS п.195 |
| A4-B1-03 | MEDIUM | WANT уходил на PeerConnected до поднятия DM-сессии и тихо терялся | **CLOSED в зоне**: перезапрос блобов на dm-established + хост-тест | wantSentBeforeDmEstablishedIsRepeatedOnSessionReady; DECISIONS п.196 |
| A4-B1-04 | MEDIUM | полный цикл seal→hold→open на устройстве .76 не доведён до сообщения в логе комнаты (harness-держатель обрывался между шагами) | **OPEN (честный остаток)**: все клиентские части доказаны на .76, финальный open — нет; цикл доказан на хосте (336/0) и в ядре (f6_sf_b1_b2_remedies) | DECISIONS п.198 |
| A4-B1-05 | MEDIUM | нет in-band обмена X25519 пиров — registerRoomMemberAddress не вызывается из прод-пути | **OPEN → shared/A3**: нужен peer key exchange | DECISIONS п.199 |
| A4-B1-06 | MEDIUM | клиентский маркер X25519 печатал только 8 hex — полный адрес в logcat отсутствовал, positive-путь A7 e2e заблокирован (harness не мог запечатать блоб для адреса устройства) | **CLOSED в зоне**: единый маркер `SF_X25519_MARKER event=<register|seal> author=<64hex> x25519=<64hex>` при регистрации и при seal; только публичные ключи | хост-тест fullX25519MarkerEmittedOnRegisterAndSealPaths; зона 337/0; jniLibs обоих ABI уже экспортируют core_x25519_public; DECISIONS п.201–204 |

## A9 — находки аудита клиентов, специфичные для Android (2026-11-30)

| ID | Severity | Находка | Статус | Доказательство |
|---|---|---|---|---|
| F5 | MINOR (латент) | Голосовое/вложение с нечитаемым содержимым → `finalHashHex=null`, кодек домена подставляет 32 нулевых байта вместо отказа | **CLOSED** в зоне: `ui/MediaRefSendPolicy.kt` + отказ в `sendVoiceMessage`/`sendAttachment`/`sendAttachmentBytes`; хеш байтов считается от отправляемого содержимого, расхождение с заявленным — отказ | `F5MediaHashRefusalTest` 9/9 |
| F10 | MINOR | Ошибка ядра на Android — обычный текст без ошибко-тона (ErrorState только у Desktop) | **CLOSED** в зоне: типизированный `ui/CoreStatusView.kt`, FAILED рисуется `StatusText(isError=true)` (роль error + «!») | `CoreStatusViewTest` 4/4 |
| F12 | MINOR | Причина отказа формата PIN неполная («короче 4 цифр» без «только цифры») | **CLOSED** в зоне: исчерпывающая `pinFormatRefusal` в `ui/PinScreen.kt`, обе проверки называются всегда | `PinFormatReasonTest` 8/8 |
| F14 | MINOR | QR-pairing только на Android и он заглушка, выглядящая работающим сценарием | **CLOSED как «честно недоступно»**: реализация сопряжения требует крипто-API ядра (решение владельца) — экран называет «недоступно», имитации превью нет, действие названо сохранением контакта локально | `PairingScreenTest` 8/8 (+3 новых) |
| F15 | MINOR | Падение старта ядра в FGS только в логе — уведомление врёт «сервис жив» | **CLOSED** в зоне: причина в уведомлении выживания + состояние приложения (`SpiderCoreRuntime.coreFailure`) → домашний экран ошибко-тоном | `CoreStartFailureNoticeTest` 3/3 |

Прогон зоны после правок: `:clients:android:testDebugUnitTest` — **451 тест, 0 падений**.
Остаток вне зоны: само сопряжение C2 (крипто-API ядра) и экспорт seed на Android —
эскалация оператору; медиа-чанки по проводу (§Ф5 F4) — вне зоны Android.
