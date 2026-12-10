package spider.chat.domain

// Хранилище в памяти: реализация StorageRepository без движка SQL.
// Нужно для тестов домена и для платформенной сборки до подключения SQLDelight.
// Версия схемы ведётся тем же MigrationRunner, что и в продакшен-реализации,
// поэтому логика миграций вперёд проверяется одним и тем же кодом.

class InMemoryStorageRepository(
    // Стороннее хранилище версии (например, уже прожившая миграции база) — для тестов.
    externalVersionStore: SchemaVersionStore? = null
) : StorageRepository {

    // Версия схемы в памяти; null — open() ещё не применён.
    private var version: Int? = null

    private val versionStore: SchemaVersionStore = externalVersionStore ?: object : SchemaVersionStore {
        private var stored: Int? = null
        override fun read(): Int? = stored
        override fun write(version: Int) { stored = version }
    }

    // Выполненные операторы миграций — для проверок тестами.
    private val executedStatements = mutableListOf<String>()
    private val executor = StatementExecutor { statement -> executedStatements.add(statement) }

    private val runner = MigrationRunner(versionStore, executor)

    override val schemaVersion: Int? get() = version

    override fun open(): DomainResult<Int> {
        val result = runner.migrate()
        if (result is DomainResult.Error) return result
        version = (result as DomainResult.Success).value
        return result
    }

    fun executedMigrationStatements(): List<String> = executedStatements.toList()

    // --- identities ---
    private val identityMap = LinkedHashMap<String, IdentityRecord>()

    override fun saveIdentity(record: IdentityRecord) {
        identityMap[record.identityIdHex] = record
    }

    override fun identity(identityIdHex: String): IdentityRecord? = identityMap[identityIdHex]

    override fun identities(): List<IdentityRecord> =
        identityMap.values.sortedBy { it.createdAtMs }

    override fun deleteIdentity(identityIdHex: String) {
        identityMap.remove(identityIdHex)
        deviceMap.values.removeAll { it.identityIdHex == identityIdHex }
    }

    // --- devices ---
    private val deviceMap = LinkedHashMap<String, DeviceRecord>()

    override fun saveDevice(record: DeviceRecord) {
        deviceMap[record.deviceKeyHex] = record
    }

    override fun device(deviceKeyHex: String): DeviceRecord? = deviceMap[deviceKeyHex]

    override fun devicesOf(identityIdHex: String): List<DeviceRecord> =
        deviceMap.values.filter { it.identityIdHex == identityIdHex }.sortedBy { it.addedAtMs }

    // --- rooms ---
    private val roomMap = LinkedHashMap<String, RoomRecord>()

    override fun saveRoom(record: RoomRecord) {
        roomMap[record.roomIdHex] = record
    }

    // Зеркало ensureRoom SQLite-реализации (FK=ON, A3-FK): запись лога/outbox/состояния
    // создаёт комнату, если её ещё нет, — поведение совпадает с SQLite, а не расходится.
    // Существующая комната (saveRoom) не перезаписывается.
    private fun ensureRoom(roomIdHex: String, createdAtMs: Long) {
        if (roomIdHex !in roomMap) roomMap[roomIdHex] = RoomRecord(roomIdHex, createdAtMs, null)
    }

    override fun room(roomIdHex: String): RoomRecord? = roomMap[roomIdHex]

    override fun rooms(): List<RoomRecord> =
        roomMap.values.sortedBy { it.createdAtMs }

    // --- envelopes ---
    // Ключ PK по C1; raw хранится отдельно для сравнения содержимого при конфликте.
    // data class — иначе equals/hashCode по ссылке и дедуп по PK не найдёт запись.
    private data class EnvelopeKey(val authorKeyHex: String, val seq: Long)
    private val envelopeMap = LinkedHashMap<EnvelopeKey, StoredEnvelope>()

    // Водяной знак автора (last_have): монотонный, ведётся как в EnvelopeLog —
    // непрерывная цепочка от первой записи автора. Прюнинг его не меняет.
    private val lastHaveByAuthor = HashMap<String, Long>()

    // Самый высокий seq, когда-либо принятый от автора: монотонен, прюнингом не
    // понижается. Из него клиенты считают следующий исходящий seq — иначе после
    // вытеснения ВСЕХ записей автора счётчик сбросился бы в ноль и новая запись
    // коллизировала с парой (author_key, seq) по C1.
    private val highestSeqByAuthor = HashMap<String, Long>()

    // Хеш канонических байт последней записи автора — основа prev_hash его
    // следующей записи (§4 спеки). Переживает прюнинг: иначе отправка ломалась
    // бы о вытесненную предыдущую запись («prev_hash не найден»).
    private val lastCanonicalHashByAuthor = HashMap<String, ByteArray>()

    // Знаки вытесненных прюнингом записей (ключ -> хеш сырых байт): дедуп по паре
    // (author_key, seq) переживает ретеншн (F-z91, зеркало могильных знаков ядра),
    // иначе повтор доставленной записи воскресал бы в состоянии комнаты дублем.
    // Ёмкость как у ядра (MARK_TOMBSTONE_CAPACITY) — вытеснение старых знаков FIFO.
    private val pruneTombstones = object : LinkedHashMap<EnvelopeKey, ByteArray>() {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<EnvelopeKey, ByteArray>?
        ) = size > TOMBSTONE_CAPACITY
    }

    override fun appendEnvelope(record: StoredEnvelope): EnvelopeAppend {
        val key = EnvelopeKey(record.authorKeyHex, record.seq)
        val previous = envelopeMap[key]
        if (previous != null) {
            return if (previous.rawBytes.contentEquals(record.rawBytes)) {
                EnvelopeAppend.Duplicate(previous)
            } else {
                EnvelopeAppend.Rejected(
                    CoreError.Protocol.ReplayDetected(
                        "конфликт (author_key, seq) с иным содержимым"
                    )
                )
            }
        }
        // Запись вытеснена ретеншном, но знак помнит её содержимое: повтор тем же
        // содержимым — дубль без воскресания, иным — отказ по C1.
        pruneTombstones[key]?.let { hash ->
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
        ensureRoom(record.roomIdHex, record.timestampMs)
        envelopeMap[key] = record
        advanceWaterMark(record.authorKeyHex, record.seq)
        // Якорь головы цепочки — хеш записи с max seq автора, а не последней
        // прибывшей: докачка вне порядка (seq 5, потом seq 4) не должна откатывать
        // prev_hash следующей исходящей записи назад (находка аудита 2026-11-25).
        val headSeq = highestSeqByAuthor[record.authorKeyHex] ?: Long.MIN_VALUE
        highestSeqByAuthor[record.authorKeyHex] = maxOf(headSeq, record.seq)
        if (record.seq >= headSeq) {
            // Якорь считаем из полей записи, а не из сырых байт: канон —
            // чистая функция полей 1–9 (§4), и фикстуры/миграции с чужой упаковкой
            // байт якорь не теряют.
            runCatching {
                val canonical = Envelope.canonicalBytes(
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
                lastCanonicalHashByAuthor[record.authorKeyHex] = sha256Bytes(canonical)
            }
        }
        return EnvelopeAppend.Appended(record)
    }

    // Продвинуть водяной знак автора по непрерывной цепочке (как transport.rs):
    // первая запись задаёт базу, далее знак растёт только по contiguous цепочке.
    private fun advanceWaterMark(authorKeyHex: String, seq: Long) {
        if (!lastHaveByAuthor.containsKey(authorKeyHex)) {
            lastHaveByAuthor[authorKeyHex] = seq
        }
        var next = lastHaveByAuthor[authorKeyHex] ?: return
        while (envelopeMap.containsKey(EnvelopeKey(authorKeyHex, next + 1))) {
            next++
        }
        lastHaveByAuthor[authorKeyHex] = next
    }

    // Прюнинг доставленных записей лога (§2 спеки retention): семантика повторяет
    // EnvelopeLog.prune — только seq <= водяного знака, храним самые свежие,
    // старые удаляются по лимиту числа и возрасту.
    override fun pruneDelivered(policy: RetentionPolicy, nowMs: Long): PruneReport {
        var removed = 0
        var removedByAge = 0
        var removedByCount = 0
        val ageCutoff = nowMs - (policy.maxAgeMs ?: Long.MAX_VALUE)

        val byAuthor = envelopeMap.keys.groupBy { it.authorKeyHex }
        for ((_, keys) in byAuthor) {
            val watermark = lastHaveByAuthor[keys.first().authorKeyHex] ?: continue
            val delivered = keys.filter { it.seq <= watermark }.sortedByDescending { it.seq }
            val keepByCount = delivered.take(policy.maxDeliveredPerAuthor).toSet()
            val toRemove = delivered.filter { entry ->
                entry !in keepByCount ||
                    (envelopeMap[entry]?.timestampMs ?: Long.MIN_VALUE) < ageCutoff
            }
            // Знаки вытесненных пишем по возрастанию seq: при переполнении ёмкости
            // FIFO оставляет знаки самых свежих вытеснений, а не самых старых.
            for (entry in toRemove.sortedBy { it.seq }) {
                val ts = envelopeMap[entry]?.timestampMs ?: Long.MIN_VALUE
                // Знак вытесненной записи: дедуп по паре (author, seq) переживает
                // прюнинг, иначе повтор доставленной записи воскресает дублем.
                envelopeMap.remove(entry)?.let { gone ->
                    pruneTombstones[entry] = sha256Bytes(gone.rawBytes)
                }
                removed++
                if (ts < ageCutoff) removedByAge++ else removedByCount++
            }
        }
        return PruneReport(removed, removedByAge, removedByCount)
    }

    override fun envelope(authorKeyHex: String, seq: Long): StoredEnvelope? =
        envelopeMap[EnvelopeKey(authorKeyHex, seq)]

    override fun envelopesOfRoom(roomIdHex: String): List<StoredEnvelope> =
        envelopeMap.values.filter { it.roomIdHex == roomIdHex }
            .sortedWith(compareBy({ it.timestampMs }, { it.authorKeyHex }, { it.seq }))

    // Водяной знак автора: монотонен и прюнингом не понижается — вытесненное
    // окно историей автора остаётся.
    override fun lastHaveOf(authorKeyHex: String): Long? =
        lastHaveByAuthor[authorKeyHex]

    // Максимальный seq автора из когда-либо принятых: записи могли быть вытеснены
    // ретеншном, а счётчик исходящих от этого не сбрасывается (C1).
    override fun lastSeqOf(authorKeyHex: String): Long? =
        highestSeqByAuthor[authorKeyHex]
            ?: envelopeMap.keys.filter { it.authorKeyHex == authorKeyHex }.maxOfOrNull { it.seq }

    // Основа prev_hash следующей записи автора: хеш канонических байт его
    // последней записи. Вытеснение ретеншном якорь не трогает.
    override fun lastCanonicalHashOf(authorKeyHex: String): ByteArray? =
        lastCanonicalHashByAuthor[authorKeyHex]

    // --- room_state ---
    private val roomStateMap = LinkedHashMap<String, RoomStateRecord>()

    override fun roomState(roomIdHex: String): RoomStateRecord? = roomStateMap[roomIdHex]

    override fun saveRoomState(record: RoomStateRecord) {
        // Зеркало SQLite: createdAtMs = максимум timestamp_ms конвертов комнаты (0 если их нет).
        ensureRoom(record.roomIdHex, envelopeMap.values.filter { it.roomIdHex == record.roomIdHex }
            .maxOfOrNull { it.timestampMs } ?: 0L)
        roomStateMap[record.roomIdHex] = record
    }

    // --- outbox ---
    private val outboxMap = LinkedHashMap<Long, OutboxEntry>()
    private var outboxNextId = 1L

    override fun enqueueOutbox(roomIdHex: String, envelopeRaw: ByteArray, nowMs: Long): Long {
        ensureRoom(roomIdHex, nowMs)
        val id = outboxNextId++
        outboxMap[id] = OutboxEntry(
            id = id,
            roomIdHex = roomIdHex,
            envelopeRaw = envelopeRaw,
            state = OutboxState.PENDING,
            attempts = 0,
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )
        return id
    }

    override fun outboxEntry(id: Long): OutboxEntry? = outboxMap[id]

    override fun outboxByState(state: OutboxState): List<OutboxEntry> =
        outboxMap.values.filter { it.state == state }.sortedBy { it.id }

    override fun updateOutboxState(id: Long, state: OutboxState, nowMs: Long) {
        val entry = outboxMap[id] ?: return
        outboxMap[id] = entry.copy(state = state, updatedAtMs = nowMs)
    }

    override fun bumpOutboxAttempts(id: Long, nowMs: Long) {
        val entry = outboxMap[id] ?: return
        outboxMap[id] = entry.copy(attempts = entry.attempts + 1, updatedAtMs = nowMs)
    }

    // Прерванная смертью процесса отправка возвращается в очередь без сброса
    // срока повтора и попыток (§6 + outbox-resume): простой — часть backoff.
    override fun restoreInterrupted(id: Long): Boolean {
        val entry = outboxMap[id] ?: return false
        if (entry.state != OutboxState.SENDING) return false
        outboxMap[id] = entry.copy(state = OutboxState.PENDING)
        return true
    }

    // Явный повтор после терминального failed (F-z101): attempts обнуляются,
    // запись снова в очереди и подходит к отправке сразу.
    override fun requeueFailed(id: Long, nowMs: Long): Boolean {
        val entry = outboxMap[id] ?: return false
        if (entry.state != OutboxState.FAILED) return false
        outboxMap[id] = entry.copy(state = OutboxState.PENDING, attempts = 0, updatedAtMs = nowMs)
        return true
    }

    // --- media_chunks ---
    private data class MediaKey(val mediaId: String, val chunkIndex: Int)
    private val mediaMap = LinkedHashMap<MediaKey, MediaChunkRecord>()

    override fun saveMediaChunk(record: MediaChunkRecord) {
        mediaMap[MediaKey(record.mediaId, record.chunkIndex)] = record
    }

    override fun mediaChunksOf(mediaId: String): List<MediaChunkRecord> =
        mediaMap.values.filter { it.mediaId == mediaId }.sortedBy { it.chunkIndex }

    override fun mediaChunkData(mediaId: String, chunkIndex: Int): ByteArray? =
        mediaMap[MediaKey(mediaId, chunkIndex)]?.dataBytes

    // --- voice_messages ---
    private val voiceMap = LinkedHashMap<String, VoiceMessageRecord>()

    override fun saveVoiceMessage(record: VoiceMessageRecord) {
        voiceMap[record.messageId] = record
    }

    override fun voiceMessage(messageId: String): VoiceMessageRecord? = voiceMap[messageId]

    override fun voiceMessagesOf(transferId: String): List<VoiceMessageRecord> =
        voiceMap.values.filter { it.transferId == transferId }.sortedBy { it.chunkIndex }

    override fun voiceMessagesByStatus(status: MediaStatus): List<VoiceMessageRecord> =
        voiceMap.values.filter { it.status == status }.sortedBy { it.createdAtMs }

    // --- media_transfers ---
    private val transferMap = LinkedHashMap<String, MediaTransferRecord>()

    override fun saveMediaTransfer(record: MediaTransferRecord) {
        transferMap[record.transferId] = record
    }

    override fun mediaTransfer(transferId: String): MediaTransferRecord? = transferMap[transferId]

    override fun mediaTransfersByStatus(status: MediaStatus): List<MediaTransferRecord> =
        transferMap.values.filter { it.status == status }.sortedBy { it.createdAtMs }

    // --- contacts ---
    private val contactMap = LinkedHashMap<String, ContactRecord>()

    override fun saveContact(record: ContactRecord) {
        contactMap[record.contactKeyHex] = record
    }

    override fun contact(contactKeyHex: String): ContactRecord? = contactMap[contactKeyHex]

    override fun contacts(): List<ContactRecord> =
        contactMap.values.sortedBy { it.addedAtMs }

    override fun wipeSecrets() {
        identityMap.clear()
        deviceMap.clear()
        contactMap.clear()
    }

    companion object {
        // Ёмкость знаков вытесненных записей — как MARK_TOMBSTONE_CAPACITY ядра
        // (F-z91): граница держит и знаки, и логи под контролем.
        internal const val TOMBSTONE_CAPACITY = 4096
    }
}