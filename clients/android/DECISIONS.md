# clients/android — решения по скелету модуля (A4, чанк 1: разведка)

## Факты окружения (проверено)
- SDK platforms: android-24, 34, 35, 36; build-tools: 34.0.0, 35.0.0, 36.0.0.
- JDK 17 (OpenJDK 17.0.20) — предел для AGP 8.x; AGP 9.x не берём.
- Gradle wrapper корня: 8.14.7 (есть в ~/.gradle/wrapper/dists).
- В кеше Gradle: AGP 8.10.0 / 8.11.0 / 8.13.2, Kotlin Gradle Plugin 2.4.21,
  compose-bom 2025.06.01; сеть до mavenCentral и dl.google.com есть.

## Решения
1. Модуль `clients/android` — обычный Android application (AGP), не KMP:
   `com.android.application` + `org.jetbrains.kotlin.android` + compose plugin.
   Общий код живёт в `shared/` (commonMain), клиент только платформенный слой.
2. AGP **8.13.2** — последняя версия с compileSdk 36 и поддержкой Gradle ≥8.13,
   уже в локальном кеше; работает на JDK 17.
3. Kotlin **2.4.21** — как в корневом build.gradle.kts; compose-compiler —
   плагин `org.jetbrains.kotlin.plugin.compose` той же версии (в кеше только
   2.3.x — первый билд дотянет из сети).
4. compileSdk/targetSdk **36** (platform установлен), minSdk **26** (Oreo):
   каналы уведомлений и базовый FGS без флагов версий; дешевле по тестам A7.
5 Compose BOM **2026.09.00** (последняя стабильная); material3 + activity-compose;
   при offline-сборке откат на закешированную 2025.06.01.
6 Структура: `src/main/kotlin/spider/chat/android/` (пакеты: ui, service,
   notify, pairing), ресурсы `res/`, манифест с разрешениями INTERNET/
   FOREGROUND_SERVICE + POST_NOTIFICATIONS.
7 Минимальный экран-заглушка: один `MainActivity` + `setContent { Text(...) }`
   в теме приложения — сборка и запуск проверяются до любого UI Фазы 3.
8 Зависимость на общий домен: `implementation(project(":shared"))`. ВАЖНО:
   android-таргет в shared пока выключен (A3 упёрся в конфликт AGP+KMP в одном
   plugins-блоке) — зависимость подключается после включения таргета A3;
   до тех пор заглушка собирается без :shared.
9 Корневые gradle/settings не трогаем: settings.gradle.kts уже включает
   `:clients:android` (сделал A8) — модуль подхватится сам.
## Чанк 2 — фактическая схема сборки (проверено assembleDebug)

10. Плагины в модуле — **без версий**: корневой build.gradle.kts (A8) объявляет
    `com.android.application`, `kotlin multiplatform` (тянет KGP) и
    `org.jetbrains.kotlin.plugin.compose` с `apply false`. Запрос KGP с версией
    из модуля падает («already on the classpath with an unknown version»), а без
    версии Gradle берёт его из scope корня — это работает только пока AGP тоже
    объявлен в корне, иначе KGP не видит классы AGP и сборка падает с
    `NoClassDefFoundError com/android/build/gradle/BaseExtension`.
11. Compose BOM **не новее 2026.06.01**: BOM 2026.09.00 тянет compose 1.12.x, который требует AGP >= 9.1.0 (у нас AGP 8.13.2 при Gradle-wrapper 8.14.7 — апгрейд AGP невозможен без правки корня).
12. kotlinOptions { jvmTarget = String } в Kotlin 2.4.21 — ошибка компиляции скрипта; целевой байткод выставляем через kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }.
13. Репозитории модулем не объявляются: корневой settings.gradle.kts даёт единый
    список через `dependencyResolutionManagement` (PREFER_SETTINGS).
14. `android.useAndroidX=true` задаётся в корневом gradle.properties (A8) —
    без него падает `checkDebugAarMetadata`.
