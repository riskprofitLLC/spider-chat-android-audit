package spider.chat.domain

import kotlinx.coroutines.channels.Channel

// Фейковый шлюз ядра: реализация CoreGateway без нативной библиотеки.
// Нужен тестам RealTransportRepository и клиентам в разработке, пока артефакты
// spider-core не подключены к Gradle (запрос A1 в operator/inbox/A3.md).
// Правило (БЛОКЕР №27): клиентские фейки НАСЛЕДУЮТСЯ от этого класса, а не
// реализуют CoreGateway сами — инкремент интерфейса тогда не ломает их компиляцию.

class FakeCoreGateway : CoreGateway {

    // Записи вызовов — чтобы тесты проверяли, что репозиторий зовёт ядро правильно.
    val startedConfigs = mutableListOf<CoreConfigRecord>()
    val sentEnvelopes = mutableListOf<Pair<String, ByteArray>>()
    val openedRooms = mutableListOf<String>()
    var stopCount = 0
    var announceCount = 0
    val lookups = mutableListOf<ByteArray>()

    // Очередь событий и признак запуска ядра.
    private val eventQueue = Channel<CoreEventRecord>(Channel.UNLIMITED)
    private var running = false

    // Ответы, которые тест может подменить.
    var startResult: DomainResult<Unit> = DomainResult.Success(Unit)
    var sendResult: DomainResult<Unit> = DomainResult.Success(Unit)
    var openResult: DomainResult<ChannelHandleRecord>? = null
    var announceResult: DomainResult<Unit> = DomainResult.Success(Unit)
    var lookupResult: DomainResult<List<String>> = DomainResult.Success(emptyList())
    var lookupAddrs: List<String> = emptyList()
    var lastErrorReason: String? = null

    // Свой X25519 публичный ключ (B1): подменяемый ответ + счётчик вызовов.
    // Дефолт отличается от ed25519-ключа фейковой личности (0x01...), как в настоящем ядре.
    var x25519PublicCount = 0
    var x25519PublicResult: DomainResult<ByteArray> =
        DomainResult.Success(ByteArray(32) { 0x5A })
    var authorKeyCount = 0
    var authorKeyResult: DomainResult<ByteArray> =
        DomainResult.Success(ByteArray(32) { 0x01 })

    // Операции связки (C2/F-z51): записи вызовов и подменяемые ответы.
    val grantPayloadCalls = mutableListOf<Pair<ByteArray, UInt>>()
    val replyPayloadCalls = mutableListOf<DeviceLinkReplyRequest>()
    var grantPayloadResult: DomainResult<ByteArray> = DomainResult.Success(ByteArray(0))
    var replyPayloadResult: DomainResult<ByteArray> = DomainResult.Success(ByteArray(0))
    var grantsListResult: DomainResult<List<DeviceLinkGrantRecord>> =
        DomainResult.Success(emptyList())
    var grantsListCount = 0

    // Store-and-forward (линия Ф6): записи вызовов и подменяемые ответы.
    val sealCalls = mutableListOf<Triple<ByteArray, ByteArray, Long>>()
    val pushCalls = mutableListOf<Pair<ByteArray, ByteArray>>()
    val requestCalls = mutableListOf<ByteArray>()
    val openCalls = mutableListOf<Pair<ByteArray, ByteArray>>()
    var sealResult: DomainResult<ByteArray> = DomainResult.Success(ByteArray(0))
    var pushResult: DomainResult<Unit> = DomainResult.Success(Unit)
    var requestResult: DomainResult<Unit> = DomainResult.Success(Unit)
    var sfOpenResult: DomainResult<ByteArray> = DomainResult.Success(ByteArray(0))
    var nextBlobResult: SfBlobRecord? = null
    var heldLenResult: UInt = 0u
    var exportSendLogResult: ByteArray = ByteArray(0)
    var restoreSendLogResult: DomainResult<Unit> = DomainResult.Success(Unit)
    val restoreSendLogCalls = mutableListOf<ByteArray>()
    val nextBlobCalls = mutableListOf<Int>()

    // Идентичность (C2, Ф7): записи вызовов и подменяемые результаты.
    val identityCreateCalls = mutableListOf<List<String>?>()
    val identityRestoreCalls = mutableListOf<List<String>>()
    var identityCreateResult: DomainResult<IdentityHandleRecord> =
        DomainResult.Success(IdentityHandleRecord(ByteArray(32) { 0x01 }))
    var identityRestoreResult: DomainResult<IdentityHandleRecord> =
        DomainResult.Success(IdentityHandleRecord(ByteArray(32) { 0x01 }))

    override fun coreStart(config: CoreConfigRecord): DomainResult<Unit> {
        startedConfigs.add(config)
        running = true
        return startResult
    }

    override fun coreStop() {
        running = false
        stopCount++
    }

