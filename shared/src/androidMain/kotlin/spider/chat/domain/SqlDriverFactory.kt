package spider.chat.domain

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.android.AndroidSqliteDriver

// Android-фабрика SQLite-драйвера поверх android.database.sqlite.
// Схему применяет наш MigrationRunner (forward-only по C6), поэтому SqlSchema здесь
// пустая — драйвер не ведёт свои миграции поверх наших.
// A3-FK: PRAGMA foreign_keys = ON выставляется в onConfigure — он вызывается при
// каждой конфигурации соединения БД, т.е. per connection, а не один раз.
fun androidSqlDriver(context: Context, databaseName: String): SqlDriver {
    val emptySchema = object : SqlSchema<QueryResult.Value<Unit>> {
        override val version: Long = 1 // минимальная; схему ведёт наш MigrationRunner
        override fun create(driver: SqlDriver): QueryResult.Value<Unit> = QueryResult.Value(Unit)
        override fun migrate(
            driver: SqlDriver,
            oldVersion: Long,
            newVersion: Long,
            vararg callbacks: app.cash.sqldelight.db.AfterVersion
        ): QueryResult.Value<Unit> = QueryResult.Value(Unit)
    }
    val callback = object : AndroidSqliteDriver.Callback(emptySchema) {
        override fun onConfigure(db: SupportSQLiteDatabase) {
            super.onConfigure(db)
            db.execSQL("PRAGMA foreign_keys = ON")
        }
    }
    return AndroidSqliteDriver(emptySchema, context, databaseName, callback = callback)
}
