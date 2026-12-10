package spider.chat.domain

import app.cash.sqldelight.db.SqlDriver

// Параметры KDF заголовка хранилища; дефолт — как StorageParams::default() в
// spider-crypto (OWASP: m=19 МиБ, t=2, p=1).
data class StorageKdfParams(
    val mCostKib: UInt,
    val tCost: UInt,
    val pCost: UInt
) {
    companion object {
        val DEFAULT = StorageKdfParams(19u * 1024u, 2u, 1u)
    }
}

// Запечатанное хранилище (C6.3 option C, DESIGN-storage-v4-seal.md): весь файл БД —
// один seal_blob поверх storage_crypto. До unlock наружу виден только открытый
// заголовок (magic + KDF salt/params + pin_verifier + длина) — ни схема, ни данные,
// ни метаданные не читаются (C6.3). Образ после unlock живёт во временном файле
// рядом (0600), при lock() перезапечатывается обратно и затирается.
//
// Upgrade: plain v5 файл (без magic) при open() попадает в режим PlainUpgrade и
// запечатывается при первом успешном unlock(pin) — plain затирается той же записью,
// downgrade невозможен (C6).
//
// Крипта идёт через CoreGateway.storage* (S2); до uniffi-экспортов (S1) работает
// поверх FakeCoreGateway — поведенческие тесты валидны, векторы крипты ждут core.
class SealedStorageRepository(
    private val storagePath: String,
    // Драйвер поверх расшифрованного образа (платформенный: jvm — fileSqlDriver, android — androidSqlDriver).
    private val driverFactory: (plainPath: String) -> SqlDriver,
    private val gateway: CoreGateway,
    private val mediaDir: String? = null,
    private val kdfParams: StorageKdfParams = StorageKdfParams.DEFAULT
) : StorageRepository {

    private enum class Mode { Missing, Sealed, PlainUpgrade }

    private var mode: Mode = Mode.Missing
    private var sealedHeader: ByteArray? = null // 73 байта открытого заголовка
    private var inner: SqliteStorageRepository? = null
    private var innerDriver: SqlDriver? = null
    private var keyHandle: StorageKeyHandleRecord? = null

    private val plainPath: String get() = "$storagePath.plain"

    override val schemaVersion: Int? get() = inner?.schemaVersion

    // Заперчено, пока образ не расшифрован: чтение identичностей и лога невозможно.
    override val locked: Boolean get() = inner == null

    override fun open(): DomainResult<Int> {
        if (inner != null) return DomainResult.Success(inner!!.schemaVersion ?: 0)
        val bytes = readFileBytes(storagePath)
        if (bytes == null) {
            // Хранилища ещё нет: заперто до создания PIN (первый запуск, unlock создаст).
            mode = Mode.Missing
            return DomainResult.Success(0)
        }
        if (bytes.size >= StorageSchema.SEALED_MAGIC.length &&
            bytes.copyOfRange(0, StorageSchema.SEALED_MAGIC.length).decodeToString() == StorageSchema.SEALED_MAGIC
        ) {
            if (bytes.size < StorageSchema.SEALED_HEADER_SIZE) {
                return DomainResult.Error(
                    CoreError.Storage.CorruptionDetected("заголовок запечатанного хранилища обрезан")
                )
            }
            sealedHeader = bytes.copyOfRange(0, StorageSchema.SEALED_HEADER_SIZE)
            mode = Mode.Sealed
        } else {
            // Plain v5 файл — окно upgrade: запечатывается при первом unlock.
            mode = Mode.PlainUpgrade
        }
        // Схема внутри образа не видна до unlock — наружу 0, schemaVersion=null.
        return DomainResult.Success(0)
    }

    override fun unlock(pin: String): StorageUnlock {
        if (inner != null) return StorageUnlock.Unlocked
        val pinBytes = pin.toByteArray()
        when (mode) {
            Mode.Missing -> {
                // Первый запуск: новый заголовок, ключ от нового PIN, пустой образ +
                // миграции, сразу запечатываем.
                val salt = secureRandomBytes(16)
                val key = deriveKey(pinBytes, salt, kdfParams) ?: return StorageUnlock.WrongPin
                sealedHeader = buildHeader(salt, kdfParams, gateway.storagePinVerifier(key))
                if (mount(key, ByteArray(0)) !is DomainResult.Success) return StorageUnlock.WrongPin
                persistSealed()
                return StorageUnlock.Unlocked
            }
            Mode.Sealed -> {
                val header = sealedHeader!!
                val salt = header.copyOfRange(StorageSchema.SEALED_SALT_OFFSET, StorageSchema.SEALED_M_OFFSET)
                val m = le32(header, StorageSchema.SEALED_M_OFFSET).toUInt()
                val t = le32(header, StorageSchema.SEALED_M_OFFSET + 4).toUInt()
                val p = le32(header, StorageSchema.SEALED_M_OFFSET + 8).toUInt()
                val verifier = header.copyOfRange(
                    StorageSchema.SEALED_VERIFIER_OFFSET,
                    StorageSchema.SEALED_VERIFIER_OFFSET + 32
                )
                val key = deriveKey(pinBytes, salt, StorageKdfParams(m, t, p)) ?: return StorageUnlock.WrongPin
                if (!gateway.storageVerifyPin(key, verifier)) return StorageUnlock.WrongPin
                val all = readFileBytes(storagePath) ?: return StorageUnlock.WrongPin
                val blob = all.copyOfRange(StorageSchema.SEALED_HEADER_SIZE, all.size)
                // Открытие после успешного verify падает только при повреждении файла —
                // отдельного исхода в C6 нет, маппим в WrongPin (данные не читаются в любом случае).
                val image = when (val r = gateway.storageOpenBlob(key, blob, StorageSchema.STORAGE_SEAL_AAD)) {
                    is DomainResult.Success -> r.value
                    is DomainResult.Error -> return StorageUnlock.WrongPin
                }
                if (mount(key, image) !is DomainResult.Success) return StorageUnlock.WrongPin
                return StorageUnlock.Unlocked
            }
            Mode.PlainUpgrade -> {
                // Upgrade plain v5 -> seal: читаем plain-образ, запечатываем тем же PIN,
                // перезаписываем файл заголовком (plain затирается записью), sidecar чистим.
                val plain = readFileBytes(storagePath) ?: return StorageUnlock.WrongPin
                val salt = secureRandomBytes(16)
                val key = deriveKey(pinBytes, salt, kdfParams) ?: return StorageUnlock.WrongPin
                val verifier = gateway.storagePinVerifier(key)
                val blob = when (val r = gateway.storageSealBlob(key, plain, StorageSchema.STORAGE_SEAL_AAD)) {
                    is DomainResult.Success -> r.value
                    is DomainResult.Error -> return StorageUnlock.WrongPin
                }
                sealedHeader = buildHeader(salt, kdfParams, verifier)
                writeFileAtomic(storagePath, sealedHeader!! + blob)
                secureDeleteFile("$storagePath-wal")
                secureDeleteFile("$storagePath-shm")
                secureDeleteFile("$storagePath-journal")
                mode = Mode.Sealed
                if (mount(key, plain) !is DomainResult.Success) return StorageUnlock.WrongPin
                return StorageUnlock.Unlocked
            }
        }
    }

    override fun lock() {
        val repo = inner ?: return
        persistSealed()
        runCatching { innerDriver?.close() }
        secureDeleteFile(plainPath)
        secureDeleteFile("$plainPath-wal")
        secureDeleteFile("$plainPath-shm")
        secureDeleteFile("$plainPath-journal")
        inner = null
        innerDriver = null
        keyHandle = null
    }

    // Перезаписать запечатанный файл текущим образом (WAL сначала сливается в образ).
    private fun persistSealed() {
        val driver = innerDriver ?: return
        val key = keyHandle ?: return
        val header = sealedHeader ?: return
        runCatching { driver.pragma("PRAGMA wal_checkpoint(TRUNCATE)") }
        val image = readFileBytes(plainPath) ?: return
        when (val r = gateway.storageSealBlob(key, image, StorageSchema.STORAGE_SEAL_AAD)) {
            is DomainResult.Success -> writeFileAtomic(storagePath, header + r.value)
            is DomainResult.Error -> throw IllegalStateException("seal образа при lock: ${r.error}")
        }
    }

    // Расшифрованный образ монтируется поверх временного файла 0600, миграции —
    // обычным MigrationRunner внутри образа (цепочка вперёд не меняется).
    private fun mount(key: StorageKeyHandleRecord, image: ByteArray): DomainResult<Int> {
        writeFileAtomic(plainPath, image)
        restrictToOwner(plainPath)
        val driver = driverFactory(plainPath)
        val repo = SqliteStorageRepository(driver, mediaDir)
        return when (val r = repo.open()) {
            is DomainResult.Success -> {
                inner = repo
                innerDriver = driver
                keyHandle = key
                r
            }
            is DomainResult.Error -> {
                runCatching { driver.close() }
                secureDeleteFile(plainPath)
                r
            }
        }
    }

    private fun deriveKey(
        pin: ByteArray,
        salt: ByteArray,
        params: StorageKdfParams
    ): StorageKeyHandleRecord? =
        when (val r = gateway.storageDeriveKey(pin, salt, params.mCostKib, params.tCost, params.pCost)) {
            is DomainResult.Success -> r.value
            is DomainResult.Error -> null
        }

    private fun buildHeader(salt: ByteArray, params: StorageKdfParams, verifier: ByteArray): ByteArray {
        val h = ByteArray(StorageSchema.SEALED_HEADER_SIZE)
        StorageSchema.SEALED_MAGIC.toByteArray().copyInto(h, 0)
        h[StorageSchema.SEALED_MAGIC.length] = StorageSchema.STORAGE_BLOB_VERSION
        salt.copyInto(h, StorageSchema.SEALED_SALT_OFFSET)
        putLe32(h, StorageSchema.SEALED_M_OFFSET, params.mCostKib.toLong())
        putLe32(h, StorageSchema.SEALED_M_OFFSET + 4, params.tCost.toLong())
        putLe32(h, StorageSchema.SEALED_M_OFFSET + 8, params.pCost.toLong())
        verifier.copyInto(h, StorageSchema.SEALED_VERIFIER_OFFSET)
        return h // payload_len не нужен: payload идёт до конца файла
    }

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun putLe32(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 4) b[off + i] = ((v shr (i * 8)) and 0xFF).toByte()
    }

    // --- wipe (C6 + duress): затирает и запечатанный образ, и sidecar-файлы, и медиа ---
    override fun wipeSecrets() {
        val wasUnlocked = inner != null
        inner?.wipeSecrets()
        // Запечатанный файл и его sidecar затираются всегда (при unlocked соединения на
        // них нет — образ живёт в plain-temp). Plain-temp и его sidecar удаляем только
        // при locked: при unlocked это файлы живого соединения, их удаление роняет БД.
        secureDeleteFile(storagePath)
        secureDeleteFile("$storagePath-wal")
        secureDeleteFile("$storagePath-shm")
        secureDeleteFile("$storagePath-journal")
        if (!wasUnlocked) {
            secureDeleteFile(plainPath)
            secureDeleteFile("$plainPath-wal")
            secureDeleteFile("$plainPath-shm")
            secureDeleteFile("$plainPath-journal")
            // Wipe при locked (5 неверных PIN): хранилища больше нет — следующий unlock
            // создаст новое пустое (режим Missing), что и есть duress-wipe = потеря данных.
            mode = Mode.Missing
            sealedHeader = null
        }
        mediaDir?.let { deleteRecursively("$it/media") }
    }

    // --- делегирование: при locked чтение возвращает null/empty, запись — явный отказ ---
    private fun requireInner(): SqliteStorageRepository =
        inner ?: throw IllegalStateException("хранилище заперто: сначала unlock(pin)")

    override fun saveIdentity(record: IdentityRecord) = requireInner().saveIdentity(record)
    override fun identity(identityIdHex: String): IdentityRecord? = inner?.identity(identityIdHex)
    override fun identities(): List<IdentityRecord> = inner?.identities() ?: emptyList()
    override fun deleteIdentity(identityIdHex: String) = requireInner().deleteIdentity(identityIdHex)

    override fun saveDevice(record: DeviceRecord) = requireInner().saveDevice(record)
    override fun device(deviceKeyHex: String): DeviceRecord? = inner?.device(deviceKeyHex)
    override fun devicesOf(identityIdHex: String): List<DeviceRecord> =
        inner?.devicesOf(identityIdHex) ?: emptyList()

    override fun saveRoom(record: RoomRecord) = requireInner().saveRoom(record)
    override fun room(roomIdHex: String): RoomRecord? = inner?.room(roomIdHex)
    override fun rooms(): List<RoomRecord> = inner?.rooms() ?: emptyList()

    override fun appendEnvelope(record: StoredEnvelope): EnvelopeAppend = requireInner().appendEnvelope(record)
    override fun envelope(authorKeyHex: String, seq: Long): StoredEnvelope? = inner?.envelope(authorKeyHex, seq)
    override fun envelopesOfRoom(roomIdHex: String): List<StoredEnvelope> =
        inner?.envelopesOfRoom(roomIdHex) ?: emptyList()
    override fun lastSeqOf(authorKeyHex: String): Long? = inner?.lastSeqOf(authorKeyHex)
    override fun lastHaveOf(authorKeyHex: String): Long? = inner?.lastHaveOf(authorKeyHex)
    override fun lastCanonicalHashOf(authorKeyHex: String): ByteArray? = inner?.lastCanonicalHashOf(authorKeyHex)
    override fun pruneDelivered(policy: RetentionPolicy, nowMs: Long): PruneReport =
        requireInner().pruneDelivered(policy, nowMs)

    override fun roomState(roomIdHex: String): RoomStateRecord? = inner?.roomState(roomIdHex)
    override fun saveRoomState(record: RoomStateRecord) = requireInner().saveRoomState(record)

    override fun enqueueOutbox(roomIdHex: String, envelopeRaw: ByteArray, nowMs: Long): Long =
        requireInner().enqueueOutbox(roomIdHex, envelopeRaw, nowMs)
    override fun outboxEntry(id: Long): OutboxEntry? = inner?.outboxEntry(id)
    override fun outboxByState(state: OutboxState): List<OutboxEntry> =
        inner?.outboxByState(state) ?: emptyList()
    override fun updateOutboxState(id: Long, state: OutboxState, nowMs: Long) =
        requireInner().updateOutboxState(id, state, nowMs)
    override fun bumpOutboxAttempts(id: Long, nowMs: Long) = requireInner().bumpOutboxAttempts(id, nowMs)
    override fun restoreInterrupted(id: Long): Boolean = requireInner().restoreInterrupted(id)
    override fun requeueFailed(id: Long, nowMs: Long): Boolean = requireInner().requeueFailed(id, nowMs)

    override fun saveMediaChunk(record: MediaChunkRecord) = requireInner().saveMediaChunk(record)
    override fun mediaChunksOf(mediaId: String): List<MediaChunkRecord> =
        inner?.mediaChunksOf(mediaId) ?: emptyList()
    override fun mediaChunkData(mediaId: String, chunkIndex: Int): ByteArray? =
        inner?.mediaChunkData(mediaId, chunkIndex)

    override fun saveVoiceMessage(record: VoiceMessageRecord) = requireInner().saveVoiceMessage(record)
    override fun voiceMessage(messageId: String): VoiceMessageRecord? = inner?.voiceMessage(messageId)
    override fun voiceMessagesOf(transferId: String): List<VoiceMessageRecord> =
        inner?.voiceMessagesOf(transferId) ?: emptyList()
    override fun voiceMessagesByStatus(status: MediaStatus): List<VoiceMessageRecord> =
        inner?.voiceMessagesByStatus(status) ?: emptyList()

    override fun saveMediaTransfer(record: MediaTransferRecord) = requireInner().saveMediaTransfer(record)
    override fun mediaTransfer(transferId: String): MediaTransferRecord? = inner?.mediaTransfer(transferId)
    override fun mediaTransfersByStatus(status: MediaStatus): List<MediaTransferRecord> =
        inner?.mediaTransfersByStatus(status) ?: emptyList()

    override fun saveContact(record: ContactRecord) = requireInner().saveContact(record)
    override fun contact(contactKeyHex: String): ContactRecord? = inner?.contact(contactKeyHex)
    override fun contacts(): List<ContactRecord> = inner?.contacts() ?: emptyList()
}
