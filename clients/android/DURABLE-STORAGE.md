# F-26: как журналы зоны A4 взаимодействуют с durable StorageRepository (A3)

Дата: 2026-11-26. Автор: A4. Статус: анализ по HEAD, durable-репозиторий A3 ещё в работе
(A3-S03 OPEN на момент аудита; на HEAD `shared/src/androidMain` с SQLDelight не компилируется —
эскалировано оператору, см. ниже).

## Текущая схема (HEAD до переключения)

`SpiderCoreRuntime.createStack` (clients/android/.../data/SpiderCoreRuntime.kt) собирает:

```
InMemoryStorageRepository          — process-memory реализация StorageRepository (shared)
  └─ DurableOutboxStorage          — обёртка: делегирует всё, плюс свой журнал
                                     outbox-journal.tsv (нетерминальные записи), replay при init
  └─ DurableSfBlobJournal          — отдельный файл: SHA-256 хеши обработанных SF-блобов
```

- `DurableOutboxStorage` (data/DurableOutboxStorage.kt): `StorageRepository by delegate`;
  `persist()` пишет все non-SENT записи в TSV через tmp-файл; `replay()` при создании
  вызывает `delegate.enqueueOutbox(...)` для каждой строки журнала. WAL-семантика:
  SENT терминальный и из журнала не возвращается; SENDING возвращается и
  `OutboxDrainer.recoverInterrupted` снимает его в PENDING; attempts сохраняются.
- `DurableSfBlobJournal` (data/DurableSfBlobJournal.kt): хеши открытых блобов; не часть
  контракта StorageRepository, клиентская дедуп-база при рестарте.

## Что изменится, когда A3 приземлит durable StorageRepository

Evidence по коду:

1. **Outbox станет персистентным в самом репозитории.** Контракт уже включает
   `enqueueOutbox/outboxByState/updateOutboxState/bumpOutboxAttempts/restoreInterrupted/
   requeueFailed` (shared/.../StorageRepository.kt §6) — durable-реализация будет хранить
   их в SQLite. Тогда `DurableOutboxStorage` **становится избыточным**.
2. **Оставлять обёртку поверх durable-репозитория опасно: дубли.**
   `DurableOutboxStorage.replay()` безусловно зовёт `delegate.enqueueOutbox` для каждой
   строки своего журнала. Если делегат сам восстановил outbox из SQLite, запись попадёт
   дважды. Доказано тестом `DurableRepositorySwitchTest.wrapperOverDurableDelegateDuplicatesOnRestart`
   (2 pending-записи с одним конвертом после «рестарта»).
3. **Рекомендуемый путь переключения:** в `SpiderCoreRuntime.createStack` убрать обёртку
   и использовать durable-репозиторий напрямую; `DurableOutboxStorage` остаётся в зоне как
   fallback для in-memory реализаций и тестов. Чтобы переключение было автоматическим,
   предлагаю A3 добавить в контракт `StorageRepository` флаг, например
   `val outboxPersistedByStorage: Boolean get() = false` (default не ломает реализации,
   БЛОКЕР №27), и в createStack: `if (repo.outboxPersistedByStorage) repo else DurableOutboxStorage(repo, ...)`.
4. **`DurableSfBlobJournal` остаётся нужным в любом случае**: дедуп обработанных SF-блобов
   — клиентская семантика приёма (store-forward-client §3a), в контракте StorageRepository
   её нет (там только outbox/media/voice). После переключения на durable-репозиторий
   журнал блобов не трогаем.
5. **WAL-инварианты, которые обязаны сохраниться после переключения** (проверяются
   `DurableRepositorySwitchTest` на фейковом durable-репозитории):
   non-terminal записи переживают kill и ребут; SENT не возвращается (дубля отправки нет);
   SENDING → PENDING через recoverInterrupted с сохранением attempts; доставка ровно
   один раз (счётчик транспорта).

## Блокер вне зоны (эскалировано оператору)

На HEAD `520ce64` не компилируется `:shared:compileDebugKotlinAndroid`:
`SqlDriverFactory.kt`/`SqliteExecutor.kt` используют API SQLDelight 2.0 (`SqlSchema` без
type parameter, `SqlDriver.transaction`), а `shared/build.gradle.kts` объявляет
`sqlite-driver`/`android-driver` **2.4.1**, где `SqlSchema<T : QueryResult<Unit>>` и
`transaction` нет. Из-за этого `:clients:android:*` (мой zone) тоже не собирается —
хост-тесты зоны сейчас заблокированы. Прошу A3 либо снизить версии драйверов до 2.0.x,
либо дописать код под 2.4.1 API.

## Реализованный шов (обновление 2026-11-26, коммит после `274f154`)

Шов — `StorageFactory.default(filesDir)` (clients/android/.../data/StorageFactory.kt);
`SpiderCoreRuntime.createStack` вызывает только его. Переключение на durable-репозиторий
A3 = одна строка в `default()` (убрать обёртку, вернуть durable-репозиторий напрямую).
Вывод выше (обёртка поверх durable дублирует) остаётся авторитетным и не отменяется:
`DurableRepositorySwitchTest.wrapperOverDurableDelegateDuplicatesOnRestart` это доказывает.

Доказательства через шов (`StorageSeamTest`, 3/3 зелёные на прогоне 274/0):
- default-шов: outbox resume после kill работает (записи на месте, доставка 1 раз);
- durable-вариант без обёртки: resume после kill/ребута, sent не возвращается, дубля нет;
- SF-журнал (`DurableSfBlobJournal`) не зависит от реализации хранилища: после «рестарта"
  на durable-варианте обработанный блоб отклоняется, перезапрос у держателя уходит.

## Переключение приземлено (F-26, после c7961e9 — SqliteStorageRepository в shared)

Шов `StorageFactory.default(context)` теперь возвращает `SqliteStorageRepository`
поверх `AndroidSqliteDriver` НАПРЯМУЮ — без `DurableOutboxStorage` (обёртка поверх
durable дублирует, вывод выше не отменён; hazard-тест
`wrapperOverDurableDelegateDuplicatesOnRestart` остаётся в suite).
`DurableSfBlobJournal` не зависит от хранилища и работает как раньше.

Доказательства на НАСТОЯЩЕЙ реализации (`StorageSeamTest`, поверх JdbcSqliteDriver
с файловой БД, 3/3 зелёные в прогоне 274/0):
- outbox resume после kill/ребута: pending/sending восстановлены из SQLite,
  recoverInterrupted снимает sending, доставка ровно один раз, после ack+ребута
  дубля отправки нет (sent терминальный, дренаж его не трогает);
- SF-журнал: после «рестарта» обработанный блоб отклоняется, перезапрос у держателя;
- НОВОЕ: история сообщений переживает смерть процесса и ребут (лог, комната,
  lastSeqOf/lastCanonicalHashOf персистентны, дедуп C1 после reopen, следующий seq
  без коллизии) — раньше in-memory это было невозможно.

Зависимости модуля: main — `android-driver` (API SqlDriver/AndroidSqliteDriver),
JDBC-артефакты исключены из project(":shared") и задontwarn'ены в proguard-rules.pro
(иначе R8 падает на java.sql/slf4j); test — `sqlite-driver` (JdbcSqliteDriver).
`assembleRelease` зелёный после переключения.