    override fun swarmAnnounce(): DomainResult<Unit> {
        announceCount++
        return announceResult
    }

    override fun peerLookup(keyBytes: ByteArray): DomainResult<List<String>> {
        lookups.add(keyBytes)
        return lookupResult
    }

    override fun coreLastErrorReason(): String? = lastErrorReason

    override fun coreX25519Public(): DomainResult<ByteArray> {
        x25519PublicCount++
        return x25519PublicResult
    }

    override fun coreAuthorKey(): DomainResult<ByteArray> {
        authorKeyCount++
        return authorKeyResult
    }

    override fun deviceLinkGrantPayload(
        linkedDeviceKey: ByteArray,
        deviceIndex: UInt
    ): DomainResult<ByteArray> {
        grantPayloadCalls.add(linkedDeviceKey to deviceIndex)
        return grantPayloadResult
    }

    override fun deviceLinkReplyPayload(
        sessionBytes32: ByteArray,
        candidateX25519Key: ByteArray,
        status: UByte,
        payload: ByteArray
    ): DomainResult<ByteArray> {
        replyPayloadCalls.add(
            DeviceLinkReplyRequest(sessionBytes32, candidateX25519Key, status, payload)
        )
        return replyPayloadResult
    }

    override fun deviceLinkGrants(): DomainResult<List<DeviceLinkGrantRecord>> {
        grantsListCount++
        return grantsListResult
    }

    override fun channelOpen(roomId: ByteArray): DomainResult<ChannelHandleRecord> {
        openedRooms.add(RoomOpsCodec.bytesToHex(roomId))
        return openResult ?: DomainResult.Success(ChannelHandleRecord(roomId))
    }

    override fun channelSend(
        channel: ChannelHandleRecord,
        envelopeBytes: ByteArray
    ): DomainResult<Unit> {
        sentEnvelopes.add(RoomOpsCodec.bytesToHex(channel.roomIdBytes32) to envelopeBytes)
        return sendResult
    }

    override fun events(): EventPuller = EventPuller { timeoutMs ->
        // Фейк не блокируется: отдаёт событие из очереди либо сразу null.
        val result = eventQueue.tryReceive().getOrNull()
        // Ядро не запущено — событий нет (как EventStream.next до core_start).
        if (!running) null else result
    }

    override fun sfSealBlob(
        recipientKey: ByteArray,
        plaintext: ByteArray,
        ttlMs: Long
    ): DomainResult<ByteArray> {
        sealCalls.add(Triple(recipientKey, plaintext, ttlMs))
        return sealResult
    }

    override fun sfPushBlob(peerKey: ByteArray, blob: ByteArray): DomainResult<Unit> {
        pushCalls.add(peerKey to blob)
        return pushResult
    }

    override fun sfRequestBlobs(peerKey: ByteArray): DomainResult<Unit> {
        requestCalls.add(peerKey)
        return requestResult
    }

    override fun sfOpenBlob(senderKey: ByteArray, blob: ByteArray): DomainResult<ByteArray> {
        openCalls.add(senderKey to blob)
        return sfOpenResult
    }

    override fun sfNextBlob(timeoutMs: Int): SfBlobRecord? {
        nextBlobCalls.add(timeoutMs)
        return nextBlobResult
    }

    override fun sfHeldLen(): UInt = heldLenResult

    override fun exportSendLog(): ByteArray = exportSendLogResult

    override fun restoreSendLog(journal: ByteArray): DomainResult<Unit> {
        restoreSendLogCalls.add(journal)
        return restoreSendLogResult
    }

    override fun identityCreate(seedWords: List<String>?): DomainResult<IdentityHandleRecord> {
        identityCreateCalls.add(seedWords)
        return identityCreateResult
    }

    override fun identityRestore(seedWords: List<String>): DomainResult<IdentityHandleRecord> {
        identityRestoreCalls.add(seedWords)
        return identityRestoreResult
    }

    // --- Шифрование покоя (C6.3) — STAND-IN до экспортов storage_* в uniffi (S1, A1/A2) ---
    // Это НЕ настоящая крипта: Argon2id заменён на SHA-256-цепочку, AES-256-GCM — на
    // SHA-256 keystream + HMAC-подобный тег. Семантика та же (roundtrip, отказ при
    // неверном ключе/PIN, constant-time сравнение), поэтому поведенческие тесты
    // SealedStorageRepository на фейке валидны. Тесты, зависящие от настоящих
    // векторов крипты, — в StorageCryptoCorePendingTest (ждут core).
    val deriveKeyCalls = mutableListOf<ByteArray>()
    val sealBlobCalls = mutableListOf<ByteArray>()
    val openBlobCalls = mutableListOf<ByteArray>()
    var deriveKeyResult: DomainResult<StorageKeyHandleRecord>? = null
    var sealBlobResult: DomainResult<ByteArray>? = null
    var openBlobResult: DomainResult<ByteArray>? = null

