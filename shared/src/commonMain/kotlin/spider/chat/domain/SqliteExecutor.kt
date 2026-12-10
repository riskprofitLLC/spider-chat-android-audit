package spider.chat.domain

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement

// Продакшн-исполнитель миграций и операторов схемы поверх мультиплатформенного
// SQLite-драйвера SQLDelight (F-26): общий код в commonMain, платформенную фабрику
// драйвера дают jvmMain (JdbcSqliteDriver) и androidMain (AndroidSqliteDriver).
// Драйвер выбирается в DECISIONS (2026-11-26): SQLDelight sqlite-driver — единственный
// мультиплатформенный драйвер с общей API SqlDriver; транзакции — явным
// BEGIN/COMMIT/ROLLBACK, семантика отката не зависит от реализации драйвера.

// Синхронный execute без параметров/биндера.
internal fun SqlDriver.exec(sql: String) {
    execute(null, sql, 0, null).value
}

// PRAGMA: на JVM-драйвере — обычный execute; на Android-драйвере часть прагм — запрос
// (journal_mode возвращает строку) и падает через execute — тогда выполняем как query.
internal fun SqlDriver.pragma(sql: String) {
    try {
        exec(sql)
    } catch (_: Exception) {
        query(sql) { cursor -> while (cursor.next().value) {} ; Unit }
    }
}

// Синхронный execute с параметрами.
internal fun SqlDriver.exec(sql: String, params: Int, binder: SqlPreparedStatement.() -> Unit) {
    execute(null, sql, params, binder).value
}

// Синхронный запрос с маппером курсора.
internal fun <R> SqlDriver.query(
    sql: String,
    params: Int = 0,
    binder: SqlPreparedStatement.() -> Unit = {},
    mapper: (SqlCursor) -> R
): R = executeQuery(null, sql, { cursor -> QueryResult.Value(mapper(cursor)) }, params, binder).value

// TransacterImpl — публичная обёртка драйвера с transaction(): commit при успехе
// блока, rollback при исключении (в 2.4 endTransaction у Transaction internal,
// а raw BEGIN/COMMIT конфликтует с автотранзакциями JdbcSqliteDriver).
private class DriverTransacter(driver: SqlDriver) : TransacterImpl(driver)

// StatementExecutor поверх SqlDriver: transaction() — транзакция драйвера через
// публичный TransacterImpl; при исключении блок откатывается, исключение
// пробрасывается — шаг миграции атомарен (storage-schema §1).
class SqliteStatementExecutor(private val driver: SqlDriver) : StatementExecutor {

    private val transacter = DriverTransacter(driver)

    override fun execute(statement: String) {
        driver.exec(statement)
    }

    override fun transaction(block: () -> Unit) {
        transacter.transaction { block() }
    }

    // Транзакция с результатом (для дедупа check-then-insert в appendEnvelope).
    fun <R> transactionWithResult(block: () -> R): R = transacter.transactionWithResult { block() }
}

// SchemaVersionStore поверх таблицы schema_version (storage-schema §1).
// На пустой БД таблицы ещё нет — read() возвращает null (хранилище пустое).
class SqliteSchemaVersionStore(private val driver: SqlDriver) : SchemaVersionStore {

    override fun read(): Int? = try {
        driver.query("SELECT version FROM schema_version") { cursor ->
            if (cursor.next().value) cursor.getLong(0)?.toInt() else null
        }
    } catch (_: Exception) {
        null // таблицы schema_version ещё нет — пустое хранилище
    }

    override fun write(version: Int) {
        // Таблица schema_version — ровно одна строка (storage-schema §1): INSERT OR
        // REPLACE по PK=version добавил бы вторую строку вместо обновления, поэтому
        // сначала чистим таблицу.
        driver.exec("DELETE FROM schema_version")
        driver.exec(
            "INSERT INTO schema_version (version) VALUES (?)",
            1
        ) { bindLong(0, version.toLong()) }
    }
}
