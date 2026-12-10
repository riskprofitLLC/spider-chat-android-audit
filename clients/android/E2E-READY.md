# Device-gated сценарии: готовность клиента A4 и one-command запуск

Аудит `tests/e2e/dialog-apps/run.sh` и `tests/e2e/room-moderation/run.sh` (зона A7,
не редактировалась): что им нужно от клиента Android и где это обеспечено.

## Что требуется от клиента и где это в зоне

| Требование сценария | Где обеспечено | Доказательство (host dry-run) |
|---|---|---|
| debug-APK по `clients/android/build/outputs/apk/debug/*.apk` | `./gradlew :clients:android:assembleDebug` | сборка зелёная, `android-debug.apk` на месте |
| launchable `spider.chat.android/.MainActivity` | манифест | `E2eReadinessTest.manifestProvidesScenarioSurface` |
| extras `BOOTSTRAP_ADDR`, `RELAY_ADDRS`, `DESKTOP_PEER_KEY`, `AUTO_SEND_TEXT`, `ROOM_ID_HEX`, `MODERATION_ACTION`, `OPEN_ROOM_ID` (debug-only, F-15 guard) | `MainActivity.kt` константы `EXTRA_*` | `standbyExtrasMatchScenarioContracts` — строки совпадают с run.sh; разбор списка релеев — `RelayReachabilityTest.relayAddrsFromExtraSplitsOnSeparators` |
| permissions: INTERNET, FGS (+connectedDevice/dataSync), BOOT_COMPLETED, POST_NOTIFICATIONS | манифест | тот же тест манифеста |
| receivers: boot/watchdog/standby/stop | манифест | тот же тест |
| logcat-маркеры: `deliver: … outbox=`, `room joined <hex>`, `moderation sent/applied type=0xNN target=`, `peer connected:`, `announce ok`, `peer lookup desktop:` | `RoomController` | `controllerEmitsScenarioMarkers` (синхронные маркеры через захват logDebug) + `asyncMarkersPresentInControllerSource` (циклы) |

Host dry-run: `E2eReadinessTest` 4/4 зелёные в общем прогоне (296/0).

## One-command последовательность при подключённом устройстве

```bash
# 1. Собрать debug-APK и desktop-бинарник (сценарий ждёт оба артефакта)
./gradlew :clients:android:assembleDebug
# desktop: см. clients/desktop (A5), dist/0.1.0/spider-chat/bin/spider-chat

# 2. Поднять стенд устройств (эмулятор + bootstrap/relay) и прогнать сценарий
SPIDER_E2E_DEVICES=1 tests/e2e/dialog-apps/run.sh
SPIDER_E2E_DEVICES=1 tests/e2e/room-moderation/run.sh
```

Без `SPIDER_E2E_DEVICES=1` сценарии печатают `SKIP` (CI не падает). При включённом
флаге и недоступном стенде — честный `FAIL`. AVD по умолчанию `bob36`
(`SPIDER_AVD`), эмулятор на порту `5594` (`SPIDER_EMU_PORT`).

## Что сценарию менять НЕ надо (проверено, не трогаю tests/**)