15. Зависимости shared: у A3 junit5 объявлены в jvmMain, поэтому тестовые jar'ы
    попадают в android-рантайм и ломают mergeDebugJavaResource дубликами
    META-INF/* — исключаем их в графе проекта + packaging excludes.
16. Пока clients/desktop не собирается (A5), сборку модуля проверяем командой
    `./gradlew :clients:android:assembleDebug --configure-on-demand`.

## Чанк 3 — фоновое выживание swarm (Фаза 3, инфраструктура)

17. `SwarmKeepAliveService` — foreground-service под uid приложения (модель
    virtual-phone), тип `connectedDevice` (p2p-связь с пирами) объявлен в
    манифесте; `startForeground(id, notif, type)` под Q-guard, на minSdk 26 —
    старая перегрузка.
18. Остановка из уведомления идёт через `SwarmStopReceiver` (broadcast →
    stopService), а не через `PendingIntent.getForegroundService`: старт FGS
    из фона ограничен с API 31, а стоп — нет.
19. Каналы: `spider.messages` (IMPORTANCE_HIGH, входящие) и `spider.service`
    (IMPORTANCE_LOW, ongoing). POST_NOTIFICATIONS запрашивается в рантайме на
    API 33+; каналы создаются на каждом старте сервиса (createNotificationChannel
    идемпотентен).
20. Скелет: сервис пока только держит foreground-уведомление — точка входа для
    swarm-цикла spider-core появится вместе с android-таргетом shared.

## Чанк 4 — приём share-интентов (Фаза 3)

21. ACTION_SEND text/plain принимает MainActivity: фильтр в манифесте +
    `launchMode="singleTop"`, чтобы повторный share при живой активности шёл
    через onNewIntent, а не создавал второй экземпляр.
22. Обработка в onCreate и onNewIntent общей `handleShare()`: берём
    EXTRA_TEXT (обязателен) и EXTRA_SUBJECT (опционален); чужой type игнорируем.
23. Показ — карточка «Получено для отправки в комнату» с темой и текстом;
    реальная отправка ждёт домена shared/ (android-таргета у A3).

## Чанк 5 — камера и QR для blind-pairing (Фаза 3)

24. CameraX в кэше зависимостей отсутствует (проверено `~/.gradle/caches/modules-2`),
    поэтому превью сканера — визуальная заглушка (Box+Surface), а не реальный
    Viewfinder; декодирование QR добавим вместе с библиотекой.
25. CAMERA в манифесте + uses-feature camera/autofocus с required="false"
    (приложение должно работать на устройствах без камеры); рантайм-запрос —
    при открытии экрана pairing, отказ разрешения экран не ломает.
26. «Показать свой ключ» показывает StubIdentity.PUBLIC_KEY_HEX — демо-строку
    заглушки; настоящий публичный ключ primary-устройства придёт из
    spider-crypto/shared после android-таргета.
27. Экран pairing переключает содержимое MainActivity через состояние pairingOpen
    (отдельный Composable PairingScreen в пакете pairing).

## Чанк 6 — выживание под давлением ОС (Фаза 3)

28. Watchdog — AlarmManager setInexactRepeating (RTC_WAKEUP, 15 мин), а не
    WorkManager: в скелете ноль новых зависимостей; в кэше есть work-runtime
    2.10.0, но миграцию сделаем при реальной необходимости (жёсткие окна/ограничения).
    В doze inexact-алармы откладываются до окон обслуживания — допустимо.
29. START_STICKY + watchdog закрывают разные случаи: sticky — рестарт после
    убийства процесса ОС, watchdog — страховка, если sticky не сработал или
    сервис остановлен извне. Признак жизни — @Volatile isRunning в сервисе;
    после убийства процесса флаг в новом процессе снова false.
30. Перезапуск из фона на API 31+ разрешён только при исключении из батарейной
    оптимизации, поэтому чанк включает ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
    (разрешение REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) с fallback на общий экран
    ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS; отказ пользователя не ломает UI —
    статус показывается текстом.
31. Watchdog привязан к жизненному циклу сервиса: schedule в onCreate,
    cancel в onDestroy — рассинхрона состояний не возникает.
32. «Режимы ожидания» показаны информационно: PowerManager.isDeviceIdleMode и
    isPowerSaveMode, обновляются при старте и после возврата из настроек.
33. Политика Google Play ограничивает использование REQUEST_IGNORE_BATTERY_
    OPTIMIZATIONS; для P2P-мессенджера с фоновым выживанием это оправданный
    случай (как у virtual-phone), фиксируем явно.

## Чанк 7 — экран диалога комнаты (Фаза 3)

34. Диалог читает лог через StorageRepository (commonMain, jvm-вариант shared):
    envelopesOfRoom(roomIdHex) → список; payload скелета — открытый текст UTF-8.
35. Отправка = сборка Envelope (version 0x01, type MESSAGE 0x01), seq = lastSeqOf+1,
    prev_hash: нули для первой записи автора (C1), далее SHA-256 предыдущего raw;
    round-trip проверкой EnvelopeCodec.parse до записи; затем appendEnvelope в лог и
    enqueueOutbox в outbox. Настоящая отправка — с интеграцией транспорта.
36. Авторский ключ и подпись — демо: AUTHOR_KEY_HEX = "22"×32, подпись нулевая
    (parse без verifier её не проверяет). Замена на идентичность spider-crypto/shared.
37. Экран RoomDialogScreen в пакете ui; переключение из MainActivity состоянием roomOpen;
    репозиторий — lazy-синглтон активности (InMemoryStorageRepository + open()).
38. Карточка share-текста теперь ведёт в «Комнату»: отправка из диалога реально
    складывает конверт в outbox.

## Чанк 8 — экран списка комнат (Фаза 3)

39. Список строится из StorageRepository: rooms() + envelopesOfRoom() — имя из
    metaJson (org.json, fallback «Комната <id8>»), последнее сообщение по
    timestampMs, счётчик непрочитанных.
40. Непрочитанные — клиентский учёт: RoomReadState в SharedPreferences хранит
    последний просмотренный seq по комнате (в storage-schema v1 таблицы чтения
    нет); счётчик = записи с seq > lastSeen (приближение: seq пер-автор).
    Открытие диалога помечает комнату прочитанной до maxSeqOfRoom.
41. Навигация: main → «Комнаты» (RoomListScreen) → тап по карточке открывает
    RoomDialogScreen конкретной комнаты; RoomOutbox.send/loadMessages получили
    параметр roomIdHex.
42. Демо-наполнение при пустом хранилище: три комнаты с именами в metaJson и одно
    входящее сообщение от другого автора в «Рабочей» — чтобы показать последнее
    сообщение и непрочитанные до появления реальных комнат из домена.

## Чанк 9 — интеграция TransportRepository(Fake) с UI (Фаза 3)

43. RoomController — единая точка входа UI к ядру (C5): хранилище + транспорт.
    Экраны (RoomListScreen, RoomDialogScreen) больше не видят StorageRepository,
    только контроллер; RoomOutbox.kt удалён, его логика переехала в контроллер.
44. Отправка из диалога: конверт → appendEnvelope + enqueueOutbox → openChannel
    (handle кэшируется по roomIdHex) → transport.sendEnvelope(channel, raw).
    Статус доставки отображается строкой: «доставлено, outbox #N» либо
    «не доставлено: <причина>» (ошибка кодеком/лога/канала/транспорта).
45. Транспорт по умолчанию — FakeTransportRepository из commonMain; реальная
    реализация поверх uniffi bindings подставится в конструктор контроллера без
    правок экранов. Поток events() (DeliveryAckReceived и пр.) пока не
    коллектится: статус берём из результата sendEnvelope — при реальном
    транспорте сюда добавят сбор событий.
46. Демо-константы комнаты/автора переехали в RoomController (DEMO_ROOM_ID_HEX,
    AUTHOR_KEY_HEX); const с repeat() невозможен — литералы по 32 байта.

## Чанк 10 — экран участников комнаты (Фаза 3)

47. Экран построен на мок-данных типов commonMain: RoomState/MemberInfo/RoomRole/
    LogRef (RoomState.kt у A3, на момент чанка незакоммичен). Apply-движок
    room-state-spec в shared ещё не реализован — поэтому состав участников и роли
    моковые, а не результат apply лога.
48. Системные сообщения — клиентская модель SystemMessage из членства мока
    («Устройство XXXX присоединился»); в домене такой модели пока нет.
49. Модерация (Закрепить/Заглушить/Удалить) — заглушки: показывают пояснение, что
    реальные действия будут записями лога (роли 0x06, правки/удаления) после
    появления apply-движка. Никаких изменений состояния не делают.
50. Вход: кнопка «Участники» в шапке диалога; экран MembersScreen в пакете ui,
    навигация через membersRoom в MainActivity.

## Чанк 11 — операции модерации как реальные конверты (Фаза 3)

51. Назначение роли и удаление — запись 0x06 role: RoomOpsCodec.encodeRole(RoleOp),
    конверт уходит в outbox и канал через RoomController.sendModerationEnvelope.
    Удаление = RoleOp(target, BANNED) — штатный способ исключения в модели комнаты.
52. Mute и pin — записи 0x07 room_meta: RoomOpsCodec.encodeRoomMeta(RoomMetaOp),
    флаг кладём в avatarRef ("mute:<key>" / "pin:<key>"). Это КОНВЕНЦИЯ КЛИЕНТА до
    спеки room-state-spec §6 — вынесено на ratify оператору (в C3 выделенной
    операции для mute/pin нет).
53. Список участников отражает состояние RoomState (типы commonMain): мок членства
    до apply-движка A3 плюс оптимистичное локальное обновление роли после успешной
    отправки конверта; состояние живёт в MainActivity (roomStates) на время сессии.
54. RoomController.sendModerationEnvelope — общая сборка конверта произвольного
    типа C3 с готовой полезной нагрузкой: round-trip проверка кодеком, лог, outbox,
    канал транспорта; статус доставки отображается на экране действий.
55 Сложение Map через "+" требует ExperimentalStdlibApi — используем явное
    копирование карты (toMutableMap + put).

## Чанк 12 — системные сообщения и индикация непрочитанных (Фаза 3)

56. SystemEvents.kt: системные события комнаты из RoomState — JOIN из членства
    (joinedAtMs/joinedBy) и ROLE из effectiveRoles; LEAVE в apply-модели не
    сохраняется (участник удаляется из членства), появятся с apply-движком.
    Подписи — systemEventCaption, в таймлайне диалога отдельным типом записей
    (маленький шрифт, вторичный цвет, маркер «•»).
57. Таймлайн диалога — buildTimeline: сообщения и системные события в одном
    порядке по timestampMs; ключи элементов "m:<seq>" / "s:<kind>:<key>".
58. Непрочитанные переведены с seq на отметку времени просмотра (RoomReadState,
    prefs "ts:<room>"): она покрывает и сообщения, и системные события, у которых
    нет seq. В счётчик берём сообщения + JOIN/LEAVE (роли — строки состояния,
    не активность), совпадения времени склеиваем множеством.
59. Метки времени мок-членства привязаны к фиксированной базе MOCK_BASE_MS:
    отметки чтения в prefs живут дольше процесса, поэтому now() давал бы вечные
    непрочитанные после перезапуска.
60. MembersScreen использует те же systemEventsOf/systemEventCaption вместо
    собственной модели SystemMessage/mockSystemMessages — одна модель на клиент.

## Чанк 13 — индикация соединения и транспорта в UI (Фаза 3)

61. ConnectionStatus.kt: rememberConnectionSnapshot собирает CoreEvent в снимок —
    PeerConnected/Disconnected держат карту пиров (peerKey -> viaRelay),
    ChannelStateChanged даёт метку канала по roomId. ОДИН коллектор на всё UI
    (в MainActivity): поток events() холодный, второй сборщик перехватывал бы
    часть событий.
62. Отображение: в диалоге — строка «пиры: N (relay M) • канал: <state>»; в списке
    комнат — сводка пиров сверху и метка канала в каждой строке. До событий:
    «поиск пиров» и «канал: закрыт».
63. FakeTransportRepository по умолчанию не эмитит Peer* (только DeliveryAck на
    отправке), поэтому живая индикация появится с реальным транспортом; логика
    отображения событий уже работает.

## Чанк 14 — онбординг личности (Фаза 3)

64. Экран OnboardingScreen: создание (кнопка генерирует заглушку из 24 фиксированных
    слов) и восстановление (ввод фразы, проверка ровно 24 слова по C2; словарная
    проверка — за uniffi). Явное предупреждение в UI: фраза и ключ — заглушка,
    не из spider-crypto.
65. Настоящая часть — запись IdentityRecord(identityIdHex, seedPhrase, createdAtMs)
    в StorageRepository через RoomController.saveIdentity/identities (C2).
66. Публичный ключ primary для обмена — демо-hex от SHA-256 фразы (стабильный,
    но не Ed25519 из spider-crypto); замена на реальный ключ устройства при
    появлении uniffi bindings крейта (identity.rs уже умеет from_mnemonic/primary).
67. Идентификатор личности — первые 32 байта SHA-256 фразы; так же заглушка.

## Чанк 15 — экран настроек сети (Фаза 3)

68. Поля bootstrap/relay/listen повторяют форму CoreConfig (C5 v2, api.rs ядра):
    списки адресов редактируются текстом «по одному на строку», хранятся в
    SharedPreferences (network_settings). До uniffi bindings это клиентская копия
    конфига — при появлении API её отдаём в core_start.
69. Личность в настройках — из StorageRepository: id и демо-ключ primary
    (stubPrimaryPublicKeyHex), та же заглушка, что в онбординге.
70. Версия приложения читается из PackageManager, а не BuildConfig: включать
    buildConfig в gradle модуля не требуется.

## Чанк 16 — онбординг личности, уточнение (Фаза 3)

71. Экран онбординга (чранк 14) покрывает требование чанка: создание seed-фразы
    (24 слова) и восстановление с проверкой «ровно 24 слова» (C2), честная
    пометка-заглушка («крипто-API ядра подключается следующим шагом, uniffi
    bindings»), показ pubkey primary (демо-hex от SHA-256 фразы).
72. Добавлен счётчик «слов: N / 24» при вводе — видно, когда восстановление
    становится доступным; кнопка сохранения активна только при 24 словах.
73. Настоящая часть прежняя: запись IdentityRecord в StorageRepository (C2);
    генерация фразы и вывод ключа заменятся на вызовы spider-crypto через uniffi.

## Чанк 17 — blind-pairing: QR своего ключа и сопряжение (Фаза 3)

74. Экран сопряжения переехал из пакета pairing в ui и расширен: QR своего
    публичного ключа (zxing core 3.5.3 из кэша — рендер BitMatrix на Canvas,
    javase-модуль не нужен), поле ключа доверенного устройства с валидацией
    «64 hex = 32 байта» (C2), подтверждение сопряжения через AlertDialog.
75. Подтверждение сохраняет ContactRecord в StorageRepository (настоящая часть)
    и показывает предупреждение: проверка ключа и обмен материалом сопряжения
    подключатся с крипто-API ядра. Реальная спарка — заглушка.
76. Свой pubkey: из IdentityRecord через stubPrimaryPublicKeyHex (демо-hex),
    fallback — StubIdentity.PUBLIC_KEY_HEX; замена на реальный ключ primary —
    с uniffi bindings spider-crypto.
77. Старый файл pairing/PairingScreen.kt удалён (дубль экрана в двух пакетах
    ломал разрешение вызова в MainActivity).

## Чанк 18 — авторский ключ из API ядра (F-07 аудита, 2026-11-17)

78. Ядро перезаписывает `author_key` исходящего конверта публичным ключом своей
    личности (`sign_envelope_bytes`, spider-crypto/src/envelope.rs) и подписывает
    его. Демо-константа `AUTHOR_KEY_HEX = "22"x32` больше не является автором на
    проводе: с ней локальная запись и эхо ядра имели разные (author_key, seq) —
    своё сообщение попадало в хранилище дважды, состояния клиентов расходились (C4).
79. Клиент спрашивает эффективный авторский ключ у ядра через `identity_create`
    (`CoreIdentity.create`, uniffi API C5 v2) ДО `core_start`: keypair транспорта
    берётся из созданной личности (`keypair_from_identity`), после старта ключ не
    сменить. Без идентичности (тесты, среда без .so) автор остаётся демо-ключом.
80. Ключ прокинут в RoomController инъекцией (`identityProvider`) — тесты гоняют
    ветку без нативной библиотеки. Используется для постройки конверта, цепи
    seq/prev_hash локального лога, показа «своих» сообщений и payload join (0x04).
81. Эхо своего конверта из ядра (тот же автор и seq, другие байты — подпись ядра)
    не дописывается вторым экземпляром: пишется строка лога «своё эхо … дубль не
    пишем». Чужие конверты по-прежнему дописываются.
82. Ограничение зоны A4: seed-фраза не сохраняется между запусками — личность
    создаётся заново при каждом старте (как и эфемерный ключ ядра ранее).
    Восстановление по 24 словам владельца — отдельная задача (C2), требует
    хранения фразы и вызова `identity_restore`.

## Чанк 19 — swarm живёт вне Activity (F-17 аудита, гейт Ф6)

83. Находка F-17: `SwarmKeepAliveService` поднимал только foreground-уведомление,
    единственной точкой старта ядра был `MainActivity`, watchdog проверял флаг
    сервиса, BOOT_COMPLETED отсутствовал — после убийства процесса или перезагрузки
    связь не возвращалась, пока пользователь не откроет приложение.
84. Введён `SpiderCoreRuntime` (`data/SpiderCoreRuntime.kt`): стек ядра процесса
    (хранилище + шлюз + транспорт + RoomController) и единственная разрешённая точка
    старта — `startWith(context)`. Идемпотентность через флаг `coreStarted`: второй
    вызов (Activity и сервис одновременно) не получает отказ «уже запущено».
85. Точки старта ядра: `SwarmKeepAliveService.onStartCommand` (FGS),
    `SwarmWatchdog.onTick` (перезапуск в живом процессе), `MainActivity`
    (прежний путь гейта Ф3 — логи `bootstrap_addrs=` и `coreStart result=` сохранены).
86. Watchdog различает живуючесть сервиса и ядра (`watchdogAction`, чистая функция +
    4 теста): сервис мёртв → старт FGS; сервис жив, ядро мертво → перезапуск swarm.
87. Добавлен `SwarmBootReceiver` на BOOT_COMPLETED/QUICKBOOT_POWERON и разрешение
    RECEIVE_BOOT_COMPLETED — после перезагрузки FGS поднимается сам.
88. Конфиг ядра читается из `NetworkSettingsStore.loadOrDefault()` (внешний XML,
    prefs, затем детерминированный bootstrap стенда) — один и тот же конфиг для
    Activity и сервиса; ключ desktop из настроек задаётся только если он не пуст,
    иначе остаётся ключ стенда.
89. Останов: `stopSwarm()` гасит и ядро (`SpiderCoreRuntime.stop()`), но стек
    сохраняется — экраны держат ссылки на контроллер и могут поднять swarm заново.
90. Проверка зоны: assembleDebug зелёный, :clients:android:test 52 теста зелёные,
    APK цел (`unzip -t`). Сквозной замер гейта Ф6/F3 — за A8.

## Чанк 20 — таймаут ожидания DM-сессии перед автоотправкой (замер гейта Ф3)

91. Замер прогона 15:01 (evidence-20261117-150138): автоотправка ждала 15 с,
    DM-сессия установилась на ~22 с от старта — первый конверт ушёл без сессии,
    получил NoRoute 0x0101, seq=0 сгорел впустую, доставку добил дренаж outbox
    через ~10 с. Desktop сообщение получил (шаг 7 OK), но в логе отправки
    появляется лишний промах.
92. `AUTO_SEND_WAIT_MS` поднят до 30 с: типичная установка сессии попадает в окно,
    первый конверт уходит уже с сессией; при полном отсутствии сессии отправка
    всё равно происходит и остаётся в пределах окна приёма гейта (60 с).

## Чанк 21 — guarding стендовых extras и демо-автор (F-15, F-07 остаток)

93. F-15 MAJOR: MainActivity экспортирована (LAUNCHER + ACTION_SEND) и принимала
     стендовые extras BOOTSTRAP_ADDR / DESKTOP_PEER_KEY / AUTO_SEND_TEXT /
     OPEN_ROOM_ID без проверки вызывающего — чужое приложение могло увести swarm
     на свой bootstrap или форсировать отправку текста от имени пользователя.
94. Guarding по `BuildConfig.DEBUG` (`standExtrasAllowed()`): стенд (gate, отладка)
     работает как прежде, в release настройки берутся из NetworkSettingsStore.
     Переопределение demo-комнаты тоже только в debug; сама демо-комната по
     умолчанию остаётся всегда. В build.gradle.kts включён `buildConfig = true`.
95. Чистая функция `standExtraAllowed(debugBuild, extraPresent)` + 3 теста:
     release отвергает extra любого вида, отсутствующий extra игнорируется всегда.
96. Остаток F-07: литерал фиктивного автора убран из кода — `DEMO_AUTHOR_KEY_HEX`
     генерируется как `"22".repeat(32)` и применяется только когда идентичность
     ядра недоступна (хостовые тесты). На проводе автор — ключ личности ядра.

## Чанк 22 — фикс падения swarm-путей (аудит F-28, регрессия коммита 466cf56)

97. F-28 BLOCKER: три красных прогона гейта Ф3 (21:02/21:54/23:04) — Android-клиент
    падает на старте. Причина №1: `SwarmKeepAliveService` поднимал FGS с типом
    `connectedDevice`, а на targetSDK 36 система требует ещё одну из разрешающих
    permission'ов (BT/NFC/USB/сеть) — `SecurityException` в `onStartCommand` ронял
    процесс (logcat гейта: «Unable to start service … requires permissions»).
98. Лечение №1: цепь типов с откатом (`ForegroundStartPolicy`): connectedDevice →
    dataSync (у dataSync предпосылок нет) → уведомление без типа; каждая неудачная
    попытка логируется, процесс не падает. Манифест объявляет
    `connectedDevice|dataSync` + permission FOREGROUND_SERVICE_DATA_SYNC.
    Замер на эмуляторе: «FGS тип 16 отклонён (SecurityException), откат»,
    `dumpsys`: `types=0x00000001` (dataSync), уведомление живо.
99. Причина №2 (найдена тестом же): холодный старт процесса из сервиса/boot-receiver
    падал с `UnsatisfiedLinkError: /target/debug/libspider_core.so` — свойство
    `spider.core.lib=spider_core` выставлялось только в `MainActivity.onCreate`.
    Лечение: `SpiderChatApplication` + идемпотентный `NativeCoreLib.ensureLibraryName()`
    — свойство выставлено при любом входе в процесс.
100. Boot/watchdog-пути доведены до Best-effort восстановления: система на API 36 может
     молча или исключением отклонить фоновый старт FGS («startForegroundService() not
     allowed») — тогда ядро поднимается напрямую (`SpiderCoreRuntime.startWith`,
     идемпотентно) и планируется watchdog, иначе после перезагрузки связи не было бы
     до открытия приложения. Замер холодного пуска: «boot core start: Success».
101. Тесты зоны (+7): ForegroundStartPolicyTest (цепь типов + guarding манифеста),
     NativeCoreLibTest (свойство при отсутствии/при явном значении + регистрация
     Application в манифесте). Итого 62 теста, 0 падений.

## Чанк 23 — продакшен-верификатор подписи на приёме (остаток F-25)

102. Правка A3 (`RoomReceivePath`/`RealTransportRepository` сделали параметр
     `verifier` обязательным) сломала сборку зоны: `SpiderCoreRuntime` и тесты
     конструировали транспорт без верификатора. Остаток F-25 («в продакшене
     verifier не передаётся») таким образом стал обязательным к закрытию.
103. `Ed25519Verifier` (clients/android/data): чистый Ed25519 на BigInteger +
     SHA-512 из java.security — без провайдера JCA «EdDSA», которого на Android
     младше API 33 нет (minSdk 26). Уравнение группы [S]B == R + [k]A,
     k = SHA512(R || A || M); константы кривой и базовой точки проверены
     эталонными векторами ядра (`crypto-ed25519-verify-01/-bad-01`) до
     переноса в код.
104. Передан в `RealTransportRepository(gateway, verifier = Ed25519Verifier)` в
     единственной точке constructions стека (`SpiderCoreRuntime.createStack`) —
     приёмный путь домена теперь проверяет подпись автора сам (C1), не полагаясь
     только на ядро.
105. Тесты зоны (+4): эталонные векторы репозитория (валидная проходит,
     подделанная отвергается), сверка с JDK EdDSA на 8 случайных ключах с
     фальсификацией сообщения и подписи, отказ по неверным размерам.
106. Замер производительности на хосте: ~29 мс на конверт (аффинные координаты с
     инверсией на сложение). Для чат-трафика приемлемо; при массовой докачке
     лога оптимизация — переход на расширенные координаты без инверсии на шаг.
107. Тесты RoomController получили разрешающий верификатор: их синтетические
     конверты не несут настоящей подписи, проверка приёма покрыта отдельным
     классом тестов верификатора.

## Чанк 24 — UI модерации на реальные операции C3 v2.1 (0x11–0x13)

108. Запрос A3 (`operator/inbox/A4-moderation-domain.md`): экран модерации кодировал
     mute/pin флагом в room_meta 0x07 («конвенция клиента до спеки») — состояние
     комнаты не менялось, конвенция не ратифицирована.
109. Заменено на кодек домена: `ModerationActions.Mute/Kick/Ban` ->
     `RoomOpsCodec.encodeMute/encodeKick/encodeBan` + коды типов
     `EnvelopeType.MUTE(0x11)/KICK(0x12)/BAN(0x13)`. Кнопки: «Мют 10м»,
     «Снять мут» (durationMs=0 — движок удаляет запись мута), «Кик», «Бан»
     (untilMs=null — бессрочно). Pin убран: операции pin в C3 нет, room_meta 0x07
     остаётся для name/avatar.
110. Состояние комнаты после операции не фабрикуется в UI: новый колбэк
     `onInvalidateState` сбрасывает кэш RoomState в MainActivity, и `stateFor`
     пересчитывает его через `RoomEngine.compute()` из записей хранилища —
     muted/banned приходят из движка с настоящими LogRef.
111. Тесты +4 (`ModerationActionsTest`): round-trip кодек для каждой операции,
     проверка кодов типа на проводе, семантика unmute и бессрочного бана.
escalation:
- Живая навигация до экрана модерации на эмуляторе не отработана: в демо-комнате
  нет участников (members пуст) — MembersScreen нечего показывать. Логика экрана
  покрыта юнит-тестами, компиляция Compose зелёная.

## Чанк 25 — восстановление личности по seed-фразе (C2)

112. Пробел C2: личность создавалась заново каждый запуск (`identityCreate(null)`),
     авторский ключ менялся между запусками, фраза нигде не хранилась — экран
     онбординга был заглушкой (SHA-256 «демо-ключи», фиксированный список слов).
113. `SeedVault` (data): seed-фраза под шифром AndroidKeystore (AES/GCM, ключ не
     покидает keystore); в SharedPreferences только ciphertext+IV. Новых зависимостей
     нет — платформенный javax.crypto + java.security.
114. `IdentityBootstrap` (data): чистое решение старта личности — валидная фраза в
     хранилище -> `identity_restore`, иначе создание новой. Валидация общим кодом
     домена `Mnemonic.violation` (F-27): 24 слова, словарь BIP-39, контрольная сумма.
115. `CoreIdentity.restore(seedWords)` — uniffi `identityRestore`, симметрично create();
     поставщик авторского ключа в `SpiderCoreRuntime` выбирает restore/create по
     хранилищу ДО core_start (keypair транспорта после старта не меняется).
116. Экран личности переписан на реальный поток: ввод фразы -> валидация с причиной
     отказа -> сохранение в vault -> немедленная проверка ядром (`identity_restore`)
     -> статус с настоящим ключом primary (`controller.authorKeyHex`, F-07). Заглушки
     `stubSeedPhrase/stubPrimaryPublicKeyHex/stubIdentityIdHex/StubIdentity` удалены;
     PairingScreen и SettingsScreen показывают настоящий ключ вместо демо-SHA-256.
117. Тесты +5 (`IdentityBootstrapTest`): решения по векторным кейсам ядра (валидная
     фраза -> restore; битая контрольная сумма и короткая фраза -> новая личность),
     разбор слов с лишними пробелами. Итого 75 тестов, 0 падений.
118. Замер на эмуляторе: ввод векторной фразы -> «фраза валидна» -> «фраза сохранена;
     личность применится при следующем старте ядра (ключ: f3fa978b…)»; после
     force-stop + restart лог отдаёт тот же авторский ключ f3fa978b… — личность
     восстановлена из vault, а не создана заново. FATAL=0.

Остаток C2 (эскалация): генерация новой фразы на клиенте невозможна — ядро не
возвращает сгенерированные слова (`IdentityHandle` несёт только pubkey), а список
BIP-39 в shared приватный. Нужен либо экспорт слов из `identity_create`
(зона A1/A2 + инкремент C5), либо `Mnemonic.generate()` в общем коде (зона A3).
До этого цикл «создать -> показать -> сохранить» на Android не замкнут: клиент
умеет восстанавливать введённую фразу.

## Чанк 26 — модерация на общий код домена (F-32, зона A3)

119. A3 вынес связку «операция -> код типа + payload» в общий код домена
     (`spider.chat.domain.ModerationAction` + `moderationEnvelope`, коммит A3
     `021e285`): копия зоны A4 (`ui/ModerationActions.kt`) удалена, экран и тесты
     ссылаются на общую точку — расхождение кодов между клиентами больше не возможно.

## Чанк 27 — вложение уходит payload по кодеку (F-31)

120. Аудит F-31 MAJOR: `sendAttachment` клала в конверт 0x08 сырые байты имени
     файла — структуру `media_id|transfer_id|имя|mime|размер|чанки|финальный хеш`
     не собирал никто, продакшен-декодера вызова не было, гейт Ф5 непроходим на
     уровне конверта. Тест зоны фиксировал неверный формат как ожидаемый.
121. Payload собирается через `RoomOpsCodec.encodeMediaRef(MediaRefOp(...))`:
     media_id — детерминированный SHA-256 от комнаты/имени/размера (32 байта),
     transferId — "att-" + префикс media_id, mime — по расширению, totalChunks=0 и
     finalHash=null до подключения медиа-слоя (chunk'и §3 storage-schema).
122. Подпись вложения в диалоге и списке комнат берётся из декодированного
     MediaRefOp («имя (N байт)»), а не из сырых байт payload — иначе UI показал бы
     бинарный мусор.
123. Тест зоны усилен: round-trip payload через `decodeMediaRef` (имя, mime, размер,
     длина media_id, префикс transferId) + подпись в диалоге. Итого 75 тестов.

## Чанк 28 — модерация применяется к самому клиенту (остаток Ф4)

124. Аудит/А8 (гейт Ф4): набор операций Android полон (join/leave/role/mute/kick/ban),
     но состояние `muted`/`banned` не применялось к самому клиенту — молчащий или
     забаненный автор продолжал отправлять. Состояние вычислял только RoomEngine.
125. `moderationBlockReason(state, authorKeyHex, nowMs)` — чистая функция отказа:
     бан до истечения срока (`untilMs = null` — бессрочно) и неистёкший мут блокируют
     автора с человекочитаемой причиной; истёкшие ограничения отправку не трогают.
126. Проверка вставлена в `send` и `sendAttachment` точки `RoomController`: состояние
     берётся из `RoomEngine.compute()` по записям комнаты, отказ выдаётся до
     `submitEnvelope` — конверт нарушителя в лог не попадает вовсе.
127. Тесты +6: мут блокирует / истёкший мут не блокирует / бан блокирует с причиной /
     истёкший бан не блокирует / чистая комната не блокирует / контроллер отказывает
     в отправке и вложении без записи в лог. Итого 81 тест, 0 падений.

128. Аудит F-39: Android молча отбрасывал события ядра `MediaTransferProgress` и
     `CallSessionStateChanged` (ветка `else -> Unit`), тогда как desktop их маппит
     и логирует — при подключении медиа/звонков Android потерял бы их бесследно.
     Оба события теперь логируются в формате desktop («media progress: …»,
     «call state: …»); UI-слои подключатся к этим строкам позже.
129. Параллельно найден и устранён дефект зоны, найденный новым тестом: коллектор
     событий крутился в занятом цикле против фейкового шлюза (`next()` отдаёт null
     мгновенно, не блокируясь) и навсегда занимал поток `Dispatchers.Default` —
     при росте числа тестов зоны корутины чувствительных ко времени тестов
     голодали. Добавлена пауза `EVENT_POLL_IDLE_MS = 50` на пустой выдаче: настоящее
     ядро всё равно ждёт внутри `next(100)`, фейк — отдаёт поток другим.
130. C2 закрыт полностью: экран личности умеет генерировать новую фразу общим
     кодом домена (`Mnemonic.generate()`, A3) — цикл «создать → показать →
     сохранить» замыкается на клиенте без дубля словаря BIP-39 и без экспорта
     слов из ядра. Генерация — только по нажатию, фраза попадает в поле ввода
     для сохранения пользователем.
131. Тесты: `mediaAndCallEventsAreLogged` (события медиа/звонка не теряются),
     `IdentityOnboardingTest.generatedPhrasePassesScreenValidation` (сгенерированная
     фраза проходит валидацию экрана и содержит 24 слова).

132. Аудит F-21: release-вариант вез debug-profile `libspider_core.so` (~14 МБ) из
     `src/main/jniLibs` — этот артефакт кладёт туда гейт phase3-gate для отладки,
     и он попадал во все варианты сборки. Release для x86_64-linux-android (~8 МБ
     до strip, ~5,5 МБ после) никакой задачей клиента не собирался.
133. Добавлены задачи зоны: `buildNativeCoreRelease` (cargo build --release с
     линкером из NDK, версия как у гейта) и `prepareReleaseJniLibs`
     (копирование + `llvm-strip --strip-unneeded` в `build/generated/releaseJniLibs`,
     динамические символы uniffi сохраняются). Каталог подключен как jniLibs
     варианта release; `mergeReleaseJniLibFolders` зависит от подготовки —
     устаревшая или отладочная .so в релиз не уедет. Debug-вариант не изменён:
     гейт по-прежнему кладёт свою .so в main/jniLibs.
134. Попутно устранён латентный дефект release (проверено: воспроизводится на HEAD
     без правок зоны): модуль приложения компилировал `shared/generated/uniffi`
     вторым разом через свой srcDir, те же классы приходят из зависимости
     `project(":shared")` — `mergeDexRelease` падал «Type uniffi.spider_core.*
     defined multiple times». Дублирующий srcDir удалён; комментарий в сборке,
     утверждавший, что shared не отдает consumable AAR, был устаревшим.
135. signingConfig для release по-прежнему не настроен — ключи подписи владельца
     не предоставлены (аудит F-21 фиксирует это отдельным остатком). APK
     собирается как android-release-unsigned.apk.

136. Замер release-варианта на эмуляторе (bob36, порт 5592): assembleRelease зелёный,
     APK несёт `lib/x86_64/libspider_core.so` 5 527 048 байт (release-profile после
     strip). Подпись для проверки — отладочным ключом во временной копии вне
     репозитория (`apksigner sign --ks ~/.android/debug.keystore`), установка и
     запуск успешны: процесс жив 15+ с, FATAL EXCEPTION = 0, «coreStart result=Success».
     Debug-вариант на том же эмуляторе: pid жив 15+ с, FATAL = 0 — поведение
     вариантов не разошлось.

137. Остаток F-15 закрыт: guarding стендовых extra проверяется юнит-тестом
     `MainActivityStandExtrasTest` через параметр `debugBuild` чистой функции
     `standExtraAllowed(debugBuild, extraPresent)` — признак сборки инъектируется
     аргументом, а не читается из BuildConfig внутри теста (строка аудита
     «юнит-теста guarding нет» устарела: тест добавлен вместе с самой правкой a556915).
138. Перепроверка после правок F-21 (дублирующий srcDir удалён):
     assembleDebug зелёный, 83 теста 0 падений; на эмуляторе bob36/5592 процесс
     жив 15+ с, FATAL=0, coreStart Success.

139. Аудит F-S43 MAJOR: клиент считал prev_hash следующей записи как
     `sha256(rawBytes)` предыдущей — сырые байты ВКЛЮЧАЯ signature. Спека §4
     (`shared/docs/envelope-wire-spec.md:62,67`, она же в spider-crypto/docs и
     C1) единодушна: SHA-256 канонической сериализации полей 1–9 БЕЗ signature.
     Связность цепочки не проверяет никто (ядро enforce'ит только инвариант
     первой записи), поэтому дефект был скрыт — но конформантный валидатор лога
     обязан отвергать такие записи, а будущий core-enforce сделает расхождение
     ломающим.
140. Правка зоны: `submitEnvelope` берёт prev_hash из общего `EnvelopeChain`
     (A3, commonMain): первая запись — нули, далее `prevHashOf(previousRaw)`.
     Локальная копия формулы и её приватный `sha256` удалены. Потерянная или
     неразбираемая предыдущая запись теперь даёт `SendStatus.Failed` с причиной
     вместо NRE на `!!`.
141. Регресс-гард: `prevHashFollowsSpecCanonicalBytesWithoutSignature` — вторая
     запись автора получает хеш канонических байт первой без signature и НЕ
     получает хеш сырых байт со signature; первая запись — нули.

142. F-z81, закрепление ключа манифеста: публичный PEM лежит в
    `src/main/assets/manifest.pub` (key_id `spider-netinfra-2026` — канон штатной
    процедуры `bin/sign-manifest keygen` из tools/netinfra/README.md), приватная
    половина вне репозитория. Проверка ECDSA P-256/SHA-256 по канонической форме
    байт в байт как CanonicalJSON зоны A6; кэш последнего ПРОВЕРЕННОГО списка в
    prefs (офлайн-старт Ф6), непроверенный документ в кэш не пишется, кэш
    перепроверяется на каждое чтение.
    УТОЧНЕНО решением 151: ключ в assets заменён на канонический ключ раздачи
    (key_id `bootstrap`), F-z98 закрыт.
143. Приоритет источников адресов: настройки пользователя → инфраструктурный XML
    (`/data/local/tmp/network_settings.xml`, канал администратора через adb) →
    проверенный подписанный список → непроверенный стенд. На desktop порядок
    обратный (проверенный список вытесняет строки окружения, отказ вместо
    фолбэка). Расхождение намеренное и зафиксировано: XML — локальный канал
    администратора устройства, его переопределение ожидаемо; ветка XML остаётся
    без проверенного списка (замечание 3 аудита к F-z81).
144. F-z97, строгость поля pubkey: позиция Android — pubkey узла обязателен
    непустым И связан с peer ID адреса (F-z100). Пустой или непарсящийся pubkey
    означает узел, который нечем аутентифицировать: подпись манифеста
    аутентифицирует источник списка, а не отдельную запись. Desktop допускает
    пустой pubkey — расхождение контракта поля зафиксировано здесь с
    обоснованием; единая обязательность в схеме/спеке — владельцы A6/A2/A8.
145. Регресс-гарды позиции pubkey: `emptyPubkeyRejected`,
    `missingPubkeyFieldRejected` — разбор документа отсекает узел без pubkey
    независимо от формы (поле отсутствует либо пусто).

146. Расследование серии `room-moderation` android join=0 (NIGHTLY-8/9/10, доборы)
    закрыто измерением, а не догадкой. Три причины разного веса:
    1) **Главная (харнеc, зона A8):** дефолт `tests/e2e/room-moderation/run.sh`
       `ROOM_ID_HEX` был «11»×16 = 16 байт при контракте C1 room_id = 32 байта.
       Клиент честно бракует вход («room_id must be 32 bytes, got 16») —
       детерминированный отказ, повторять нечего. Диагностика упиралась в
       «маркеров приложения нет», поэтому атрибуция уходила в «клиентский
       дефект зоны A4/A5». Починено A8 (`d879038`, дефолт 64 hex); в зоне
       добавлен быстрый отказ с явной причиной (`c895199`, e2eRoomHexValid).
    2) **Инфраструктура:** `/home/pi/bin/qemu-watchdog.sh` (cron */10) убивает
       все эмуляторы кроме самого свежего — под параллельными прогонами агентов
       снимал чужие сценарии на ходу (journalctl «killed qemu … age=489s»
       посреди замера). Вопрос сторожу вынесен оператору.
    3) **Харнеc, опечатка:** строка 251 run.sh использует `D_APPLIED` без `$`
       («command not found») — переменная не выставляется, вердикт FAIL даже при
       симметричной по сути сессии.
