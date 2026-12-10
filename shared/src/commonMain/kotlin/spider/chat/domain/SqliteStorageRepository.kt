package spider.chat.domain

import app.cash.sqldelight.db.SqlDriver

// Продакшн-реализация StorageRepository поверх SQLite (SQLDelight SqlDriver) — F-26.
// Дублирует семантику InMemoryStorageRepository один в один (тест-двойник остаётся):
// дедуп по PK (author_key, seq) по C1, водяной знак/высший seq/якорь головы цепочки
// персистентны (таблица log_marks, миграция v3) и переживают рестарт и прюнинг,
// знаки вытесненных записей — в prune_tombstones. Шифрования покоя нет —
// locked=false, unlock()=Unsupported (никогда молча «в открытом виде», C6).
class SqliteStorageRepository(
    private val driver: SqlDriver,
    // Каталог file-backed медиа (v5); null — только in-memory образ без файлов (тесты).
    private val mediaDir: String? = null
) : StorageRepository {

    private val versionStore = SqliteSchemaVersionStore(driver)
    private val executor = SqliteStatementExecutor(driver)
    private val runner = MigrationRunner(versionStore, executor)

    override val schemaVersion: Int? get() = versionStore.read()

    override fun open(): DomainResult<Int> {
        // Конкурентный доступ (несколько соединений/процессов на одном файле): busy_timeout
        // заставляет писателя ждать, а не падать SQLITE_BUSY; WAL позволяет читать во время
        // записи. Находка аудита 2026-11-26 (SQLITE_BUSY под гонкой писателей) — закрыта здесь.
        driver.pragma("PRAGMA busy_timeout = 5000")
        driver.pragma("PRAGMA journal_mode = WAL")
        // FK объявлены в схеме и включаются per connection: на JVM — через Properties
        // фабрики драйверов (fileSqlDriver/inMemorySqlDriver, foreign_keys=true), на Android —
        // в onConfigure. Одного driver.pragma здесь было недостаточно: JdbcDriver закрывает
        // соединение после execute вне транзакции, и следующая запись шла по новому
        // соединению с FK=OFF. Страховка на случай фабрики без pragma:
        driver.pragma("PRAGMA foreign_keys = ON")
        // Записи комнат (envelopes, room_state, outbox) и устройства (devices.identity_id)
        // получают родителя через upsert в точках записи (ensureRoom / saveIdentity до
        // saveDevice), поэтому поведение совпадает с in-memory двойником, который FK не
        // проверяет, — паритет доказан StorageFkParityTest на обоих envs.
        val result = runner.migrate()
        if (result is DomainResult.Error) return result
        // Ремонт схемы для запечатанных БД, созданных сборками с неполной цепочкой
        // миграций: schema_version говорит «актуально», а часть таблиц/колонок
        // отсутствует (дефект D2, A7-call-e2e-2026-12-07: no such table: media_transfers).
        // Идемпотентно: IF NOT EXISTS / проверка pragma table_info перед ALTER.
        try {
            repairMissingSchema()
        } catch (e: Exception) {
            return DomainResult.Error(
                CoreError.Storage.MigrationFailed("ремонт схемы не удался: ${e.message}")
            )
        }
        // v5: вынос inline-чанков в файлы (идемпотентно; частично мигрированная БД
        // догоняется здесь же, а не принимается за полную).
        if (mediaDir != null && versionStore.read() == StorageSchema.CURRENT_VERSION) {
            migrateMediaChunksToFiles()
            collectOrphanMediaFiles()
        }
        return result
    }

    // --- Ремонт схемы (D2): догоняет запечатанную БД до актуальной схемы ---
    // Полные определения таблиц по состоянию на CURRENT_VERSION; применяются только
    // отсутствующие. Колонки, добавленные миграциями v4–v6, добавляются точечно.
    private fun repairMissingSchema() {
        val existing = driver.query(
            "SELECT name FROM sqlite_master WHERE type = 'table'"
        ) { c -> buildList { while (c.next().value) add(c.getString(0)!!) } }.toSet()
        executor.transaction {
            for ((table, ddl) in REQUIRED_TABLES) {
                if (table !in existing) driver.exec(ddl)
            }
            ensureColumn("media_transfers", "direction",
                "ALTER TABLE media_transfers ADD COLUMN direction TEXT NOT NULL DEFAULT 'incoming' " +
                    "CHECK (direction IN ('incoming','outgoing'))")
            ensureColumn("media_transfers", "pause_reason",
                "ALTER TABLE media_transfers ADD COLUMN pause_reason TEXT")
            ensureColumn("media_transfers", "pause_received_chunks",
                "ALTER TABLE media_transfers ADD COLUMN pause_received_chunks INTEGER")
            ensureColumn("media_chunks", "path",
                "ALTER TABLE media_chunks ADD COLUMN path TEXT")
            ensureColumn("media_chunks", "size_bytes",
                "ALTER TABLE media_chunks ADD COLUMN size_bytes INTEGER")
            ensureColumn("media_chunks", "chunk_sha256",
                "ALTER TABLE media_chunks ADD COLUMN chunk_sha256 TEXT")
            for (index in REQUIRED_INDEXES) driver.exec(index)
        }
    }

    private fun ensureColumn(table: String, column: String, ddl: String) {
        val cols = driver.query("PRAGMA table_info($table)") { c ->
            buildList { while (c.next().value) add(c.getString(1)!!) }
        }
        if (column !in cols) driver.exec(ddl)
    }

    // --- v5 file-backed media ---
    private fun chunkPath(mediaId: String, chunkIndex: Int): String =
        "$mediaDir/media/$mediaId/$chunkIndex.bin"

    // Вынос inline data в файлы: файл пишется первым (tmp+rename), строка БД вторым
    // (data=NULL) — crash между ними даёт orphan-файл, а не потерю. Идемпотентно.
    private fun migrateMediaChunksToFiles() {
        val rows = driver.query(
            "SELECT media_id, chunk_index, data FROM media_chunks WHERE data IS NOT NULL AND path IS NULL"
        ) { c -> buildList { while (c.next().value) add(Triple(c.getString(0)!!, c.getLong(1)!!.toInt(), c.getBytes(2)!!)) } }
        for ((mediaId, chunkIndex, data) in rows) {
            val path = chunkPath(mediaId, chunkIndex)
            writeFileAtomic(path, data)
            val hash = RoomOpsCodec.bytesToHex(sha256Bytes(data))
            driver.exec(
                "UPDATE media_chunks SET path = ?, size_bytes = ?, chunk_sha256 = ?, data = NULL " +
                    "WHERE media_id = ? AND chunk_index = ?",
                5
            ) {
                bindString(0, path)
                bindLong(1, data.size.toLong())
                bindString(2, hash)
                bindString(3, mediaId)
                bindLong(4, chunkIndex.toLong())
            }
        }
    }

    // Orphan-файлы (записались, но строки БД нет) удаляются — иначе каталог растёт.
    private fun collectOrphanMediaFiles() {
        val dir = mediaDir ?: return
        val referenced = driver.query("SELECT path FROM media_chunks WHERE path IS NOT NULL") { c ->
            buildList { while (c.next().value) add(c.getString(0)!!) }
        }.toSet()
        for (rel in listFilesRecursive("$dir/media")) {
            val abs = "$dir/media/$rel"
            if (abs !in referenced) deleteRecursively(abs)
        }
    }

    // --- identities ---
    override fun saveIdentity(record: IdentityRecord) {
        driver.exec(
            "INSERT OR REPLACE INTO identities (identity_id, seed_phrase, created_at_ms) VALUES (?, ?, ?)",
            3
        ) {
            bindString(0, record.identityIdHex)
            bindString(1, record.seedPhrase)
            bindLong(2, record.createdAtMs)
        }
    }

    override fun identity(identityIdHex: String): IdentityRecord? =
        driver.query(
            "SELECT identity_id, seed_phrase, created_at_ms FROM identities WHERE identity_id = ?",
            1, { bindString(0, identityIdHex) }
        ) { c ->
            if (!c.next().value) return@query null
            IdentityRecord(c.getString(0)!!, c.getString(1)!!, c.getLong(2)!!)
        }

    override fun identities(): List<IdentityRecord> =
        driver.query("SELECT identity_id, seed_phrase, created_at_ms FROM identities ORDER BY created_at_ms") { c ->
            buildList {
                while (c.next().value) add(IdentityRecord(c.getString(0)!!, c.getString(1)!!, c.getLong(2)!!))
            }
        }

    override fun deleteIdentity(identityIdHex: String) {
        driver.exec("DELETE FROM devices WHERE identity_id = ?", 1) { bindString(0, identityIdHex) }
        driver.exec("DELETE FROM identities WHERE identity_id = ?", 1) { bindString(0, identityIdHex) }
    }

    // --- devices ---
    override fun saveDevice(record: DeviceRecord) {
        driver.exec(
            "INSERT OR REPLACE INTO devices (device_key, identity_id, role, added_at_ms, label) VALUES (?, ?, ?, ?, ?)",
            5
        ) {
            bindString(0, record.deviceKeyHex)
            bindString(1, record.identityIdHex)
            bindString(2, record.role.name.lowercase())
            bindLong(3, record.addedAtMs)
            bindString(4, record.label)
        }
    }

    private fun deviceFrom(c: app.cash.sqldelight.db.SqlCursor): DeviceRecord = DeviceRecord(
        deviceKeyHex = c.getString(0)!!,
        identityIdHex = c.getString(1)!!,
        role = if (c.getString(2)!! == "primary") DeviceRole.PRIMARY else DeviceRole.LINKED,
        addedAtMs = c.getLong(3)!!,
        label = c.getString(4)
    )

    override fun device(deviceKeyHex: String): DeviceRecord? =
        driver.query(
            "SELECT device_key, identity_id, role, added_at_ms, label FROM devices WHERE device_key = ?",
            1, { bindString(0, deviceKeyHex) }
        ) { c -> if (!c.next().value) null else deviceFrom(c) }

    override fun devicesOf(identityIdHex: String): List<DeviceRecord> =
        driver.query(
            "SELECT device_key, identity_id, role, added_at_ms, label FROM devices WHERE identity_id = ? ORDER BY added_at_ms",
            1, { bindString(0, identityIdHex) }
        ) { c -> buildList { while (c.next().value) add(deviceFrom(c)) } }

    // --- rooms ---
    override fun saveRoom(record: RoomRecord) {
        driver.exec(
            "INSERT OR REPLACE INTO rooms (room_id, created_at_ms, meta_json) VALUES (?, ?, ?)",
            3
        ) {
            bindString(0, record.roomIdHex)
            bindLong(1, record.createdAtMs)
            bindString(2, record.metaJson)
        }
    }

    // Upsert родительской комнаты до первой записи (FK=ON, A3-FK): INSERT OR IGNORE —
    // существующая комната (созданная saveRoom) не перезаписывается. createdAtMs — из
    // записи-источника; для room_state — максимум timestamp_ms конвертов комнаты (0 если их нет).
    private fun ensureRoom(roomIdHex: String, createdAtMs: Long) {
        driver.exec(
            "INSERT OR IGNORE INTO rooms (room_id, created_at_ms, meta_json) VALUES (?, ?, NULL)",
            2
        ) {
            bindString(0, roomIdHex)
            bindLong(1, createdAtMs)
        }
    }

    override fun room(roomIdHex: String): RoomRecord? =
        driver.query(
            "SELECT room_id, created_at_ms, meta_json FROM rooms WHERE room_id = ?",
            1, { bindString(0, roomIdHex) }
        ) { c -> if (!c.next().value) null else RoomRecord(c.getString(0)!!, c.getLong(1)!!, c.getString(2)) }

    override fun rooms(): List<RoomRecord> =
        driver.query("SELECT room_id, created_at_ms, meta_json FROM rooms ORDER BY created_at_ms") { c ->
            buildList { while (c.next().value) add(RoomRecord(c.getString(0)!!, c.getLong(1)!!, c.getString(2))) }
        }

    // --- envelopes ---
    private fun envelopeFrom(c: app.cash.sqldelight.db.SqlCursor): StoredEnvelope = StoredEnvelope(
        authorKeyHex = c.getString(0)!!,
        seq = c.getLong(1)!!,
        version = c.getLong(2)!!.toInt(),
        typeCode = c.getLong(3)!!.toInt(),
        roomIdHex = c.getString(4)!!,
        prevHashHex = c.getString(5)!!,
        timestampMs = c.getLong(6)!!,
        payloadBytes = c.getBytes(7)!!,
        signatureHex = c.getString(8)!!,
        rawBytes = c.getBytes(9)!!
    )

    private val envelopeCols =
        "author_key, seq, version, type, room_id, prev_hash, timestamp_ms, payload, signature, raw"

    override fun appendEnvelope(record: StoredEnvelope): EnvelopeAppend {
        // Дедуп check-then-insert обязан быть атомарным: под гонкой двух писателей на одной
        // паре (author_key, seq) оба проходили SELECT, и проигравший получал сырой
        // PRIMARY KEY violation вместо чистого Duplicate/Rejected (находка аудита 2026-11-27).
        // Вся проверка+вставка — в одной транзакции: писатели сериализуются, второй SELECT
        // видит уже закоммиченную запись.
        return executor.transactionWithResult {
            appendEnvelopeTx(record)
        }
    }

    private fun appendEnvelopeTx(record: StoredEnvelope): EnvelopeAppend {
        // Транзакция начинается как deferred (читательская); апгрейд до write при INSERT
        // давал SQLITE_BUSY без ожидания. No-op write сразу берёт write-lock —
        // busy_timeout then ждёт, а не падает.
        driver.exec("UPDATE schema_version SET version = version WHERE 0")
        driver.query(
            "SELECT $envelopeCols FROM envelopes WHERE author_key = ? AND seq = ?",
            2, { bindString(0, record.authorKeyHex); bindLong(1, record.seq) }
        ) { c -> if (c.next().value) envelopeFrom(c) else null }.let { previous ->
            if (previous != null) {
                return if (previous.rawBytes.contentEquals(record.rawBytes)) {
                    EnvelopeAppend.Duplicate(previous)
                } else {
                    EnvelopeAppend.Rejected(
                        CoreError.Protocol.ReplayDetected("конфликт (author_key, seq) с иным содержимым")
                    )
                }
            }
        }
        // FK=ON: комната-источник записи создаётся до вставки (A3-FK).
        ensureRoom(record.roomIdHex, record.timestampMs)
        // Знак вытесненной записи: дедуп по C1 переживает прюнинг.
        driver.query(
            "SELECT raw_hash FROM prune_tombstones WHERE author_key = ? AND seq = ?",
            2, { bindString(0, record.authorKeyHex); bindLong(1, record.seq) }
        ) { c -> if (c.next().value) c.getBytes(0) else null }.let { hash ->
            if (hash != null) {
                return if (hash.contentEquals(sha256Bytes(record.rawBytes))) {
                    EnvelopeAppend.Duplicate(record)
                } else {
                    EnvelopeAppend.Rejected(
                        CoreError.Protocol.ReplayDetected(
                            "конфликт (author_key, seq) с иным содержимым после прюнинга"
                        )
                    )
                }
            }
        }
        driver.exec(
            "INSERT INTO envelopes ($envelopeCols) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            10
        ) {
            bindString(0, record.authorKeyHex)
            bindLong(1, record.seq)
            bindLong(2, record.version.toLong())
            bindLong(3, record.typeCode.toLong())
            bindString(4, record.roomIdHex)
            bindString(5, record.prevHashHex)
            bindLong(6, record.timestampMs)
            bindBytes(7, record.payloadBytes)
            bindString(8, record.signatureHex)
            bindBytes(9, record.rawBytes)
        }
        advanceMarks(record)
        return EnvelopeAppend.Appended(record)
    }

    // Водяной знак/высший seq/якорь — в log_marks (переживают рестарт и прюнинг).
    private fun marksOf(authorKeyHex: String): Triple<Long, Long, ByteArray>? =
        driver.query(
            "SELECT last_have, highest_seq, anchor FROM log_marks WHERE author_key = ?",
            1, { bindString(0, authorKeyHex) }
        ) { c -> if (c.next().value) Triple(c.getLong(0)!!, c.getLong(1)!!, c.getBytes(2)!!) else null }

    private fun advanceMarks(record: StoredEnvelope) {
        val author = record.authorKeyHex
        val marks = marksOf(author)
        val base = marks?.first ?: record.seq
        var lastHave = marks?.first ?: record.seq
        // Продвижение по непрерывной цепочке от базы — ОДНИМ агрегирующим запросом
        // (находка аудита D2, 2026-11-27): раньше был перебор по одному SELECT на шаг,
        // и append, закрывающий разрыв в длинной цепочке, держал write-lock транзакции
        // на O(N) запросов. Конец цепочки = (первый отсутствующий seq > lastHave) - 1;
        // кандидаты — lastHave+1 и seq+1 для каждой записи с seq >= lastHave, из них
        // отсутствующие в envelopes; минимум отсутствующего минус 1 и есть новый знак.
        val runEnd = driver.query(
            "SELECT MIN(c) - 1 FROM (" +
                "SELECT ? + 1 AS c UNION SELECT seq + 1 FROM envelopes WHERE author_key = ? AND seq >= ?" +
                ") WHERE c NOT IN (SELECT seq FROM envelopes WHERE author_key = ?)",
            4,
            {
                bindLong(0, lastHave + 1)
                bindString(1, author)
                bindLong(2, lastHave)
                bindString(3, author)
            }
        ) { c -> if (c.next().value) c.getLong(0) else null }
        lastHave = maxOf(lastHave, runEnd ?: lastHave)
        val headSeq = marks?.second ?: Long.MIN_VALUE
        val highest = maxOf(headSeq, record.seq)
        // Якорь — по max seq, а не по прибытию (A3-S01): out-of-order докачка не откатывает голову.
        val anchor = if (record.seq >= headSeq) {
            // runCatching как у in-memory: фикстуры с невалидным hex не роняют append,
            // якорь тогда не обновляется.
            runCatching {
                sha256Bytes(
                    Envelope.canonicalBytes(
                        Envelope(
                            version = record.version,
                            type = record.typeCode,
                            roomId = RoomOpsCodec.hexToBytes(record.roomIdHex),
                            authorKey = RoomOpsCodec.hexToBytes(record.authorKeyHex),
                            seq = record.seq,
                            prevHash = RoomOpsCodec.hexToBytes(record.prevHashHex),
                            timestampMs = record.timestampMs,
                            payload = record.payloadBytes,
                            signature = ByteArray(Envelope.SIGNATURE_SIZE)
                        )
                    )
                )
            }.getOrDefault(marks?.third ?: ByteArray(0))
        } else {
            marks?.third ?: ByteArray(0)
        }
        driver.exec(
            "INSERT OR REPLACE INTO log_marks (author_key, last_have, highest_seq, anchor) VALUES (?, ?, ?, ?)",
            4
        ) {
            bindString(0, author)
            bindLong(1, lastHave)
            bindLong(2, highest)
            bindBytes(3, anchor)
        }
        // База знака не меняется (первая запись автора задаёт базу).
        if (marks == null) {
            driver.exec(
                "UPDATE log_marks SET last_have = ? WHERE author_key = ?",
                2
            ) { bindLong(0, base); bindString(1, author) }
        }
    }

    override fun envelope(authorKeyHex: String, seq: Long): StoredEnvelope? =
        driver.query(
            "SELECT $envelopeCols FROM envelopes WHERE author_key = ? AND seq = ?",
            2, { bindString(0, authorKeyHex); bindLong(1, seq) }
        ) { c -> if (c.next().value) envelopeFrom(c) else null }

    override fun envelopesOfRoom(roomIdHex: String): List<StoredEnvelope> =
        driver.query(
            "SELECT $envelopeCols FROM envelopes WHERE room_id = ? ORDER BY timestamp_ms, author_key, seq",
            1, { bindString(0, roomIdHex) }
        ) { c -> buildList { while (c.next().value) add(envelopeFrom(c)) } }

    override fun lastHaveOf(authorKeyHex: String): Long? = marksOf(authorKeyHex)?.first

    override fun lastSeqOf(authorKeyHex: String): Long? =
        marksOf(authorKeyHex)?.second
            ?: driver.query(
                "SELECT MAX(seq) FROM envelopes WHERE author_key = ?",
                1, { bindString(0, authorKeyHex) }
            ) { c -> if (c.next().value) c.getLong(0) else null }

    override fun lastCanonicalHashOf(authorKeyHex: String): ByteArray? = marksOf(authorKeyHex)?.third

    override fun pruneDelivered(policy: RetentionPolicy, nowMs: Long): PruneReport {
        var removed = 0
        var removedByAge = 0
        var removedByCount = 0
        val ageCutoff = nowMs - (policy.maxAgeMs ?: Long.MAX_VALUE)

        // Авторы — в порядке первого появления в envelopes (как groupBy у in-memory
        // двойника по порядку вставки): иначе наборы выживших знаков расходились бы
        // между реализациями (находка аудита D1, 2026-11-27).
        val authors = driver.query(
            "SELECT author_key FROM envelopes GROUP BY author_key ORDER BY MIN(rowid)"
        ) { c ->
            buildList { while (c.next().value) add(c.getString(0)!!) }
        }
        for (author in authors) {
            val watermark = lastHaveOf(author) ?: continue
            val delivered = driver.query(
                "SELECT seq, timestamp_ms, raw FROM envelopes WHERE author_key = ? AND seq <= ? ORDER BY seq DESC",
                2, { bindString(0, author); bindLong(1, watermark) }
            ) { c -> buildList { while (c.next().value) add(Triple(c.getLong(0)!!, c.getLong(1)!!, c.getBytes(2)!!)) } }
            val keep = delivered.take(policy.maxDeliveredPerAuthor).map { it.first }.toSet()
            val toRemove = delivered.filter { it.first !in keep || it.second < ageCutoff }
            // Знаки вытесненных пишем по возрастанию seq (FIFO свежих при переполнении).
            for ((seq, ts, raw) in toRemove.sortedBy { it.first }) {
                driver.exec(
                    "INSERT OR REPLACE INTO prune_tombstones (author_key, seq, raw_hash) VALUES (?, ?, ?)",
                    3
                ) { bindString(0, author); bindLong(1, seq); bindBytes(2, sha256Bytes(raw)) }
                driver.exec(
                    "DELETE FROM envelopes WHERE author_key = ? AND seq = ?",
                    2
                ) { bindString(0, author); bindLong(1, seq) }
                removed++
                if (ts < ageCutoff) removedByAge++ else removedByCount++
            }
            // Ёмкость знаков: FIFO по порядку вставки знака (rowid), один в один с
            // LinkedHashMap in-memory двойника — до D1 здесь был ORDER BY seq, и при
            // двух+ авторах выживали другие знаки, чем в InMemory (находка аудита D1).
            driver.exec(
                "DELETE FROM prune_tombstones WHERE (author_key, seq) IN (" +
                    "SELECT author_key, seq FROM prune_tombstones ORDER BY rowid ASC LIMIT " +
                    "(SELECT MAX(COUNT(*) - ?, 0) FROM prune_tombstones))",
                1
            ) { bindLong(0, InMemoryStorageRepository.TOMBSTONE_CAPACITY.toLong()) }
        }
        return PruneReport(removed, removedByAge, removedByCount)
    }

    // --- room_state ---
    override fun roomState(roomIdHex: String): RoomStateRecord? =
        driver.query(
            "SELECT room_id, state_json, last_applied FROM room_state WHERE room_id = ?",
            1, { bindString(0, roomIdHex) }
        ) { c ->
            if (!c.next().value) return@query null
            val la = c.getString(2)!!.split("#")
            RoomStateRecord(c.getString(0)!!, c.getString(1)!!, la[0], la[1].toLong())
        }

    override fun saveRoomState(record: RoomStateRecord) {
        // FK=ON: комната создаётся до первой записи состояния (A3-FK).
        val roomCreatedAt = driver.query(
            "SELECT MAX(timestamp_ms) FROM envelopes WHERE room_id = ?",
            1, { bindString(0, record.roomIdHex) }
        ) { c -> if (c.next().value) c.getLong(0) else null } ?: 0L
        ensureRoom(record.roomIdHex, roomCreatedAt)
        driver.exec(
            "INSERT OR REPLACE INTO room_state (room_id, state_json, last_applied) VALUES (?, ?, ?)",
            3
        ) {
            bindString(0, record.roomIdHex)
            bindString(1, record.stateJson)
            bindString(2, "${record.lastAppliedAuthorKeyHex}#${record.lastAppliedSeq}")
        }
    }

    // --- outbox ---
    private fun outboxFrom(c: app.cash.sqldelight.db.SqlCursor): OutboxEntry = OutboxEntry(
        id = c.getLong(0)!!,
        roomIdHex = c.getString(1)!!,
        envelopeRaw = c.getBytes(2)!!,
        state = OutboxState.valueOf(c.getString(3)!!.uppercase()),
        attempts = c.getLong(4)!!.toInt(),
        createdAtMs = c.getLong(5)!!,
        updatedAtMs = c.getLong(6)!!
    )

    private val outboxCols = "id, room_id, envelope_raw, state, attempts, created_at_ms, updated_at_ms"

    override fun enqueueOutbox(roomIdHex: String, envelopeRaw: ByteArray, nowMs: Long): Long {
        // FK=ON: комната создаётся до первой записи outbox (A3-FK).
        ensureRoom(roomIdHex, nowMs)
        driver.exec(
            "INSERT INTO outbox (room_id, envelope_raw, state, attempts, created_at_ms, updated_at_ms) " +
                "VALUES (?, ?, 'pending', 0, ?, ?)",
            4
        ) {
            bindString(0, roomIdHex)
            bindBytes(1, envelopeRaw)
            bindLong(2, nowMs)
            bindLong(3, nowMs)
        }
        // last_insert_rowid() привязан к соединению — на новом соединении вернёт 0,
        // поэтому id берём как MAX(id) (домен однопоточный).
        return driver.query("SELECT MAX(id) FROM outbox") { c -> c.next().value; c.getLong(0)!! }
    }

    override fun outboxEntry(id: Long): OutboxEntry? =
        driver.query(
            "SELECT $outboxCols FROM outbox WHERE id = ?",
            1, { bindLong(0, id) }
        ) { c -> if (c.next().value) outboxFrom(c) else null }

    override fun outboxByState(state: OutboxState): List<OutboxEntry> =
        driver.query(
            "SELECT $outboxCols FROM outbox WHERE state = ? ORDER BY id",
            1, { bindString(0, state.name.lowercase()) }
        ) { c -> buildList { while (c.next().value) add(outboxFrom(c)) } }

    override fun updateOutboxState(id: Long, state: OutboxState, nowMs: Long) {
        driver.exec(
            "UPDATE outbox SET state = ?, updated_at_ms = ? WHERE id = ?",
            3
        ) { bindString(0, state.name.lowercase()); bindLong(1, nowMs); bindLong(2, id) }
    }

    override fun bumpOutboxAttempts(id: Long, nowMs: Long) {
        driver.exec(
            "UPDATE outbox SET attempts = attempts + 1, updated_at_ms = ? WHERE id = ?",
            2
        ) { bindLong(0, nowMs); bindLong(1, id) }
    }

    override fun restoreInterrupted(id: Long): Boolean {
        driver.exec(
            "UPDATE outbox SET state = 'pending' WHERE id = ? AND state = 'sending'",
            1
        ) { bindLong(0, id) }
        return outboxEntry(id)?.state == OutboxState.PENDING
    }

    override fun requeueFailed(id: Long, nowMs: Long): Boolean {
        driver.exec(
            "UPDATE outbox SET state = 'pending', attempts = 0, updated_at_ms = ? WHERE id = ? AND state = 'failed'",
            2
        ) { bindLong(0, nowMs); bindLong(1, id) }
        return outboxEntry(id)?.let { it.state == OutboxState.PENDING && it.attempts == 0 } == true
    }

    // --- media_chunks (v5 file-backed) ---
    override fun saveMediaChunk(record: MediaChunkRecord) {
        val data = record.dataBytes
        if (data != null && mediaDir != null) {
            // v5: содержимое — в файл (tmp+rename), в БД — метаданные + sha256.
            val path = chunkPath(record.mediaId, record.chunkIndex)
            writeFileAtomic(path, data)
            driver.exec(
                "INSERT OR REPLACE INTO media_chunks (media_id, chunk_index, data, received_at_ms, path, size_bytes, chunk_sha256) " +
                    "VALUES (?, ?, NULL, ?, ?, ?, ?)",
                7
            ) {
                bindString(0, record.mediaId)
                bindLong(1, record.chunkIndex.toLong())
                bindLong(2, record.receivedAtMs)
                bindString(3, path)
                bindLong(4, data.size.toLong())
                bindString(5, RoomOpsCodec.bytesToHex(sha256Bytes(data)))
            }
        } else {
            driver.exec(
                "INSERT OR REPLACE INTO media_chunks (media_id, chunk_index, data, received_at_ms, path, size_bytes, chunk_sha256) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                7
            ) {
                bindString(0, record.mediaId)
                bindLong(1, record.chunkIndex.toLong())
                bindBytes(2, data)
                bindLong(3, record.receivedAtMs)
                bindString(4, record.path)
                bindLong(5, record.sizeBytes.toLong())
                bindString(6, record.chunkSha256Hex)
            }
        }
    }

    override fun mediaChunksOf(mediaId: String): List<MediaChunkRecord> =
        driver.query(
            "SELECT media_id, chunk_index, data, received_at_ms, path, size_bytes, chunk_sha256 " +
                "FROM media_chunks WHERE media_id = ? ORDER BY chunk_index",
            1, { bindString(0, mediaId) }
        ) { c ->
            buildList {
                while (c.next().value) {
                    add(
                        MediaChunkRecord(
                            mediaId = c.getString(0)!!,
                            chunkIndex = c.getLong(1)!!.toInt(),
                            dataBytes = c.getBytes(2),
                            receivedAtMs = c.getLong(3)!!,
                            path = c.getString(4),
                            sizeBytes = c.getLong(5)?.toInt() ?: 0,
                            chunkSha256Hex = c.getString(6)
                        )
                    )
                }
            }
        }

    // v5: чтение чанка из файла со сверкой sha256; несовпадение/отсутствие — null (докачка).
    override fun mediaChunkData(mediaId: String, chunkIndex: Int): ByteArray? {
        val rec = mediaChunksOf(mediaId).firstOrNull { it.chunkIndex == chunkIndex } ?: return null
        rec.dataBytes?.let { return it } // in-memory/переходное состояние
        val path = rec.path ?: return null
        val bytes = readFileBytes(path) ?: return null
        val expected = rec.chunkSha256Hex ?: return bytes
        return if (RoomOpsCodec.bytesToHex(sha256Bytes(bytes)) == expected) bytes else null
    }

    // --- voice_messages ---
    private fun voiceFrom(c: app.cash.sqldelight.db.SqlCursor): VoiceMessageRecord = VoiceMessageRecord(
        messageId = c.getString(0)!!,
        transferId = c.getString(1)!!,
        chunkIndex = c.getLong(2)!!.toInt(),
        sizeBytes = c.getLong(3)!!.toInt(),
        durationMs = c.getLong(4)!!,
        path = c.getString(5)!!,
        status = MediaStatus.fromName(c.getString(6)!!)!!,
        createdAtMs = c.getLong(7)!!
    )

    private val voiceCols =
        "message_id, transfer_id, chunk_index, size_bytes, duration_ms, path, status, created_at_ms"

    override fun saveVoiceMessage(record: VoiceMessageRecord) {
        driver.exec(
            "INSERT OR REPLACE INTO voice_messages ($voiceCols) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            8
        ) {
            bindString(0, record.messageId)
            bindString(1, record.transferId)
            bindLong(2, record.chunkIndex.toLong())
            bindLong(3, record.sizeBytes.toLong())
            bindLong(4, record.durationMs)
            bindString(5, record.path)
            bindString(6, record.status.name.lowercase()) // CHECK в схеме в нижнем регистре
            bindLong(7, record.createdAtMs)
        }
    }

    override fun voiceMessage(messageId: String): VoiceMessageRecord? =
        driver.query(
            "SELECT $voiceCols FROM voice_messages WHERE message_id = ?",
            1, { bindString(0, messageId) }
        ) { c -> if (c.next().value) voiceFrom(c) else null }

    override fun voiceMessagesOf(transferId: String): List<VoiceMessageRecord> =
        driver.query(
            "SELECT $voiceCols FROM voice_messages WHERE transfer_id = ? ORDER BY chunk_index",
            1, { bindString(0, transferId) }
        ) { c -> buildList { while (c.next().value) add(voiceFrom(c)) } }

    override fun voiceMessagesByStatus(status: MediaStatus): List<VoiceMessageRecord> =
        driver.query(
            "SELECT $voiceCols FROM voice_messages WHERE status = ? ORDER BY created_at_ms",
            1, { bindString(0, status.name.lowercase()) }
        ) { c -> buildList { while (c.next().value) add(voiceFrom(c)) } }

    // --- media_transfers ---
    private fun transferFrom(c: app.cash.sqldelight.db.SqlCursor): MediaTransferRecord = MediaTransferRecord(
        transferId = c.getString(0)!!,
        mediaId = c.getString(1)!!,
        totalSizeBytes = c.getLong(2)!!,
        totalChunks = c.getLong(3)!!.toInt(),
        receivedChunks = c.getLong(4)!!.toInt(),
        status = MediaStatus.fromName(c.getString(5)!!)!!,
        createdAtMs = c.getLong(6)!!,
        updatedAtMs = c.getLong(7)!!,
        direction = if (c.getString(8)!! == "outgoing") TransferDirection.OUTGOING else TransferDirection.INCOMING,
        pauseReason = c.getString(9)?.let { name ->
            runCatching { TransferInterrupt.valueOf(name) }.getOrNull()
        },
        pauseReceivedChunks = c.getLong(10)?.toInt()
    )

    private val transferCols =
        "transfer_id, media_id, total_size_bytes, total_chunks, received_chunks, status, created_at_ms, updated_at_ms, direction, pause_reason, pause_received_chunks"

    override fun saveMediaTransfer(record: MediaTransferRecord) {
        driver.exec(
            "INSERT OR REPLACE INTO media_transfers ($transferCols) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            11
        ) {
            bindString(0, record.transferId)
            bindString(1, record.mediaId)
            bindLong(2, record.totalSizeBytes)
            bindLong(3, record.totalChunks.toLong())
            bindLong(4, record.receivedChunks.toLong())
            bindString(5, record.status.name.lowercase()) // CHECK в схеме в нижнем регистре
            bindLong(6, record.createdAtMs)
            bindLong(7, record.updatedAtMs)
            bindString(8, record.direction.name.lowercase())
            // Пауза оверлея (v6): причина вариантом таксономии, прогресс на её момент.
            bindString(9, record.pauseReason?.name)
            bindLong(10, record.pauseReceivedChunks?.toLong())
        }
    }

    override fun mediaTransfer(transferId: String): MediaTransferRecord? =
        driver.query(
            "SELECT $transferCols FROM media_transfers WHERE transfer_id = ?",
            1, { bindString(0, transferId) }
        ) { c -> if (c.next().value) transferFrom(c) else null }

    override fun mediaTransfersByStatus(status: MediaStatus): List<MediaTransferRecord> =
        driver.query(
            "SELECT $transferCols FROM media_transfers WHERE status = ? ORDER BY created_at_ms",
            1, { bindString(0, status.name.lowercase()) }
        ) { c -> buildList { while (c.next().value) add(transferFrom(c)) } }

    // --- contacts ---
    override fun saveContact(record: ContactRecord) {
        driver.exec(
            "INSERT OR REPLACE INTO contacts (contact_key, display_name, added_at_ms) VALUES (?, ?, ?)",
            3
        ) {
            bindString(0, record.contactKeyHex)
            bindString(1, record.displayName)
            bindLong(2, record.addedAtMs)
        }
    }

    override fun contact(contactKeyHex: String): ContactRecord? =
        driver.query(
            "SELECT contact_key, display_name, added_at_ms FROM contacts WHERE contact_key = ?",
            1, { bindString(0, contactKeyHex) }
        ) { c -> if (!c.next().value) null else ContactRecord(c.getString(0)!!, c.getString(1), c.getLong(2)!!) }

    override fun contacts(): List<ContactRecord> =
        driver.query("SELECT contact_key, display_name, added_at_ms FROM contacts ORDER BY added_at_ms") { c ->
            buildList { while (c.next().value) add(ContactRecord(c.getString(0)!!, c.getString(1), c.getLong(2)!!)) }
        }

    // --- wipe / lock (C6) ---
    override fun wipeSecrets() {
        // FK=ON: сначала устройства (дети identities), потом сами личности.
        driver.exec("DELETE FROM devices")
        driver.exec("DELETE FROM identities")
        driver.exec("DELETE FROM contacts")
        // v5: wipe покрывает и файлы медиа.
        mediaDir?.let { deleteRecursively("$it/media") }
    }

    // Шифрования покоя в этой реализации нет — явный Unsupported, не молчаливое «в открытом виде».
    override val locked: Boolean get() = false
    override fun unlock(pin: String): StorageUnlock = StorageUnlock.Unsupported
    override fun lock() {}

    private companion object {
        // Полные определения таблиц по состоянию на CURRENT_VERSION (v6).
        // Применяются только отсутствующие (repairMissingSchema).
        val REQUIRED_TABLES: List<Pair<String, String>> = listOf(
            "identities" to
                "CREATE TABLE identities (" +
                "identity_id TEXT PRIMARY KEY," +
                " seed_phrase TEXT NOT NULL," +
                " created_at_ms INTEGER NOT NULL)",
            "devices" to
                "CREATE TABLE devices (" +
                "device_key TEXT PRIMARY KEY," +
                " identity_id TEXT NOT NULL REFERENCES identities(identity_id)," +
                " role TEXT NOT NULL CHECK (role IN ('primary','linked'))," +
                " added_at_ms INTEGER NOT NULL," +
                " label TEXT)",
            "rooms" to
                "CREATE TABLE rooms (" +
                "room_id TEXT PRIMARY KEY," +
                " created_at_ms INTEGER NOT NULL," +
                " meta_json TEXT)",
            "envelopes" to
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
            "room_state" to
                "CREATE TABLE room_state (" +
                "room_id TEXT NOT NULL REFERENCES rooms(room_id)," +
                " state_json TEXT NOT NULL," +
                " last_applied TEXT NOT NULL," +
                " PRIMARY KEY (room_id))",
            "outbox" to
                "CREATE TABLE outbox (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " room_id TEXT NOT NULL REFERENCES rooms(room_id)," +
                " envelope_raw BLOB NOT NULL," +
                " state TEXT NOT NULL CHECK (state IN ('pending','sending','sent','failed'))," +
                " attempts INTEGER NOT NULL DEFAULT 0," +
                " created_at_ms INTEGER NOT NULL," +
                " updated_at_ms INTEGER NOT NULL)",
            "media_chunks" to
                "CREATE TABLE media_chunks (" +
                "media_id TEXT NOT NULL," +
                " chunk_index INTEGER NOT NULL," +
                " data BLOB," +
                " received_at_ms INTEGER NOT NULL," +
                " path TEXT," +
                " size_bytes INTEGER," +
                " chunk_sha256 TEXT," +
                " PRIMARY KEY (media_id, chunk_index))",
            "contacts" to
                "CREATE TABLE contacts (" +
                "contact_key TEXT PRIMARY KEY," +
                " display_name TEXT," +
                " added_at_ms INTEGER NOT NULL)",
            "voice_messages" to
                "CREATE TABLE voice_messages (" +
                "message_id TEXT PRIMARY KEY," +
                " transfer_id TEXT NOT NULL," +
                " chunk_index INTEGER NOT NULL," +
                " size_bytes INTEGER NOT NULL," +
                " duration_ms INTEGER NOT NULL DEFAULT 0," +
                " path TEXT NOT NULL," +
                " status TEXT NOT NULL CHECK (status IN ('pending','receiving','received','failed','deleted'))," +
                " created_at_ms INTEGER NOT NULL)",
            "media_transfers" to
                "CREATE TABLE media_transfers (" +
                "transfer_id TEXT PRIMARY KEY," +
                " media_id TEXT NOT NULL," +
                " total_size_bytes INTEGER NOT NULL," +
                " total_chunks INTEGER NOT NULL," +
                " received_chunks INTEGER NOT NULL DEFAULT 0," +
                " status TEXT NOT NULL CHECK (status IN ('pending','receiving','received','failed','deleted'))," +
                " created_at_ms INTEGER NOT NULL," +
                " updated_at_ms INTEGER NOT NULL," +
                " direction TEXT NOT NULL DEFAULT 'incoming' CHECK (direction IN ('incoming','outgoing'))," +
                " pause_reason TEXT," +
                " pause_received_chunks INTEGER)",
            "log_marks" to
                "CREATE TABLE log_marks (" +
                " author_key TEXT PRIMARY KEY," +
                " last_have INTEGER NOT NULL," +
                " highest_seq INTEGER NOT NULL," +
                " anchor BLOB NOT NULL)",
            "prune_tombstones" to
                "CREATE TABLE prune_tombstones (" +
                " author_key TEXT NOT NULL," +
                " seq INTEGER NOT NULL," +
                " raw_hash BLOB NOT NULL," +
                " PRIMARY KEY (author_key, seq))"
        )

        val REQUIRED_INDEXES: List<String> = listOf(
            "CREATE INDEX IF NOT EXISTS idx_devices_identity ON devices(identity_id)",
            "CREATE INDEX IF NOT EXISTS idx_envelopes_room ON envelopes(room_id)",
            "CREATE INDEX IF NOT EXISTS idx_envelopes_room_ts ON envelopes(room_id, timestamp_ms, author_key, seq)",
            "CREATE INDEX IF NOT EXISTS idx_outbox_state ON outbox(state, id)",
            "CREATE INDEX IF NOT EXISTS idx_voice_messages_transfer ON voice_messages(transfer_id)",
            "CREATE INDEX IF NOT EXISTS idx_voice_messages_status ON voice_messages(status)",
            "CREATE INDEX IF NOT EXISTS idx_media_transfers_status ON media_transfers(status)"
        )
    }
}
