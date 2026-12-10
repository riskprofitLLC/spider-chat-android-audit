# A4 (clients/android) — readiness statement на HEAD `98b9237`

Дата: 2026-11-27. Каждое утверждение ниже cite'ит evidence (коммит или тест).
«Host» = JVM host-тесты (`:clients:android:testDebugUnitTest`, 315/0 зелёные на этом HEAD).
«Device» = реальный эмулятор bob36. Ничего не заявлено без evidence.

## Доказано на host (JVM), 315/0

- SF store-forward: seal/push/request/open/next_sf_blob, дренаж на реконнекте, статус «ждёт» — `SfClientCoordinatorTest` 5/5, `SfDeliveryStatusTest` 3/3 (коммит `ce6eb08`).
- SF resume после kill процесса/ребута, outbox без дублей — `SfResumeAfterKillTest` 3/3 (`8e23852`).
- Durable storage (SqliteStorageRepository через шов StorageFactory): история переживает kill/ребут, миграция v1→v3 без потерь, реальный файл БД — `RealDatabasePersistenceTest` 4/4, `StorageSeamTest` 3/3, `DurableRepositorySwitchTest` 2/2 (`82c1c34`, `5823eb6`).
- Standby-режимы ACTIVE/REDUCED_POLL/IDLE + доставка после часа офлайна в каждом — `StandbyPolicyTest` 5/5, `StandbyDeliveryProofTest` 3/3 (`6e11374`, `1f57532`).
- FGS во время звонка (пин standby, входящий в IDLE, возврат после конца) — `CallStandbyGuardTest` 6/6 (`1a5119e`).
- Уведомления ×4 путей (сообщение/звонок/доставка после офлайна/модерация на себя), каждый fires/не fires — `NotificationPathsTest` 4/4, `IncomingNotificationTest` 2/2 (`44e793d`, `14db756`).
- Голосовые: прерывания записи, resume позиции, отправка через outbox/SF — `VoiceRobustnessTest` 8/8 (`26e47e9`).
- CallScreen паритет с shared моделью — `CallScreenParityTest` 7/7 (`23dfa29`); эпохи из GroupEpochState + core-векторы — `GroupEpochViewTest` 4/4, `GroupEpochFlowTest` 5/5 (`271e326`, `feb77f6`).
- Аудио-устройства звонка — `AudioDevicesTest` 4/4, `CallAudioSelectionTest` 5/5 (`972f1ae`).
- Медиа робастность + шов file-backed — `MediaTransferRobustnessTest` 3/3, `MediaChunkStoreTest` 5/5 (`07e312e`).
- Файловый слой ядра (F-z55) + call-сигналинг через uniffi — `FileTransferDriverTest` 4/4, `CoreCallSignallingTest` 3/3 (`a99df2a`, `7f2a0ec`).
- E2E-готовность (extras/манифест/маркеры) — `E2eReadinessTest` 4/4 (`7749223`); stale-bindings громкий отказ — `BindingsFreshnessTest` 3/3 (`4cca537`).
- Интеграционные аудиты — `ZoneIntegrationTest`, `ZoneFinalAuditTest` (`aaf8295`, `e10962f`).

## Доказано на реальном устройстве (эмулятор bob36)

- Signed+minified release APK: install, launch, identity создан (`identity: авторский ключ ядра …`), core started, durable БД открыта, процесс жив — прогон на эмуляторе 2026-11-27, apksigner v2 + cert throwaway (`c0b01f0`, re-verify `7829ac1`). Release-only дефекты по пути закрыты: proguardFiles/JNA peer, schema.version=1, stale release .so (регрессия после роста экспортов A1 — найдена на устройстве, закрыта пересборкой `prepareReleaseJniLibs`, `7829ac1`).
- Device-gated сценарии **прогнаны дважды с чистого эмулятора** через one-command `clients/android/scripts/device-run.sh`: оба раза `dialog-apps OK` + `room-moderation OK` → PASS (`068fdb7`, `d552dec`; таблица в E2E-READY.md).
- Binding freshness: биндинги перегенерированы против текущего ядра, stale-bindings отказ громкий и actionable (`gen-bindings.sh` в сообщении) — `BindingsFreshnessTest` 3/3 (`4cca537`).

## Не доказано (и почему)

- Прогон minified dex в полном UI-сценарии на устройстве со скриншотами (GUI-прогон — зона A5/оператор); device run покрывает install/launch/диалог/модерацию, но не UI-скриншоты.
- Живое железо (не эмулятор) — только по команде владельца.
- file-backed медиа v5 — дизайн A3, ждёт решения владельца (C6.3); шов готов (`MediaChunkStore`).
- pin в модерации — нет в shared ModerationAction (OPEN → A3).
- Хранение release-ключей — решение владельца (механизм готов, `RELEASE.md`).

## Внешние блокеры (не зона A4)

- Локальный `./gradlew` не форсит перегенерацию биндингов (в CI форсится в scripts/ci.sh:274); нужна правка в `shared/build.gradle.kts` (preflight/dependsOn на gen-bindings).