147. Перезамер после починки дефолта (свой эмулятор bob36a7/5582 как единственный
    qemu, живой стенд A6): сценарий проходит по существу за 31 c —
    android join/sent/applied = 1/1/1 («room joined», «moderation sent
    type=0x11 target=<desktop>», «moderation applied type=0x11 target=<desktop>»),
    desktop симметрично sent/applied по ключу Android. Клиентская часть зоны A4
    подтверждена end-to-end двумя настоящими клиентами.
148. Остаток замера не в зоне A4: desktop объявляет в комнате демонстрационный
    авторский ключ «22»×32 вместо восстановленной личности (`cc51f22a…`,
    печатается как «identity key») — остаток F-07 на стороне A5; из-за него
    операции модерации адресуются фиктивному участнику.

149. Первопартийный перезамер room-moderation после закрытия линии (свой эмулятор
    bob36a7/5591 как единственный локальный, HEAD с поворотом конфига `6ec4d1b`):
    android join=1 sent=1 applied=0; desktop join=1 sent=0 applied=1; pairwise=1;
    время 180 c. Сторона зоны A4 отработала полностью: extras применены, комната
    открыта, JOIN-конверт отправлен, `dm-established` получен, операция mute
    ушла (`moderation sent type=0x11`) и применена desktop'ом.
    applied=0 на android — следствие, а не дефект: применять было нечего, т.к.
    desktop свою операцию не отправил (sent=0). В дампе desktop циклически
    переподключается к пиру (`PeerDisconnected` → `peer connected` трижды за
    прогон) и не доходит до originate — остаток зоны A5 (десктоп-originate и
    стабильность соединения), а не клиента Android.