Оба run.sh уже используют корректные extras/маркеры клиента — изменений в tests/**
не требуется. Если понадобится: список будет здесь.

## Выполненный dry run (2026-11-26, HEAD `742f6b2`)

- `:clients:android:testDebugUnitTest` — 297/0, `E2eReadinessTest` 4/4 (extras vs run.sh,
  манифест, синхронные маркеры через захват logDebug, async-маркеры в исходнике).
- `:clients:android:assembleDebug` — зелёная, `android-debug.apk` на glob сценария.
- `bash tests/e2e/dialog-apps/run.sh` без флага → `[dialog-apps] SKIP|…`, RC=0.
- `bash tests/e2e/room-moderation/run.sh` без флага → `[room-moderation] SKIP|…`, RC=0.

## Блокеры до реального прогона (per scenario, всё вне clients/android/** за исключением отсутствия эмулятора)

| Сценарий | Блокер | Чья зона |
|---|---|---|
| dialog-apps | нет эмулятора `emulator-5594` (подключён только сетевой девайс 192.168.1.76:37177); AVD `bob36` есть как `bob36a7` — возможно, потребуется `SPIDER_AVD=bob36a7` | стенд/оператор (A7/A8) |
| dialog-apps | стенд bootstrap/relay (`tools/netinfra/scripts/stand-run.sh` есть) и desktop-бинарник (есть) должны подняться до `am start` | A5/A6/A7 |
| room-moderation | то же + `ROOM_ID_HEX`/`MODERATION_ACTION` приходят извне (env сценария) | A7 |
| оба | клиентская сторона НЕ блокирует: APK, extras, permissions, receivers, маркеры — все проверены dry-run | — |

Изменений в tests/** не требуется — список пуст.

## ONE-COMMAND device run (доказано 2026-11-27, HEAD `92215a8`)

```bash
clients/android/scripts/device-run.sh            # полный прогон
clients/android/scripts/device-run.sh --dry-run  # preflight + план без устройства
```

Скрипт (зона A4): preflight с громким ранним FAIL (нет adb/java/AVD/стенда/desktop-бинарника —
каждый с внятным сообщением), сборка debug-APK если нет, подъём эмулятора `SPIDER_AVD:SPIDER_EMU_PORT`
(default bob36:5594) если не поднят, wait boot, `adb uninstall` старого пакета (signed release
несовместим по подписи с debug), затем `SPIDER_E2E_DEVICES=1` прогон `dialog-apps` и
`room-moderation` по очереди.

Evidence полного прогона (эмулятор bob36:5594, стенд A6 поднят скриптом):
`[dialog-apps] OK (реальный диалог Android ↔ desktop)` и
`[room-moderation] OK (оба клиента отправили и применили операцию mute)` → `ВСЕ СЦЕНАРИИ PASS`.
Dry run без устройства: preflight OK + план; неверный AVD → `FAIL|AVD 'nonexistent' не найден…`, exit 1.

Изменений в tests/** не потребовалось.

## Повторяемость: два полных прогона с чистого эмулятора (2026-11-27)

Оба — `clients/android/scripts/device-run.sh` после `adb emu kill` (эмулятор стартовал заново):

| Run | dialog-apps | room-moderation | Итог |
|---|---|---|---|
| #1 (fresh bob36:5594) | OK (реальный диалог Android ↔ desktop) | OK (mute отправлен и применён обоими) | ВСЕ СЦЕНАРИИ PASS, exit 0 |
| #2 (fresh bob36:5594) | OK (реальный диалог Android ↔ desktop) | OK (mute отправлен и применён обоими) | ВСЕ СЦЕНАРИИ PASS, exit 0 |

Недетерминизма не обнаружено: оба сценария зелёные в обоих прогонах, флейков/ретраев в логах нет.

## Живое железо (real device): подготовка и что доказано

Статус на 2026-11-27: сетевой девайс `192.168.1.76` был подключён в начале сессии
(`adb devices` → `192.168.1.76:37177 device`), при повторном probe перешёл на порт 45807,
затем отключился — **ни один read-only probe не выполнился, покрытие = 0**. Эмулятор bob36
остаётся единственной device-платформой с доказательствами (2/2 прогона, см. выше).

### Чеклист перед «запустить на телефоне» (все шаги — команды владельца/оператора)

1. USB debugging + developer options на устройстве (иначе adb его не видит).
2. `adb -s <serial> install -r <debug.apk>` (или release из runbook); при смене подписи —
   сначала `adb uninstall spider.chat.android` (скрипт device-run.sh уже делает это для эмулятора).
3. FGS-выживание на реальном железе требует исключения из батарейной оптимизации:
   `adb -s <serial> shell dumpsys deviceidle whitelist +spider.chat.android`
   (без него фоновый старт FGS на API 31+ отклоняется — см. SwarmWatchdog).
4. Разрешения приложения: `adb -s <serial> shell pm grant spider.chat.android android.permission.POST_NOTIFICATIONS`
   (уведомления), RECORD_AUDIO — по запросу при записи голоса.
5. Сценарии сейчас жёстко ждут `emulator-$SPIDER_EMU_PORT` — **нужна правка в tests/e2e
   (вне зоны A4, прошу оператора): принимать `SPIDER_SERIAL` для реального устройства**.
   Список для оператора: dialog-apps/run.sh и room-moderation/run.sh, SERIAL="${SPIDER_SERIAL:-emulator-$SPIDER_EMU_PORT}".

### Что может доказать только живое железо (эмулятор не заменяет)

- Выживание FGS под реальным давлением ОС (doze-окна, убийство процесса системой,
  перезапуск по watchdog) — на эмуляторе ОС не давит так же; гейт Ф6 «Android выживает
  под давлением ОС».
- Реальные сетевые условия (мобильная сеть, смена точек доступа, relay-fallback в поле).
- Батарейная экономия в standby-режимах в реальном времени (на эмуляторе doze не настоящий).
- Камера/QR-сканер (blind-pairing) — нужна физическая камера.
