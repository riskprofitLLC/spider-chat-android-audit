package spider.chat.domain

import kotlinx.coroutines.CancellationException

// Версионирование схемы и миграции только вперёд (storage-schema §1).

// Один шаг миграции: с какой версии на какую и какими операторами.
data class Migration(
    val fromVersion: Int,
    val toVersion: Int,
    val description: String,
    val statements: List<String>
)

// Хранилище версии схемы. В SQL — таблица schema_version плюс PRAGMA user_version.
// PRAGMA user_version выставляет платформенный слой вместе с versionStore.write:
// в миграциях он не нужен, SQLDelight не пропускает pragму в .sqm.
interface SchemaVersionStore {
    // null — хранилище пустое, версия ещё не устанавливалась.
    fun read(): Int?
    fun write(version: Int)
}

object StorageSchema {

    const val CURRENT_VERSION = 6

    // --- Константы внешнего формата запечатанного файла хранилища (C6.3 option C) ---
    // Обёртка файла, а не шаг SQL-миграций: версия обёртки живёт в заголовке файла,
    // schema_version — внутри зашифрованного образа (видна только после unlock).
    // Формат (DESIGN-storage-v4-seal.md §1):
    //   magic[8] "SPIDERDB1" | blob_version u8 | salt[16] | m u32LE | t u32LE | p u32LE |
    //   pin_verifier[32] | payload_len u32LE | payload = seal_blob(key, db_bytes, AAD)
    const val SEALED_MAGIC = "SPIDERDB1" // 9 байт
    const val STORAGE_BLOB_VERSION: Byte = 1
    val STORAGE_SEAL_AAD: ByteArray = "spider-chat/v1/storage/db/v1".toByteArray()
    // magic[9] | version u8 | salt[16] | m/t/p u32LE x3 | verifier[32] | payload_len u32LE
    const val SEALED_HEADER_SIZE = SEALED_MAGIC.length + 1 + 16 + 12 + 32 + 4 // 74 байта
    const val SEALED_SALT_OFFSET = SEALED_MAGIC.length + 1
    const val SEALED_M_OFFSET = SEALED_SALT_OFFSET + 16
    const val SEALED_VERIFIER_OFFSET = SEALED_M_OFFSET + 12

    // Допустимые значения version в schema_version: любой шаг цепочки миграций
    // должен быть записываем. Фикс F-26 — прежний «CHECK (version = 1)» не позволял
    // перейти на v2, и MIGRATION_V2 падал на настоящем SQLite.
    const val VERSION_CHECK = "CHECK (version >= 1)"

    // Начальная схема v1 — все таблицы §2 одним шагом.
    val INITIAL_MIGRATION = Migration(
        fromVersion = 0,
        toVersion = 1,
        description = "начальная схема storage-schema v1",
        statements = listOf(
            "CREATE TABLE schema_version (" +
                "version INTEGER PRIMARY KEY $VERSION_CHECK)",
            "INSERT INTO schema_version (version) VALUES (1)",
            "CREATE TABLE identities (" +
                "identity_id TEXT PRIMARY KEY," +
                " seed_phrase TEXT NOT NULL," +
                " created_at_ms INTEGER NOT NULL)",
            "CREATE TABLE devices (" +
                "device_key TEXT PRIMARY KEY," +
                " identity_id TEXT NOT NULL REFERENCES identities(identity_id)," +
                " role TEXT NOT NULL CHECK (role IN ('primary','linked'))," +
                " added_at_ms INTEGER NOT NULL," +
                " label TEXT)",
            "CREATE INDEX idx_devices_identity ON devices(identity_id)",
            "CREATE TABLE rooms (" +
                "room_id TEXT PRIMARY KEY," +
                " created_at_ms INTEGER NOT NULL," +
                " meta_json TEXT)",
            "CREATE TABLE envelopes (" +
                "author_key TEXT NOT NULL," +
                " seq INTEGER NOT NULL," +
                " version INTEGER NOT NULL," +
                " type INTEGER NOT NULL," +
                " room_id TEXT NOT NULL REFERENCES rooms(room_id)," +
                " prev_hash TEXT NOT NULL," +
                " timestamp_ms INTEGER NOT NULL," +
                " payload BLOB NOT NULL," +
                " signature TEXT NOT NULL," +
                " raw BLOB NOT NULL," +
                " PRIMARY KEY (author_key, seq))",
            "CREATE INDEX idx_envelopes_room ON envelopes(room_id)",
            "CREATE INDEX idx_envelopes_room_ts ON envelopes(room_id, timestamp_ms, author_key, seq)",
            "CREATE TABLE room_state (" +
                "room_id TEXT NOT NULL REFERENCES rooms(room_id)," +
                " state_json TEXT NOT NULL," +
                " last_applied TEXT NOT NULL," +
                " PRIMARY KEY (room_id))",
            "CREATE TABLE outbox (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " room_id TEXT NOT NULL REFERENCES rooms(room_id)," +
                " envelope_raw BLOB NOT NULL," +
                " state TEXT NOT NULL CHECK (state IN ('pending','sending','sent','failed'))," +
                " attempts INTEGER NOT NULL DEFAULT 0," +
                " created_at_ms INTEGER NOT NULL," +
                " updated_at_ms INTEGER NOT NULL)",
            "CREATE INDEX idx_outbox_state ON outbox(state, id)",
            "CREATE TABLE media_chunks (" +
                "media_id TEXT NOT NULL," +
                " chunk_index INTEGER NOT NULL," +
                " data BLOB NOT NULL," +
                " received_at_ms INTEGER NOT NULL," +
                " PRIMARY KEY (media_id, chunk_index))",
            "CREATE TABLE contacts (" +
                "contact_key TEXT PRIMARY KEY," +
                " display_name TEXT," +
                " added_at_ms INTEGER NOT NULL)"
        )
    )