150. Вывод по линии Ф4 в целом: гейт зелёный на замере A8 (`78fa51d`, RC=0, все
    критерии = 1); собственный замер подтверждает android-половину при любом
    исходе десктоп-originate. Клиентские изменения зоны за сессию (поворот
    конфига `6ec4d1b`, каденция анонса `cc0c88e`, маркеры причины `ad5e628`,
    быстрый отказ комнаты `c895199`, краш диалога `3a9678c`) образуют закрытый
    набор; новых диспатчей по зоне нет.

151. F-z98 закрыт решением оператора (коммит A6 `b817151`): канонический боевый
    ключ подписи манифеста — умолчание раздачи, key_id `bootstrap` при
    детерминированном seed стенда; смена умолчания не делается, потому что ломает
    уже закрепивших ключ клиентов. Со стороны Android:
    * `src/main/assets/manifest.pub` заменён на байты `/manifest.pub` живого стенда
      зоны A6 (сняты со стенда, сверены с контрактным этапом 49 на стабильность);
    * прежний ключ `spider-netinfra-2026` из документации `sign-manifest keygen`
      удалён — им клиент отвергал каждый настоящий манифест;
    * регресс-гард `pinnedAssetMatchesCanonicalStandKey` сверяет файл ассета с
      каноническим PEM на каждом прогоне хост-тестов зоны;
    * сквозной замер линии F-z81 (fetch → verify → connect по подписанному списку)
      на эмуляторе остаётся за окном устройств A7/A8 — харнесная часть.