    private fun fakeLe32(v: Long): ByteArray {
        val out = ByteArray(4)
        for (i in 0 until 4) out[i] = ((v shr (i * 8)) and 0xFF).toByte()
        return out
    }

    private fun fakeKdf(pin: ByteArray, salt: ByteArray, m: UInt, t: UInt, p: UInt): ByteArray {
        // Stand-in Argon2id: sha256(salt || pin || params), t итераций.
        var acc = salt + pin + fakeLe32(m.toLong()) + fakeLe32(t.toLong()) + fakeLe32(p.toLong())
        repeat(t.toInt().coerceAtLeast(1)) { acc = sha256Bytes(acc) }
        return acc.copyOf(32)
    }

    private fun fakeConstantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    override fun storageDeriveKey(
        pin: ByteArray,
        salt: ByteArray,
        mCostKib: UInt,
        tCost: UInt,
        pCost: UInt
    ): DomainResult<StorageKeyHandleRecord> {
        deriveKeyCalls.add(pin)
        deriveKeyResult?.let { return it }
        val key = fakeKdf(pin, salt, mCostKib, tCost, pCost)
        return DomainResult.Success(StorageKeyHandleRecord(key))
    }

    override fun storagePinVerifier(key: StorageKeyHandleRecord): ByteArray {
        return sha256Bytes(key.keyBytes32 + STORAGE_PIN_VERIFY_INFO)
    }

    override fun storageVerifyPin(key: StorageKeyHandleRecord, expectedVerifier: ByteArray): Boolean {
        return fakeConstantTimeEquals(sha256Bytes(key.keyBytes32 + STORAGE_PIN_VERIFY_INFO), expectedVerifier)
    }

    override fun storageSealBlob(
        key: StorageKeyHandleRecord,
        plaintext: ByteArray,
        aad: ByteArray
    ): DomainResult<ByteArray> {
        sealBlobCalls.add(plaintext)
        sealBlobResult?.let { return it }
        val keyBytes = key.keyBytes32
        val nonce = secureRandomBytes(12)
        val ct = ByteArray(plaintext.size)
        var counter = 0
        var off = 0
        while (off < plaintext.size) {
            val ks = sha256Bytes(keyBytes + nonce + fakeLe32(counter.toLong()))
            val n = minOf(32, plaintext.size - off)
            for (i in 0 until n) ct[off + i] = (plaintext[off + i].toInt() xor ks[i].toInt()).toByte()
            off += n
            counter++
        }
        val tag = sha256Bytes(keyBytes + aad + nonce + ct).copyOf(16)
        return DomainResult.Success(byteArrayOf(1) + nonce + ct + tag)
    }

    override fun storageOpenBlob(
        key: StorageKeyHandleRecord,
        blob: ByteArray,
        aad: ByteArray
    ): DomainResult<ByteArray> {
        openBlobCalls.add(blob)
        openBlobResult?.let { return it }
        val keyBytes = key.keyBytes32
        if (blob.size < 1 + 12 + 16) {
            return DomainResult.Error(CoreError.Protocol.BadEnvelope("фейк: блоб слишком короткий"))
        }
        if (blob[0].toInt() != 1) {
            return DomainResult.Error(CoreError.Protocol.UnknownVersion("фейк: чужая версия блоба"))
        }
        val nonce = blob.copyOfRange(1, 13)
        val ct = blob.copyOfRange(13, blob.size - 16)
        val tag = blob.copyOfRange(blob.size - 16, blob.size)
        val expected = sha256Bytes(keyBytes + aad + nonce + ct).copyOf(16)
        if (!fakeConstantTimeEquals(tag, expected)) {
            return DomainResult.Error(CoreError.Crypto.DecryptFailed("фейк: тег не сошёлся"))
        }
        val out = ByteArray(ct.size)
        var counter = 0
        var off = 0
        while (off < ct.size) {
            val ks = sha256Bytes(keyBytes + nonce + fakeLe32(counter.toLong()))
            val n = minOf(32, ct.size - off)
            for (i in 0 until n) out[off + i] = (ct[off + i].toInt() xor ks[i].toInt()).toByte()
            off += n
            counter++
        }
        return DomainResult.Success(out)
    }

    // Помещает событие в очередь ядра (для тестов и dev-UI).
    fun emitEvent(event: CoreEventRecord) {
        eventQueue.trySend(event)
    }

    companion object {
        // info деривации верификатора PIN — зеркало VERIFY_INFO в storage_crypto.rs.
        val STORAGE_PIN_VERIFY_INFO: ByteArray = "spider-chat/v1/storage-pin-verify".toByteArray()
    }
}