    // Миграция v1 → v2: таблицы медиа- и голосовых сообщений (storage-schema §6, Фаза 5).
    val MIGRATION_V2 = Migration(
        fromVersion = 1,
        toVersion = 2,
        description = "медиа-чанки и голосовые сообщения: таблицы voice_messages и media_transfers",
        statements = listOf(
            "CREATE TABLE voice_messages (" +
                "message_id TEXT PRIMARY KEY," +
                " transfer_id TEXT NOT NULL," +
                " chunk_index INTEGER NOT NULL," +
                " size_bytes INTEGER NOT NULL," +
                " duration_ms INTEGER NOT NULL DEFAULT 0," +
                " path TEXT NOT NULL," +
                " status TEXT NOT NULL CHECK (status IN ('pending','receiving','received','failed','deleted'))" +
                ", created_at_ms INTEGER NOT NULL)",
            "CREATE INDEX idx_voice_messages_transfer ON voice_messages(transfer_id)",
            "CREATE INDEX idx_voice_messages_status ON voice_messages(status)",
            "CREATE TABLE media_transfers (" +
                "transfer_id TEXT PRIMARY KEY," +
                " media_id TEXT NOT NULL," +
                " total_size_bytes INTEGER NOT NULL," +
                " total_chunks INTEGER NOT NULL," +
                " received_chunks INTEGER NOT NULL DEFAULT 0," +
                " status TEXT NOT NULL CHECK (status IN ('pending','receiving','received','failed','deleted'))" +
                ", created_at_ms INTEGER NOT NULL," +
                " updated_at_ms INTEGER NOT NULL)",
            "CREATE INDEX idx_media_transfers_status ON media_transfers(status)"
        )
    )

    // Миграция v2 → v3: персистентные знаки лога для durable-хранилища (F-26):
    // водяной знак/высший seq/якорь головы цепочки переживают рестарт и прюнинг,
    // знаки вытесненных записей — дедуп по C1 после прюнинга переживает рестарт.
    val MIGRATION_V3 = Migration(
        fromVersion = 2,
        toVersion = 3,
        description = "знаки лога и могильные знаки прюнинга (log_marks, prune_tombstones)",
        statements = listOf(
            "CREATE TABLE log_marks (" +
                " author_key TEXT PRIMARY KEY," +
                " last_have INTEGER NOT NULL," +
                " highest_seq INTEGER NOT NULL," +
                " anchor BLOB NOT NULL)",
            "CREATE TABLE prune_tombstones (" +
                " author_key TEXT NOT NULL," +
                " seq INTEGER NOT NULL," +
                " raw_hash BLOB NOT NULL," +
                " PRIMARY KEY (author_key, seq))"
        )
    )

    // Миграция v3 → v4: колонка направления передачи медиа (A3-O05, сложена в v4 вместе
    // с обёрткой шифрования — одна схема, а не две). Существующие передачи — входящие.
    val MIGRATION_V4 = Migration(
        fromVersion = 3,
        toVersion = 4,
        description = "media_transfers.direction (incoming/outgoing), A3-O05",
        statements = listOf(
            "ALTER TABLE media_transfers ADD COLUMN direction TEXT NOT NULL DEFAULT 'incoming' " +
                "CHECK (direction IN ('incoming','outgoing'))"
        )
    )