## Самоаудит зоны A4 против плана (Ф7), 2026-11-26

152. Аудит прогнан по всем фазовым строкам зоны A4 (plan-variant2.md §3–§7).
    Проверено по коду: Ф3 — список чатов/диалог/отправка-приём (RoomListScreen,
    RoomDialogScreen, RoomController), FGS (SwarmKeepAliveService), share-интенты
    (ACTION_SEND в манифесте + handleShare в MainActivity); Ф4 — участники/роли
    (MembersScreen), модерация mute/kick/ban (ModerationScreen), системные
    сообщения (SystemEvents); Ф5 — экран звонка + выбор аудио-устройств + голосовые
    (CallScreen, CallAudioSelection, VoiceRecorder/VoicePlayer); Ф6 — watchdog,
    режимы ожидания, SF-resume после kill/ребута; Ф7 — minify+shrink+подпись.

153. НАХОДКА (HIGH, CLOSED): строка Ф3 «уведомления о входящих при работающем
    сервисе» — `Notifications.showIncoming` (notify/Notifications.kt) была мёртвой:
    ни одного вызова из кода зоны. Fix: `incomingNotifier` в RoomController
    (вызывается в applyReceivedEnvelope для MESSAGE от чужого автора, в т.ч. из
    SF-блобов; своё эхо не уведомляет), проводка в SpiderCoreRuntime →
    Notifications.showIncoming. Тест: IncomingNotificationTest (2/2) — уведомление
    на входящем из офлайна, нет уведомления на своё эхо.

154. НАХОДКА (MEDIUM, OPEN, зона shared/A3): строка Ф4 «модерация (pin/mute/remove)» —
    в общей модели `ModerationAction` (shared/.../ModerationAction.kt) нет операции
    pin, только Mute/Kick/Ban; Android UI (ModerationScreen) покрывает mute/kick/ban.
    Действие pin отсутствует на уровне домена — эскалировано A3 (shared), сам не чинил.

155. ПРОВЕРЕНО (INFO, CLOSED): строка Ф7 «релизная упаковка APK/AAB» —
    `assembleRelease` → android-release(-unsigned).apk, `bundleRelease` →
    android-release.aab; оба варианта используют signingConfig release при наличии
    keystore (свойства/env), иначе unsigned CI-путь. Минимизация: R8 minify +
    shrink resources, proguard-rules.pro держит uniffi/JNA.

