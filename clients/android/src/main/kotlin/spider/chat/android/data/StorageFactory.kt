package spider.chat.android.data

import android.content.Context
import app.cash.sqldelight.db.SqlDriver
import spider.chat.domain.CoreGateway
import spider.chat.domain.SqliteStorageRepository
import spider.chat.domain.StorageRepository
import spider.chat.domain.platformSealedStorageFactory

// Единственный шов выбора реализации StorageRepository (F-26 + C6.3 option C):
// продакшен-хранилище — ЗАПЕЧАТАННОЕ (SealedStorageRepository) через
// platformSealedStorageFactory из shared; переключение на него — одна строка в default().
// Хранилище стартует запертым: UI сначала проводит PIN (ui/PinScreen + data/PinController),
// затем unlock(pin) — до этого чтение/запись в домен невозможны (контракт C6).
//
// ВАЖНО (DURABLE-STORAGE.md, доказано тестом): DurableOutboxStorage поверх
// durable-делегата ДУБЛИРУЕТ записи outbox при рестарте (делегат восстановил сам +
// replay журнала поверх). Поэтому durable-репозиторий используется НАПРЯМУЮ,
// без WAL-обёртки; обёртка остаётся только для in-memory реализаций и тестов.
// DurableSfBlobJournal (дедуп SF-блобов) не зависит от хранилища и остаётся как есть.
object StorageFactory {

    // Имя файла БД приложения (запечатанный файл живёт в databases dir под этим именем).
    const val DATABASE_NAME = "spider-chat.db"

    // Путь к запечатанному файлу БД — нужен PinController (определение «новый профиль»
    // и rekey при смене PIN работают с этим файлом напрямую).
    fun sealedPath(context: Context): String =
        context.getDatabasePath(DATABASE_NAME).absolutePath

    // Продакшен-шов: запечатанное хранилище (C6.3 option C) поверх AndroidSqliteDriver
    // для расшифрованного образа. create() возвращает SealedStorageRepository в режиме
    // Missing/Sealed — заперто до unlock(pin).
    fun default(context: Context, gateway: CoreGateway): StorageRepository =
        platformSealedStorageFactory(gateway, context).create(DATABASE_NAME)

    // Durable-вариант по драйверу: миграции применяются в open(), далее — полный
    // контракт StorageRepository поверх SQLite. Используется и в хост-тестах (JDBC).
    fun durable(driver: SqlDriver): StorageRepository =
        SqliteStorageRepository(driver).also { it.open() }
}