    // Миграция v4 → v5: file-backed медиа (DESIGN-storage-v5-file-media.md). SQLite не
    // умеет ALTER DROP NOT NULL, поэтому таблица пересоздаётся: data становится nullable,
    // добавляются path/size_bytes/chunk_sha256. Данные копируются; вынос блобов в файлы —
    // кодом при open() (migrateMediaChunksToFiles), идемпотентно.
    val MIGRATION_V5 = Migration(
        fromVersion = 4,
        toVersion = 5,
        description = "file-backed media_chunks: data nullable + path/size_bytes/chunk_sha256",
        statements = listOf(
            "ALTER TABLE media_chunks RENAME TO media_chunks_v4",
            "CREATE TABLE media_chunks (" +
                " media_id TEXT NOT NULL," +
                " chunk_index INTEGER NOT NULL," +
                " data BLOB," + // nullable с v5: содержимое в файле
                " received_at_ms INTEGER NOT NULL," +
                " path TEXT," +
                " size_bytes INTEGER," +
                " chunk_sha256 TEXT," +
                " PRIMARY KEY (media_id, chunk_index))",
            "INSERT INTO media_chunks (media_id, chunk_index, data, received_at_ms) " +
                "SELECT media_id, chunk_index, data, received_at_ms FROM media_chunks_v4",
            "DROP TABLE media_chunks_v4"
        )
    )

    // Миграция v5 → v6: причина и прогресс паузы оверлея в записи передачи (§Ф5).
    // Пауза переживает рестарт процесса: без колонок она восстановилась бы как
    // обычная приёмная передача без причины. Существующие записи — без паузы.
    val MIGRATION_V6 = Migration(
        fromVersion = 5,
        toVersion = 6,
        description = "media_transfers: причина и прогресс паузы оверлея (Ф5)",
        statements = listOf(
            "ALTER TABLE media_transfers ADD COLUMN pause_reason TEXT",
            "ALTER TABLE media_transfers ADD COLUMN pause_received_chunks INTEGER"
        )
    )

    // Все миграции по порядку применения; ход только вперёд.
    val MIGRATIONS: List<Migration> =
        listOf(INITIAL_MIGRATION, MIGRATION_V2, MIGRATION_V3, MIGRATION_V4, MIGRATION_V5, MIGRATION_V6)

    // Шаги, нужные поверх версии from (null — хранилище пустое, считаем 0).
    fun pendingFrom(from: Int?): List<Migration> {
        val start = from ?: 0
        return MIGRATIONS.filter { it.fromVersion >= start }.sortedBy { it.fromVersion }
    }
}

// Исполнитель операторов миграции. В продакшене — SQLDelight/SQLite,
// в памяти и тестах — запись выполненных операторов.
fun interface StatementExecutor {
    fun execute(statement: String)

    // Шаг миграции выполняется атомарно (storage-schema §1): при ошибке все
    // операторы шага откатываются, версия не двигается. Базовая реализация
    // отката не умеет — продакшн-executor переопределяет на своей транзакции.
    fun transaction(block: () -> Unit) {
        block()
    }
}

// Применяет миграции схемы только вперёд (storage-schema section 1).
// Любой разрыв цепочки или понижение версии -> MigrationFailed (C7).
class MigrationRunner(
    private val versionStore: SchemaVersionStore,
    private val executor: StatementExecutor,
    private val migrations: List<Migration> = StorageSchema.MIGRATIONS
) {

    // Доводит схему хранилища до StorageSchema.CURRENT_VERSION.
    // Пустое хранилище получает начальную схему; актуальная версия — no-op.
    fun migrate(): DomainResult<Int> {
        val current = versionStore.read()

        if (current != null && current > StorageSchema.CURRENT_VERSION) {
            return DomainResult.Error(
                CoreError.Storage.MigrationFailed(
                    "версия схемы хранилища $current новее поддерживаемой " +
                        "${StorageSchema.CURRENT_VERSION}; понижение не поддерживается"
                )
            )
        }

        var expected = current ?: 0
        val steps = migrations.filter { it.fromVersion >= expected }.sortedBy { it.fromVersion }

        for (step in steps) {
            if (step.fromVersion != expected || step.toVersion <= step.fromVersion) {
                return DomainResult.Error(
                    CoreError.Storage.MigrationFailed(
                        "разрыв цепочки миграций на шаге ${step.fromVersion}->${step.toVersion}, " +
                            "ожидался шаг из $expected"
                    )
                )
            }
            // Шаг целиком в транзакции: провал откатывает операторы шага (§1 спеки).
            try {
                executor.transaction {
                    for (statement in step.statements) {
                        executor.execute(statement)
                    }
                    versionStore.write(step.toVersion)
                }
            } catch (cancellation: CancellationException) {
                // Отмена корутинки не превращается в отказ миграции (прецедент
                // passGuarded в OutboxRetryLoop): иначе open() внутри scope
                // перестаёт отменяться.
                throw cancellation
            } catch (e: Throwable) {
                return DomainResult.Error(
                    CoreError.Storage.MigrationFailed(
                        "шаг ${step.fromVersion}->${step.toVersion} упал: ${e.message}"
                    )
                )
            }
            expected = step.toVersion
        }

        if (expected != StorageSchema.CURRENT_VERSION) {
            return DomainResult.Error(
                CoreError.Storage.MigrationFailed(
                    "цепочка миграций не доводит схему до ${StorageSchema.CURRENT_VERSION}, " +
                        "останов на $expected"
                )
            )
        }

        return DomainResult.Success(expected)
    }
}