156. Закрытие самоаудита Ф7 (продолжение п.152–155): все находки внутри зоны
    clients/android/** закрыты (153 — уведомления о входящих, проводка + тесты;
    155 — APK/AAB проверены сборкой). Единственная OPEN — п.154 (pin в модерации),
    она в shared/domain (зона A3), сюда не относится и не чинилась. Ранние OPEN
    зоны (F-15 guarding стендовых extras, п.93–96) уже закрыты ранее.

157. F-26: вывод DURABLE-STORAGE.md сохранён без изменений: обёртка
    DurableOutboxStorage поверх durable StorageRepository дублирует записи при
    рестарте (доказано тестом wrapperOverDurableDelegateDuplicatesOnRestart) —
    при переключении на durable-репозиторий обёртка снимается, флаг
    outboxPersistedByStorage предложен A3. Тест против интерфейса
    (DurableRepositorySwitchTest: kill/ребут на фейковом durable-репозитории)
    написан и будет зелёным после починки :shared androidMain (блокер у A3,
    SQLDelight 2.4.1 vs код под 2.0 — эскалировано оператором).

158. Публикация таблицы находок для release-вердикта: `AUDIT-FINDINGS.md` (зона A4).
    Статусы: A4-F3-NOTIFY CLOSED (44e793d, регресс IncomingNotificationTest),
    A4-F7-PACK CLOSED (e639dec, сборки APK/AAB), A4-F21-SIGN CLOSED как механизм
    (хранение ключей — решение владельца), A4-F4-PIN OPEN → shared/A3 (на HEAD
    ModerationAction без Pin — evidence в таблице). In-zone OPEN находок нет.

159. Аудит путей уведомлений (HIGH-класс «feature silently does nothing»): проверены
    все 4 пути, что должен показывать пользователь. Входящее сообщение — уже закрыт
    ранее (44e793d). Новые: входящий звонок (RINGING → уведомление, остальные
    состояния нет), доставка после офлайн-периода (ack по SF-записи → «доставлено»),
    модерация на себя (mute/kick/ban с target == автор → уведомление). Проводка:
    uiNotifier в RoomController (onCallSessionEvent, onDeliveryAck, applyReceivedEnvelope)
    + Notifications.showIncoming в SpiderCoreRuntime; pure-триггеры в
    ui/NotificationTriggers.kt. Регресс-тесты: NotificationPathsTest 4/4 — каждый путь
    fires по своему триггеру и не fires по чужим.

160. Финальный интеграционный аудит зоны (все дневные инкременты вместе): сквозной
    прогон на настоящем SqliteStorageRepository через шов — ZoneIntegrationTest 1/1
    (офлайн→SF-блоб→ack→уведомление→reopen: история, sent, SF-журнал, голосовое на
    месте; звонок пинит standby и уведомляет; модерация на себя уведомляет).
    DurableOutboxStorage в prod не используется (шов на durable напрямую). Каждый
    notification/standby/SF путь покрыт тестом «fires по триггеру». Реестр обновлён:
    AUDIT-FINDINGS.md, раздел «Интеграционный аудит». Внешний блокер: shared release
    compile (RoomEngine.kt:43, EPOCH_KEYS) — OPEN у A3/A5. 283/0.

161. Финальный интеграционный аудит зоны на HEAD: матрица ZoneFinalAuditTest 1/1 —
    на настоящем durable-репозитории все дневные фичи работают вместе (маркеры e2e,
    уведомления ×4, SF, эпохи, reopen без дублей). Найден и закрыт LOW: heldLen()
    не вызывался — теперь в логе старта ядра. Реестр: AUDIT-FINDINGS.md, раздел
    «Финальный интеграционный аудит». 297/0.

162. Аудит выживания после R8/minify (release-вариант), HEAD `af50cda`:
    - `:clients:android:testReleaseUnitTest` — 297/0 зелёные (unit-тесты на release-варианте;
      оговорка: они гоняют скомпилированные классы, а не minified dex — dex-проверка отдельно ниже).
    - `assembleRelease` зелёная; в dex после R8: uniffi/spider_core — 1257 refs (keep-rule работает),
      com/sun/jna — 1355 refs, app-классы переименованы но присутствуют (mapping.txt: 108 записей
      spider.chat.android); `aapt dump badging` — пакет и launchable-activity на месте.
    - Рефлексия в зоне только `X::class.java` для системных сервисов и Intent-компонентов
      (framework-контракты, AGP держит manifest-классы) — под R8 не ломается.
    - Сериализованное состояние — текстовые журналы (TSV) и DataOutputStream-манифесты голоса
      без имён классов; SharedPreferences — строковые ключи. Под R8 не ломается.
    - JNI/uniffi-граница: proguard-rules.pro держит uniffi.spider_core.** и com.sun.jna.** — в dex.
    - Триггеры уведомлений — прямые вызовы, переименование не влияет.
    - Не покрыто host-тестами: сам minified dex на устройстве (нужен эмулятор/device, вне зоны).

163. Signed+minified release end-to-end на эмуляторе (bob36:5594), 2026-11-27. Два
    настоящих release-only дефекта найдены и закрыты в зоне:
    (a) proguard-rules.pro не применялся — в release не был объявлен proguardFiles,
      R8 переименовал JNA Pointer.peer -> UnsatisfiedLinkError на устройстве; фикс:
      proguardFiles(getDefaultProguardFile(...), "proguard-rules.pro") + keepnames для JNA;
    (b) SQLiteOpenHelper «Version must be >= 1, was 0» — shared androidSqlDriver даёт
      schema.version=0; в своём шве StorageFactory драйвер строится с version=1 (миграции
      ведёт наш MigrationRunner); в shared — эскалировано A3.
    Также адаптирован под новый контракт shared: MediaChunkRecord.dataBytes стал
    nullable (A3 a369e7f) — VoiceMessageStorage обрабатывает null. apksigner: v2 true,
    cert = throwaway. На эмуляторе: install ok, identity создан (лог), core started, БД
    открыта, процесс жив. 297/0 host-тестов.

164. Робастность медиа + шов file-backed (Ф5/Ф6): чистая политика прерываний
    (ui/MediaTransferPolicy.kt — process death/network → resumable, low storage →
    отказ с цифрами если не хватает, permission revoked → чистый отказ); передача
    переживает смерть процесса (чанки в durable БД, MediaTransferRobustnessTest).
    Шов MediaChunkStore (data/MediaChunkStore.kt): inline (v4) и file-backed
    (файлы media/<id>/<chunk>.bin + path/size/sha256 в БД, tmp+rename, hash-проверка
    чтения, deleteMedia чистит файлы) — один контракт, MediaChunkStoreTest 5/5;
    переключение при v5 — одна строка в MediaChunkStoreFactory. 305/0.

165. Финальный аудит #2: найден MEDIUM dead-path — шов MediaChunkStore и policy
    после приземления не вызывались из main; подключены (VoiceMessageStorage через
    фабрику, transferStatusLabel в MediaTransfersPanel, decideTransferOutcome в
    coreStart при восстановлении передач после смерти процесса). Реестр обновлён
    (AUDIT-FINDINGS.md, «Финальный аудит #2»). 305/0.

166. F-z55: файловый слой ядра подключён — CoreFileGateway (uniffi fileSendChunk/
    fileTakeCompleted/fileWantChunks) + FileTransferDriver в зоне: чанки через ядро
    с цепочкой sha256, завершённые сборки через шов MediaChunkStore, докачка после
    смерти процесса — wantChunks ровно по недостающим (из core state записи).
    Прогресс — из записи хранилища, обновляемой событиями ядра. FileTransferDriverTest
    4/4 (complete/resume/прогресс/no-gateway no-op). 309/0.

167. F-z55 call-сигналинг: CoreCallGateway (callSignalEncode/Decode через uniffi)
    подключён — sendCallSignal кодирует payload ядром, приём декодит ядром
    (мусор → отказ, без кадра в UI и без события сессии); маппинг домен<->uniffi
    чистыми функциями. Также починено: onCallSessionEvent теперь обновляет
    _callSessions (раньше только event-цикл). CoreCallSignallingTest 3/3: round-trip
    маппинга, сессия offer→answer→ice→ACTIVE→ENDED с порядком кадров, мусор отклонён.
    312/0.

168. Re-verify всех proof зоны против текущего HEAD (b7033eb, после смены
    core-экспортов A1): host suite 312/0 зелёная; signed+minified release собран и
    проверен (apksigner v2, 1 signer; uniffi 3923 refs в dex; JNA Pointer.peer на
    месте; badging ок); device dry run: assembleDebug зелёный, оба e2e-сценария
    корректно SKIP; signed release на эмуляторе bob36 — install ok, identity создан,
    core started, процесс жив.
    РЕГРЕССИЯ найдена и закрыта: release .so в APK был устаревшим (без
    uniffi_..._call_envelope_build после инкремента A1) → UnsatisfiedLinkError на
    устройстве. Починено пересборкой через prepareReleaseJniLibs (задача зоны);
    после пересборки .so символ на месте, приложение стартует. Урок: при смене
    core-экспортов release-.so надо пересобирать той же задачей (debug-jniLibs
    пересобирает A8).

169. BLOCKER #24 на Android: биндинги перегенерированы против текущего ядра
    (scripts/gen-bindings.sh, 31 уникальная checksum-функция incl. file/call-экспорты
    F-z55), assembleDebug + host suite 315/0 зелёные. Громкий отказ при stale
    биндингах: createCoreGatewaySafely в SpiderCoreRuntime оборачивает checksum
    mismatch в IllegalStateException с командой `bash scripts/gen-bindings.sh`
    (тест BindingsFreshnessTest 3/3). Порядок сборки: в CI gen-bindings идёт до
    gradle (scripts/ci.sh:274), но локальный ./gradlew этого не форсит — нужная
    правка вне зоны: в shared/build.gradle.kts добавить preflight/dependsOn на
    gen-bindings для compile-задач (или checksum-проверку биндингов против .so).

170. Подготовка к resume после рестарта отправителя (core A1 в работе):
    клиент держит состояние передачи в durable storage (media_transfers), при
    переподключении пира FileTransferDriver.onPeerReconnected шлёт wantChunks ровно по
    недостающим чанкам; UI видит ту же запись RECEIVING с прогрессом → RECEIVED.
    Тесты SenderRestartResumeTest 2/2 (сценарий рестарта отправителя, silent reconnect).
    Ждёт core (запрос к A1): (1) персистентность исходящих передач на стороне отправителя
    в ядре (transferId/чанки/chain-hash переживают рестарт процесса ядра);
    (2) событие/хук о переподключении пира с незавершёнными передачами (сейчас клиент
    детектит по PeerConnected); (3) fileWantChunks уже экспортирован — ок.
    317/0.

171. Сверка с приземлившимся инкрементом A1 (4d49bb2, FileSendLog journal format v1,
    core-rust/spider-core/src/file_transfer.rs:417): формат в ядре есть (encode/decode,
    version=1, явные дырки, отказ до аллокации), НО uniffi-экспорта нет —
    api.rs экспортирует только file_send_chunk/file_want_chunks/file_chunk_plan/
    file_seal_chunks/file_take_completed; FileSendLog используется внутри transport.rs
    и наружу не вынесен. Поэтому из Kotlin формат пока недоступен.
    Что жду от core (A1), точно: (1) экспорт `file_send_log_export(): ByteArray` и
    `file_send_log_import(bytes): Result<(), CoreError>` (или эквивалент) для
    персистентности журнала отправки между рестартами; (2) хук переподключения пира с
    незавершёнными передачами (сейчас клиент детектит по PeerConnected).
    Receiver-side resume уже работает через экспортированный fileWantChunks —
    SenderRestartResumeTest 2/2 зелёные и НЕ ждут core. Расхождений формата с
    моими допущениями нет (клиент не парсит журнал, только wantChunks). 317/0.

172. Финальная верификация зоны против HEAD 1e98d90: host suite 317/0 на debug И
    release вариантах; runbook release.sh исполнен (APK+AAB signed, apksigner v2, DN
    совпал, dex-checks ок); device-run.sh на свежем эмуляторе — dialog-apps OK +
    room-moderation OK. Найдено: preflight падал на пустом desktop dist — скрипт теперь
    берёт build/compose fallback, dist заполнен задачей A5 copyPackagesToDist. Регрессий
    cumulative change нет. 317/0 x2.

173. Закрытие находки аудита D4 (operator/reports/AUDIT-deep-step5-2026-11-27.md,
    MEDIUM, вакуумный тест Android NodeManifestVerifier): тест
    `manifestNodesBindingReasonReportsFirstBadNode` собирал фикстуры, но не вызывал
    проверяемую функцию и не имел ни одного assert — физически не мог упасть. Теперь
    вызывает `nodeManifestNodesBindingReason` и утверждает отказ с причиной про pubkey
    для манифеста с несвязанным узлом и null для полностью связанного. Дополнительно
    вакуумные входы верификатора покрыты новыми тестами (каждый с конкретным ожидаемым
    исходом, не «не падает»): absent-манифест на fetch-пути (`fetchVerifiedNodeManifest`
    с недостижимым URL → (null, причина), без исключения), пустой документ и пустой
    объект, битый JSON (обрезанный/ мусор/данные после корня), битый expires_at,
    неожиданные поля документа (игнорируются по контракту C1: разбор Ok, каноническая
    форма их не включает, подпись вектора сходится), подпись неизвестным ключом →
    точная причина "подпись манифеста не сходится". Дефекта в prod-коде не выявлено —
    все вакуумные входы уже отклоняются с конкретной причиной, правка только в тесте.
    Прогон зоны: `:clients:android:testDebugUnitTest` — 324/0 (было 317/0, +7 тестов).

174. Negative-контроль для закрытия D4 (запрос оператора после верификации 4b8c892):
    каждый новый тест прогнан в мутированном main-коде и дал RED, после чего мутация
    откачена через git checkout (намеренный break не коммичен; HEAD main-файла чист).
    Мутации и результат (все FAILED, как и требовалось):
    absentManifestFailsAtFetch — fetch-ошибка возвращает (null, null) вместо причины;
    emptyManifestRejected — конец документа не считается ошибкой разбора;
    emptyObjectManifestRejected — отсутствующий nodes подменён непустым списком;
    malformedManifestRejected — данные после корня JSON принимаются;
    malformedExpiresAtRejected — битый expires_at принимается как 0L;
    unexpectedFieldsIgnored — неожиданные поля корня отклоняются;
    unknownSigningKeyRejectedWithExactReason — подпись принимается всегда;
    manifestNodesBindingReasonReportsFirstBadNode — связывание узлов всегда null.
    Все 8 тестов доказуемо падают при поломке asserted поведения. Прогон зоны после
    отката: 324/0.

## Чанк 29 — Android подключён к запечатанному хранилищу (C6.3 option C), 2026-11-28

175. НАХОДКА (аудит оператора, CLOSED в этой зоне): решение владельца «option C —
    full-database seal» было реализовано в shared (A3: SealedStorageRepository +
    platformSealedStorageFactory, примитивы A1), но клиент Android его не использовал:
    `StorageFactory.default` строил SqliteStorageRepository напрямую, MainActivity импортировал
    InMemoryStorageRepository для демо-seed. Решение было «в домене и потреблено никем».
176. Шов (единственная точка конструкции): `StorageFactory.default(context, gateway)` теперь
    строит хранилище через `platformSealedStorageFactory(gateway, context).create(DATABASE_NAME)`
    (shared androidMain actual). `StorageFactory.durable(driver)` оставлен только для хост-тестов.
    `SpiderCoreRuntime.createStack` сначала создаёт gateway (крипта seal/unlock идёт через
    CoreGateway.storage*), затем хранилище; `StorageFactory.sealedPath(context)` — путь к
    запечатанному файлу для PIN-контроллера. Импорт InMemoryStorageRepository из MainActivity удалён.
177. PIN-UX (решение владельца): `data/PinController` — конечный автомат
    NeedsCreation / NeedsUnlock(remaining) / Unlocked / Wiped; создание PIN на первом запуске
    (файла нет), разблокировка, смена PIN, «зabyt PIN» -> немедленный wipe. Экран
    `ui/PinScreen` (режимы CREATE/UNLOCK/CHANGE); в MainActivity весь основной UI заперт до
    unlock, после него — `seedDemoRoomsIfUnlocked()`; кнопка «Сменить PIN хранилища» в главном меню.
    Wipe surfaced честно: «PIN забыт или введён неверно 5 раз — все данные стёрты безвозвратно».
    Счётчик неверных PIN — shared `StorageWipePolicy` (порог 5).
178. Смена PIN без правок shared: `data/SealedStorageRekey` перезапечатывает файл новым ключом
    ТОЛЬКО публичными примитивами CoreGateway.storage* + открытыми константами заголовка
    StorageSchema (формат заголовка задокументирован в shared). Запрос к shared (A3), чтобы
    снять дублирование формата: добавить в `StorageRepository`
    `fun changePin(oldPin: String, newPin: String): StorageUnlock` (default — Unsupported)
    и реализовать в SealedStorageRepository как derive(new)+новый верификатор+seal текущего
    образа+запись нового заголовка с обновлением in-memory keyHandle.
179. Наблюдение к shared (A3, не чинил): после создания хранилища в режиме Missing
    (первый запуск) in-memory `mode` остаётся Missing до конца процесса — lock() затем
    unlock(любой PIN) создал бы новое пустое хранилище. Клиент страхуется:
    PinController.refreshModeFromDisk() зовёт open() при наличии файла (переводит в Sealed).
    Предложение shared: в lock() при mode==Missing перечитывать файл/ставить mode=Sealed.
180. Доказано хост-тестами `SealedStorageSeamTest` (7/7) поверх настоящего
    SealedStorageRepository + FakeCoreGateway: (1) свежий профиль создаёт запечатанное
    хранилище по первому PIN (magic заголовка на месте); (2) lock/unlock round-trip, неверный
    PIN — WrongPin; (3) данные, записанные до lock, читаются после unlock (identity/лог/чанк),
    plain-temp затёрт, в файле образа данных не видно; (4) wipe по 5 неверным PIN затирает
    запечатанный образ И sidecar (.plain/-wal/-shm) И медиа, следующий PIN создаёт пустое
    хранилище; «зabyt PIN» — то же немедленно; смена PIN: старый PIN невалиден, новый открывает,
    данные на месте; (5) семантика outbox (recoverInterrupted/drain ровно один раз после
    «смерти процесса», sent терминален после «ребута») и DurableSfBlobJournal (дедуп блобов
    после reopen) на запечатанном хранилище не изменилась. DurableOutboxStorage в prod не
    используется (шов на durable напрямую, DURABLE-STORAGE.md).
181. Прогон зоны: `:clients:android:testDebugUnitTest` — 331/0 (было 324/0, +7 новых),
    `assembleDebug` зелёный. Вне зоны (device): драйвер образа внутри
    platformSealedStorageFactory — shared `androidSqlDriver` со schema.version=0, что падает
    в SQLiteOpenHelper на устройстве (старая эскалация п.163b, теперь блокирует и sealed-путь):
    нужен shared-фикс version=0 -> 1 в androidSqlDriver.

## Чанк 30 — real-device ABI: APK теперь несёт arm64-v8a и x86_64 (аудит A7, 2026-11-28)

182. НАХОДКА (CLOSED): гейты гонялись только на x86_64-эмуляторе, а
    `scripts/ci/build-android-core-so.sh` собирал ядро ТОЛЬКО под x86_64-linux-android —
    debug-APK не нёс `lib/arm64-v8a/libspider_core.so`, и на реальном arm64-устройстве
    (ZENO 1, Android 15, A7 real-device report) приложение падало с UnsatisfiedLinkError.
    Дефект класса «сборка молча не собрала ABI» — гейты оставались зелёными.
183. Лечение: скрипт собирает ОБА таргета (x86_64-linux-android -> jniLibs/x86_64,
    aarch64-linux-android -> jniLibs/arm64-v8a, strip --strip-unneeded обоих). В NDK 28
    у aarch64 нет versionless-линкера — берётся `aarch64-linux-android26-clang` (minSdk=26,
    .so работает на любом устройстве приложения). Release-путь в gradle зеркалит это:
    `buildNativeCoreRelease*` на оба таргета, `prepareReleaseJniLibs` кладёт оба ABI.
184. Гард: `verifyDebugApkNativeLibs` / `verifyReleaseApkNativeLibs` (задачи в
    clients/android/build.gradle.kts, висят на assembleDebug/assembleRelease) — открывают
    APK и падают со сборкой, если нет `lib/<abi>/libspider_core.so` хотя бы для одного ABI
    из `requiredNativeAbis` (x86_64, arm64-v8a — единый список для guard'а и скрипта).
    Negative-контроль: arm64-v8a убран из jniLibs -> assembleDebug падает с явным
    сообщением «APK не содержит libspider_core.so для ABI: arm64-v8a».
185. Доказано на устройстве 192.168.1.76:44345 (ZENO 1, primaryCpuAbi=arm64-v8a):
    assembleDebug через нормальный путь (скрипт + gradle, guard зелёный), APK несёт
    lib/arm64-v8a/libspider_core.so (12 442 768 байт) и lib/x86_64/... (15 148 568 байт);
    `adb install -r` Success; старт MainActivity — FATAL EXCEPTION=0, UnsatisfiedLinkError=0,
    процесс жив (pid 17016), личность создана («авторский ключ ядра 9aa370f9…"),
    core started Success. Хост-сuite зоны: 331/0.

## Чанк 31 — device-proof запечатанного хранилища на живом железе (ZENO 1 + SM-S936B), 2026-11-28

186. Стенд: debug-APK (HEAD 392a543f, arm64-v8a libspider_core.so в APK) установлен на
    ZENO 1 (Android 15, arm64-v8a, adb-over-TCP; адрес после ребута меняется —
    44345 -> 34593 -> 43371) и на SM-S936B (Android 17, .89:32865). PIN-джорни на железе:
    первый запуск -> экран «Создание PIN» (файла запечатанного хранилища нет);
    PIN 1234 создан -> основной UI, в databases/ появился spider-chat.db с магией
    заголовка SPIDERDB1 + plain-образ и sidecar (.plain/-wal/-shm/-journal) пока unlocked;
    seedDemoRooms записал 2 комнаты (проверено чтением plain-образа через run-as).
187. Смерть процесса (am force-stop; am kill НЕ убивает процесс с FGS — pid не менялся,
    находка для стенда): рестарт -> экран «Разблокировка», основной UI заперт. Неверный PIN
    9999 -> статус «неверный PIN, осталось попыток: 4» (порог 5, как решил владелец, —
    честно surfaced). Верный PIN 1234 -> разблокировка, комнаты на месте.
188. Outbox на железе: AUTO_SEND_TEXT/ручная отправка без пиров ->
    «deliver: ... send error ... конверт в outbox», запись (id, pending, 205 байт, payload
    виден в envelope_raw) в таблице outbox plain-образа. После force-stop + рестарт +
    unlock запись на месте (процессную смерть переживает). ПОСЛЕ РЕБУТА УСТРОЙСТВА
    (ZENO 1, реальный reboot) запись outbox ИСЧЕЗЛА из образа (см. находку ниже), хотя
    текст сообщения остался в логе комнаты (envelopes) — т.е. потерян именно pending-элемент
    очереди отправки.
189. НАХОДКА (аудит, OPEN -> shared A3, device-proven): SealedStorageRepository перезаписывает
    запечатанный файл ТОЛЬКО в lock() и при создании (persistSealed; md5 файла не менялся
    после отправки сообщений при unlocked, mtime = момент создания PIN). Все записи в
    unlocked-режиме живут лишь в plain-образе + WAL. Смерть процесса частично спасается
    replay'ем leftover WAL поверх stale-образа, но после ребута запись outbox потеряна
    (п.188) — гейт «unsent envelope survives reboot» НЕ выполняется на устройстве.
    Фикс вне зоны: public checkpoint/seal в StorageRepository (default no-op) =
    persistSealed() в SealedStorageRepository, вызов из клиента периодически/onStop.
    Файлы: shared/src/commonMain/kotlin/spider/chat/domain/StorageRepository.kt,
    SealedStorageRepository.kt.
190. Wipe на железе (SM-S936B): «Зabyt PIN — стереть все данные» -> диалог ->
    «Стереть данные» -> databases/ ПУСТ (spider-chat.db и все sidecar удалены, проверено
    run-as ls), UI честно показывает «все данные стёрты безвозвратно» и переходит в
    режим создания нового PIN. Wipe уничтожает image И sidecar — доказано.
191. DurableSfBlobJournal на устройстве: файл живёт в files/ (вне запечатанного хранилища,
    run-as ls files/), семантика дедупа после reopen/kill/reboot покрыта хост-тестами
    (SfResumeAfterKillTest, SealedStorageSeamTest п.5 — зелёные). Real-blob SF-прогон на
    железе не доведён до конца (стенд+desktop+room-handshake; устройство ушло в ребут) —
    семантика доказана хост-тестами поверх настоящего SealedStorageRepository.
192. Регрессия хост-тестов зоны от незакоммиченного B1-фикса в shared (SfAddressBook:
    seal без зарегистрированного X25519-адреса отклоняется): 11 тестов зоны падали
    (все SF-seal ассерты «expected 1 but was 0»). CLOSED в зоне: SfClientCoordinator
    теперь принимает SfAddressBook и пробрасывает его в SfClientFlow + registerRecipient();
    падающие тесты регистрируют X25519-адрес адресата. Прогон зоны: 331/0.
193. НАХОДКА (вне зоны, для оператора): device-gated e2e-сценарии (tests/e2e/dialog-apps,
    tests/e2e/room-moderation, scripts/ci/device-gated.sh, clients/android/scripts/device-run.sh)
    не знают о PIN-гейте (a2d62bf9): после am start они ждут маркеры в logcat, но ядро
    стартует только после unlock — сценарии будут висеть на PIN-экране. Нужен шаг
    ввода PIN (uiautomator + input text) после старта приложения в каждом run.sh.

## Чанк 32 — B1 клиентская половина Android: X25519-адресация SF, честный отказ seal, device-proof на ZENO 1 (.76), 2026-11-29

194. B1 (code-review step5, shared закрыт в d2db1855, ядро в 36d32296): Android SF-путь
    переведён на новый shared API. RoomController больше не передаёт «сырые» author keys
    в seal напрямую — адресаты (author keys участников) идут в SfClientCoordinator.sealEntry,
    который резолвит их в X25519 через SfAddressBook внутри общего SfClientFlow; ed25519-байты
    в recipient_key не попадают никогда. Своя пара регистрируется при coreStart из экспортов
    core_author_key()/core_x25519_public() (registerOwnSfAddress); для участников — публичный
    хук registerRoomMemberAddress(authorKeyHex, x25519AddressHex) — вызывается, когда адрес
    участника стал известен (обмен ключами пира).
195. Честный отказ в UI (B1): если seal отклонён громко для ВСЕХ адресатов записи
    (lastSealRefusal = CryptoIdentityMismatch, в ядро seal не уходит), статус доставки
    становится MessageDelivery.Failed("нельзя доставить: …») вместо «ждёт» — сообщение,
    которое нельзя запечатать, никогда не выглядит доставленным. При появлении маршрута
    (ack) статус честно переходит в Delivered; при поздней регистрации адресата повторный
    дренаж запечатывает блоб и статус возвращается к Sent (покрыто тестом).
196. НАХОДКА (CLOSED в зоне): WANT (sf_request_blobs) уходил только на событии PeerConnected,
    но DM-сессия поднимается позже (~15 с) — WANT до dm-established тихо отказывал, и блоб
    у держателя не запрашивался. Фикс: при ChannelStateChanged dm-established клиент
    перезапрашивает свои блобы у всех известных пиров (RoomController, ветка DM_ESTABLISHED_STATE).
    Доказано хост-тестом: WANT, ушедший на PeerConnected до session-ready, повторяется после
    dm-established и не теряется (SfDeliveryStatusTest.wantSentBeforeDmEstablishedIsRepeatedOnSessionReady).
197. Хост-тесты зоны (новые, все зелёные): зарегистрированный участник — seal с его
    X25519-адресом (SfDeliveryStatusTest.drainWithoutRouteSealsBlobAndSurfacesSentStatus);
    незарегистрированный — seal не вызывается вообще, lastSealRefusal=IdentityMismatch,
    статус Failed «нельзя доставить» (unregisteredMemberRefusesSealLoudlyAndDeliveryShowsCannotDeliver);
    регистрация после отказа восстанавливает seal и статус Sent (registeringMemberAfterRefusalRecoversToSealedAndSent);
    self-пара из core-экспортов регистрируется при coreStart (coreStartRegistersOwnPairFromCoreExports);
    coordinator-уровень: sealEntry рапортует refusedRecipients (SfClientCoordinatorTest.sealEntryReportsLoudRefusalForUnregisteredRecipient).
    Прогон зоны: :clients:android:testDebugUnitTest — 336/0 (включая тест перезапроса WANT после dm-established).
198. Device-proof на ZENO 1 (192.168.1.76, порт перечитывался из adb devices: 33523):
    (a) debug-APK с новым кодом — после пересборки jniLibs .so (старый .so падал с
    UnsatisfiedLinkError на core_x25519_public) стартует, core_start ок, и в logcat
    «sf: своя пара зарегистрирована (author c1ac14a4…, x25519 100b4a70…)» — регистрация
    пары из core_x25519_public/core_author_key работает на железе; личность персистентна
    после онбординга (seed в SeedVault), author key стабилен между рестартами.
    (b) harness-отправитель (временный, вне коммита) запечатал конверт для X25519 устройства
    (100b4a70b3ee…, совпадает с logcat) и запушил держателю (SEALED_PUSHED, блоб 320 байт),
    пока приложение было офлайн; приложение при возврате подключилось к держателю и
    запросил блобы (logcat «запрошены свои блобы», в т.ч. после dm-established по п.196).
    (c) НЕ ДОКАЗАНО до конца на устройстве: открытие блоба приложением и появление сообщения
    в логе комнаты — держатель-harness обрывался между шагами (gradle daemon reaped), блоб
    не дошёл до приложения в окне наблюдения. Полный цикл seal→hold→open→apply доказан на
    хост-уровне (335/0, фейковый шлюз) и на уровне ядра (core-rust tests f6_sf_b1_b2_remedies);
    на устройстве .76 доказаны все клиентские части, кроме финального open — это честный
    остаток, не заявляем как device-proof полного цикла.
199. НАХОДКА (OPEN, вне зоны — для A3/shared): в приложении нет in-band обмена X25519-адресами
    пиров, поэтому registerRoomMemberAddress пока не вызывается из прод-пути — seal для
    чужого участника отклоняется громко и UI честно показывает «нельзя доставить». Нужен
    peer key exchange (или UI ввода адреса) в shared/клиенте, чтобы регистрировать адреса
    участников автоматически.
200. Ранее полученные device-результаты на SM-S936B (192.168.1.89) — помечены оператором как
    нецелевое устройство; вся верификация B1 в этом чанке проведена на ZENO 1 (.76).

## Чанк 33 — A4-B1-06: полный X25519-адрес в клиентском маркере (закрытие блокера A7 positive-path), 2026-11-29

201. АУДИТ-НАХОДКА (CLOSED в зоне, по отчёту operator/reports/A7-b1-e2e-2026-11-29.md):
    positive-путь e2e на .76 был заблокирован тем, что единственный клиентский маркер
    X25519-адреса печатал усечённые 8 hex (RoomController.kt, «своя пара зарегистрирована
    (… x25519 100b4a70…)») — полный адрес (64 hex) в logcat отсутствовал, и сценарий не мог
    запечатать блоб для адреса, которым владеет устройство. NEGATIVE-путь при этом уже PASS.
202. ФИКС (только clients/android/**): введён единый маркер наблюдаемости одной строкой,
    который e2e grep'ит в logcat и который хост-тесты ассертят:
    `SF_X25519_MARKER event=<register|seal> author=<64 hex ed25519 pub> x25519=<64 hex>`.
    Эмитится при регистрации (registerOwnSfAddress при coreStart из core_author_key()/
    core_x25519_public(), и публичный хук registerRoomMemberAddress для участников) и при
    seal (SfClientCoordinator.sealEntry на каждого адресата, адрес резолвится из SfAddressBook).
    Маркер содержит только публичные ключи — приватных ключей, seed и PIN в нём нет никогда.
    Усечённые take(8)-логи в этих точках заменены маркером.
203. Доказательство: хост-тест SfDeliveryStatusTest.fullX25519MarkerEmittedOnRegisterAndSealPaths
    ассертит маркер с полным 64-hex адресом на обоих путях (регистрация после coreStart и seal
    после дренажа outbox). Прогон зоны: :clients:android:testDebugUnitTest — 337/0.
204. jniLibs: пересборка НЕ потребовалась — libspider_core.so в обоих ABI
    (arm64-v8a, x86_64) уже экспортирует core_x25519_public (проверено nm -D), UnsatisfiedLinkError
    не грозит; APK пересоберётся из текущих .so.

## Чанк 34 — A4: relay-маршрут первого класса + ключ desktop к живому контроллеру (диагноз A7 B1), 2026-11-29

205. АУДИТ-НАХОДКА (CLOSED в зоне, корень вне зоны — по отчёту operator/reports/A7-b1-e2e-2026-11-29.md):
    positive e2e sf-blob-device падает на шаге WANT. Устройство публикует в DHT свой
    LAN-адрес (`DEVICE_FOUND addrs=/ip4/192.168.1.76/tcp/45797`), но этот порт закрыт
    снаружи (listener доступен только через `adb reverse`), поэтому держатель не
    достукивается до офлайн-вернувшегося адресата и маркер WANT не появляется.
    Клиентская причина: в конфиг ядра уходил ТОЛЬКО bootstrap — relay-адреса контракта
    стенда (RELAY1_ADDR/RELAY2_ADDR) клиент не принимал и не передавал, ядро не резервировало
    circuit и публиковать маршрут первого класса было нечем. Вторая клиентская причина:
    ключ desktop-пира, инъецированный intent-extra ПОСЛЕ поднятия ядра, не доходил до
    контроллера — идемпотентный `startWith` выходит раньше применения настроек, поэтому
    `peerLookupLoop` логировал «peer lookup desktop:» пусто.
206. ФИКС (только clients/android/**):
    (a) `EXTRA_RELAY_ADDRS` (debug-only, F-15 guard) — список relay-адресов стенда из
        контракта; разбор одной строки (`relayAddrsFromExtra`: запятая/;/пробел/перевод
        строки) и сохранение в NetworkSettingsStore, откуда адреса уходят в CoreConfigRecord.relayAddrs.
    (b) Пере-анонс сразу за соединением с инфра-узлом (`reannounceNow`, пауза
        INFRA_CONNECTED_ANNOUNCE_DELAY_MS=3 c): ядро резервирует circuit на relay сразу
        после ConnectionEstablished, и запись DHT обязана включить этот маршрут без
        ожидания планового тика. Плановый интервал ограничен потолком свежести
        ANNOUNCE_MAX_REINTERVAL_MS=30 c (`announceReintervalMs`) — режим ожидания больше
        не растягивает паузу на минуты.
    (c) Ключ desktop к живому контроллеру: `RoomController.applyDesktopPeerKey` +
        `SpiderCoreRuntime.applyDesktopPeerKey`, а ветка «ядро уже запущено» в `startWith`
        применяет сохранённый ключ к живому контроллеру вместо раннего выхода.
        Лог «ключ не задан» печатается раз в PEER_LOOKUP_MISSING_LOG_EVERY=20 опросов.
    (d) Смена списка релеев после старта тоже переприменяет конфиг (`reapplyConfigIfChanged`
        сравнивает и bootstrap, и relay), иначе резервация осталась бы на старом узле.
207. Доказательство: хост-тесты RelayReachabilityTest 5/5 (потолок интервала анонса,
    разбор списка релеев из extra, передача relayAddrs в конфиг ядра, пере-анонс за
    infra-connected, применение ключа desktop к живому контроллеру). Прогон зоны:
    :clients:android:testDebugUnitTest — 342/0; assembleDebug зелёный.
208. Остаток вне зоны (не чинится из clients/android/**):
    - tests/e2e/sf-blob-device/run.sh обязан читать RELAY1_ADDR/RELAY2_ADDR из контракта
      стенда и передавать их приложению extras `spider.chat.android.extra.RELAY_ADDRS`
      (разделитель — запятая); полагаться на `adb reverse` порта устройства для inbound нельзя.
    - core-rust/spider-core/src/transport.rs: фоновый пересмотр анонса REANNOUNCE_INTERVAL=300 c
      слишком редок для смены состава listener'ов; рекомендуется пере-анонс на событии
      нового listener'а (резервация circuit), чтобы запись DHT обновлялась без клиентского тика.

## A9 — находки аудита клиентов, специфичные для Android (2026-11-30)

Закрыты из зоны `clients/android/**`: F5 (латент), F10, F12, F14, F15.
Полный разбор — `operator/reports/A9-android-f5f10-2026-11-30.md`.

209. F5 — медиа-ссылка с нечитаемым содержимым. `RoomController.sendVoiceMessage`
    передавал `AttachmentHasher.sha256Hex(file)` прямо в `MediaRefOp`, а кодек домена
    (`shared/.../RoomOpsCodec.kt`) молча подставляет 32 нулевых байта вместо
    отсутствующего хеша: получатель никогда не собирал файл, отправитель считал
    сообщение отправленным. Контракт вызывающего восстановлен:
    (а) новая чистая политика `ui/MediaRefSendPolicy.kt` — причина отказа ДО кодирования
        («содержимое недоступно: хеш файла не посчитан» / «хеш файла неверного формата»),
        пустой файл (0 чанков) хеш не требует — прежний контракт сохранён;
    (б) голосовое с нечитаемым файлом отклоняется до сохранения и до конверта —
        ни записи в media_chunks, ни MEDIA_REF в outbox;
    (в) реальная отправка байтов (`sendAttachmentBytes`) считает SHA-256 от отправляемого
        содержимого, поэтому отказ пикера («поток не прочитан») больше не даёт нулевой
        хеш; расхождение заявленного хеша с фактическим — отказ, а не отправка лжи.
210. F10 — статус ядра на Android был обычным текстом второстепенным цветом и не
    отличался от информационной строки (`MainActivity`: `Text(coreStatus.value,
    color = onSurfaceVariant)`). Стало типизированное состояние `ui/CoreStatusView.kt`
    (IDLE/RUNNING/FAILED + причина): FAILED рисуется через `StatusText(isError = true)` —
    роль error плюс значок «!», ошибка не читается только цветом.
211. F12 — причина отказа формата PIN была неполной («PIN короче 4 цифр» без «только
    цифры»). Добавлена исчерпывающая причина `pinFormatRefusal` в `ui/PinScreen.kt`:
    длина и «только цифры» называются всегда, обе ветки нарушения — вместе; подсказка
    создания PIN дополнена требованием цифр.
212. F14 — QR-pairing на Android был заглушкой, но выглядел работающим сценарием
    («Сканер QR — превью-заглушка», диалог «проверка ключа и обмен материалом…»).
    Реализация сопряжения требует крипто-API ядра (решение владельца), поэтому экран
    честно говорит «недоступно»: `qrScannerUnavailableNotice()`,
    `pairingUnavailableNotice()`, `contactSavedStatus()` — имитации превью нет,
    действие названо сохранением контакта локально без выполненной спарки.
213. F15 — падение старта ядра в foreground-сервисе гасилось в logcat, а постоянное
    уведомление продолжало утверждать «сервис жив». Теперь причина видна пользователю:
    (а) `service/CoreStartFailureNotice.kt` — текст причины для уведомления;
    (б) catch в `SwarmKeepAliveService.onStartCommand` показывает уведомление выживания
        с причиной и пишет её в состояние приложения;
    (в) `SpiderCoreRuntime.coreFailure` (StateFlow) — отказ старта из любого пути
        (Activity/FGS/watchdog/boot-receiver) виден на домашнем экране ошибко-тоном.
214. Доказательство: прогон зоны `:clients:android:testDebugUnitTest` — 451 тест,
    0 падений; новые наборы: F5MediaHashRefusalTest 9, PinFormatReasonTest 8,
    CoreStatusViewTest 4, CoreStartFailureNoticeTest 3, PairingScreenTest 8 (+3 новых).
