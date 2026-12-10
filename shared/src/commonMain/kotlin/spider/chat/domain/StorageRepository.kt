package spider.chat.domain

// Репозиторий локального хранилища устройства (C6, storage-schema).
// Абстракция над SQLite/SQLDelight: реализация в commonMain — InMemoryStorageRepository,
// позднее — платформенная поверх сгенерированного SQLDelight кода.
// Порядок работы: open() применяет миграции вперёд, далее доступны таблицы §2.

interface StorageRepository {

    // Версия схемы после успешного open(); до open() и при отказе — null.
    val schemaVersion: Int?

    // Применяет миграции вперёд до StorageSchema.CURRENT_VERSION.
    // Отказ (MigrationFailed) означает, что работать поверх схемы нельзя.
    fun open(): DomainResult<Int>

    // identities (§2)
    fun saveIdentity(record: IdentityRecord)
    fun identity(identityIdHex: String): IdentityRecord?
    fun identities(): List<IdentityRecord>
    fun deleteIdentity(identityIdHex: String)

    // devices (§2)
    fun saveDevice(record: DeviceRecord)
    fun device(deviceKeyHex: String): DeviceRecord?
    fun devicesOf(identityIdHex: String): List<DeviceRecord>

    // rooms (§4)
    fun saveRoom(record: RoomRecord)
    fun room(roomIdHex: String): RoomRecord?
    fun rooms(): List<RoomRecord>

    // envelopes — лог конвертов (§2). Дедуп по PK (author_key, seq) по C1.
    fun appendEnvelope(record: StoredEnvelope): EnvelopeAppend
    fun envelope(authorKeyHex: String, seq: Long): StoredEnvelope?
    fun envelopesOfRoom(roomIdHex: String): List<StoredEnvelope>

    // Максимальный seq автора из когда-либо принятых записей — монотонен и не
    // понижается прюнингом: клиенты считают из него следующий исходящий seq,
    // иначе вытеснение всех записей сбросило бы счётчик в ноль и новая запись
    // коллизировала с парой (author_key, seq) по C1.
    fun lastSeqOf(authorKeyHex: String): Long?

    // Водяной знак автора (last_have): последний подтверждённый непрерывный seq.
    // null — автор в логе ещё не появлялся. Переживает прюнинг: вытесненное окно
    // историей автора остаётся (зеркало verify_envelope_for_log ядра, F-z91), и
    // правило первой записи C1 к такому автору не применяется.
    fun lastHaveOf(authorKeyHex: String): Long?

    // Основа prev_hash следующей записи автора (§4 спеки): хеш канонических байт
    // его последней принятой записи. Переживает прюнинг — иначе отправка ломалась
    // бы о вытесненную предыдущую запись. null — у автора ещё не было записей.
    fun lastCanonicalHashOf(authorKeyHex: String): ByteArray?

    // Применить политику хранения к логу (§2 спеки retention): удалить доставленные
    // записи, превышающие лимит по числу и возрасту. Доставленная — seq не выше
    // водяного знака автора (непрерывная цепочка от его первой записи); записи
    // буфера выше знака не трогаются — они нужны для сходимости и докачки.
    // Водяной знак монотонен и прюнингом не меняется.
    fun pruneDelivered(policy: RetentionPolicy, nowMs: Long): PruneReport

    // room_state — материализованный apply (§4)
    fun roomState(roomIdHex: String): RoomStateRecord?
    fun saveRoomState(record: RoomStateRecord)

    // outbox — WAL отправки (§6)
    fun enqueueOutbox(roomIdHex: String, envelopeRaw: ByteArray, nowMs: Long): Long
    fun outboxEntry(id: Long): OutboxEntry?
    fun outboxByState(state: OutboxState): List<OutboxEntry>
    fun updateOutboxState(id: Long, state: OutboxState, nowMs: Long)
    fun bumpOutboxAttempts(id: Long, nowMs: Long)

    // Возврат прерванной смерти процесса отправки в очередь (§6 + outbox-resume):
    // attempts и срок повтора (updated_at_ms) сохраняются — простой приложения
    // засчитывается в backoff, а накопленные попытки не обнуляются рестартом.
    // false — записи нет либо она не в состоянии sending.
    // Default — явный отказ: инкремент контракта не ломает сборку реализаций,
    // но молчаливого «не поддержано» нет.
    fun restoreInterrupted(id: Long): Boolean =
        throw IllegalStateException("хранилище не проводит restoreInterrupted")

    // Возврат записи из терминального failed в очередь (F-z101): попытки исчерпаны
    // по политике, но сообщение не теряется — снятие failed делает только явный
    // повтор (клиент или дренаж по событию о пире). attempts сбрасывается, чтобы
    // backoff пошёл заново. false — записи нет либо она не в состоянии failed.
    // Default — явный отказ: инкремент контракта не ломает сборку реализаций,
    // но молчаливого «не поддержано» нет (БЛОКЕР №27).
    fun requeueFailed(id: Long, nowMs: Long): Boolean =
        throw IllegalStateException("хранилище не проводит requeueFailed")

    // media_chunks (§3)
    fun saveMediaChunk(record: MediaChunkRecord)
    fun mediaChunksOf(mediaId: String): List<MediaChunkRecord>

    // Содержимое чанка (v5 file-backed: чтение файла со сверкой sha256; in-memory — из записи).
    // null — чанка нет либо файл повреждён/отсутствует (докачка через gap-fill).
    // Default — явный отказ (БЛОКЕР №27).
    fun mediaChunkData(mediaId: String, chunkIndex: Int): ByteArray? =
        throw IllegalStateException("хранилище не проводит mediaChunkData")

    // voice_messages — голосовые сообщения (§2, Фаза 5)
    fun saveVoiceMessage(record: VoiceMessageRecord)
    fun voiceMessage(messageId: String): VoiceMessageRecord?
    fun voiceMessagesOf(transferId: String): List<VoiceMessageRecord>
    fun voiceMessagesByStatus(status: MediaStatus): List<VoiceMessageRecord>

    // media_transfers — передачи медиа (§2, Фаза 5)
    fun saveMediaTransfer(record: MediaTransferRecord)
    fun mediaTransfer(transferId: String): MediaTransferRecord?
    fun mediaTransfersByStatus(status: MediaStatus): List<MediaTransferRecord>

    // contacts (§2)
    fun saveContact(record: ContactRecord)
    fun contact(contactKeyHex: String): ContactRecord?
    fun contacts(): List<ContactRecord>

    // Затирание секретов (C6): удаляет идентичности (включая seed-фразы),
    // устройства и контакты — данные, по которым можно восстановить личность.
    // История комнат (конверты, room_state, outbox) не затирается.
    // Хранилище остаётся рабочим — после затирания можно сохранять новые записи.
    fun wipeSecrets()

    // --- Шифрование покоя (C6): контракт блокировки/разблокировки ---
    // Подключение модуля storage_crypto (derive_storage_key / pin_verifier /
    // seal_blob) — отдельное решение владельца (§1 спеки storage-schema), поэтому
    // точка расширения задана здесь, а поведение по умолчанию явное: реализация
    // без шифрования сообщает отказ, а не молчаливо работает «в открытом виде».

    // Заперченность: true — чтение идентичностей и лога невозможно до unlock.
    val locked: Boolean get() = false

    // Разблокировка по PIN: ключ выводится derive_storage_key и сверяется с
    // верификатором pin_verifier. Отказ по неверному PIN или при отсутствии
    // шифрования в реализации — явный результат, не исключение.
    fun unlock(pin: String): StorageUnlock = StorageUnlock.Unsupported

    // Запирание: обнуляет ключ в памяти; на диске блобы остаются запечатанными.
    fun lock() {}
}

// Исход разблокировки хранилища (C6). Unsupported — реализация без шифрования
// покоя: заперченность ей не по силам, и это говорится явно.
sealed interface StorageUnlock {
    object Unlocked : StorageUnlock
    object WrongPin : StorageUnlock
    object Unsupported : StorageUnlock
}

// Исход добавления записи лога. Дедуп по C1 повторяет поведение EnvelopeLog:
// идентичный raw -> тихий игнор, иный raw -> отказ.
sealed interface EnvelopeAppend {
    data class Appended(val envelope: StoredEnvelope) : EnvelopeAppend
    data class Duplicate(val envelope: StoredEnvelope) : EnvelopeAppend
    data class Rejected(val error: CoreError) : EnvelopeAppend
}