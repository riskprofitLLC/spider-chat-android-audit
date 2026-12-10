package spider.chat.domain

import uniffi.spider_core.AudioFrameRecord

// Граница ядра (C5 v2): узкий интерфейс над uniffi-экспортом spider-core.
// Сигнатуры повторяют экспорт api.rs один в один, чтобы адаптер над сгенерированными
// биндингами был тонким. До подключения артефактов крейта к Gradle (запрос A1 в
// operator/inbox/A3.md) работает FakeCoreGateway.

// Конфиг запуска ядра (C5 v2 CoreConfig).
data class CoreConfigRecord(
    val bootstrapAddrs: List<String>,
    val relayAddrs: List<String>,
    val listenAddrs: List<String>,
    // Адреса узлов из ПОДПИСАННОГО манифеста (F-z81): потребитель проверил подпись
    // и свежесть сам и передаёт сюда как проверенные. Ядро даёт им приоритет —
    // пользовательская строка того же пира не замещает запись молча. Поле
    // аддитивное с дефолтом: существующие конструкторы и стенды работают без изменений.
    val verifiedBootstrapAddrs: List<String> = emptyList()
)

// Учтённый грант связки в составе личности (C2/F-z51): что вернуло ядро
// операцией device_link_list_grants.
data class DeviceLinkGrantRecord(
    val linkedDeviceKey: ByteArray,
    val deviceIndex: UInt,
    val timestampMs: Long
)

// Аргументы вызова сборки запечатанного ответа на спаривание (C2/F-z51).
data class DeviceLinkReplyRequest(
    val sessionBytes32: ByteArray,
    val candidateX25519Key: ByteArray,
    val status: UByte,
    val payload: ByteArray
)

// Opaque handle личности (C5 v2 IdentityHandle).
data class IdentityHandleRecord(val keyBytes32Pubkey: ByteArray)

// Opaque handle канала комнаты (C5 v2 ChannelHandle).
data class ChannelHandleRecord(val roomIdBytes32: ByteArray)

// Ключ хранилища (storage_crypto, C6.3 option C) в форме uniffi-экспорта A1 (ab08d3d):
// storage_derive_key возвращает ключ как Vec<u8>, остальные операции принимают его байты.
// Запись-обёртка, чтобы доменный код не таскал голые байты ключа по слоям.
data class StorageKeyHandleRecord(val keyBytes32: ByteArray)

// Принятый SF-блоб с ключом отправителя (линия Ф6, зеркало записи SfBlob
// uniffi-экспорта A1): без ключа отправителя адресат не вычислит ключ пары
// при открытии блоба.
data class SfBlobRecord(
    val senderKeyBytes32: ByteArray,
    val blob: ByteArray
)

// Публичные ключи устройства личности (C2/F14, зеркало DevicePairingKeys ядра):
// ed25519 — цель гранта связки, x25519 — адрес запечатанного ответа.
data class DevicePairingKeysRecord(
    val deviceIndex: UInt,
    val ed25519Public: ByteArray,
    val x25519Public: ByteArray
)

// Граница чанка в плане нарезки файла (Ф5, зеркало FileChunkBoundRecord ядра).
data class FileChunkBoundRecord(
    val offset: ULong,
    val len: ULong
)

// План нарезки файла: размер чанка, их число и границы (зеркало FileChunkPlanRecord).
data class FileChunkPlanRecord(
    val chunkSize: ULong,
    val total: ULong,
    val bounds: List<FileChunkBoundRecord>
)

// Готовый к отправке чанк: ровно то, что принимает fileSendChunk.
data class FileChunkOutRecord(
    val index: ULong,
    val total: ULong,
    val blob: ByteArray,
    val chainHash: ByteArray
)

// Собранная файловая передача на приёме (зеркало CompletedFileRecord ядра).
data class CompletedFileRecord(
    val data: ByteArray,
    val transferId: ByteArray,
    val finalHash: ByteArray
)

// События ядра в форме uniffi-экспорта: имена полей как в Rust.
sealed interface CoreEventRecord {
    data class PeerConnected(val keyBytes32: ByteArray) : CoreEventRecord
    data class PeerDisconnected(val keyBytes32: ByteArray) : CoreEventRecord
    data class EnvelopeReceived(
        val roomIdBytes32: ByteArray,
        val envelopeBytes: ByteArray
    ) : CoreEventRecord

    data class DeliveryAckReceived(
        val roomIdBytes32: ByteArray,
        val seqU64: Long
    ) : CoreEventRecord

    data class ChannelStateChanged(
        val roomIdBytes32: ByteArray,
        val stateString: String
    ) : CoreEventRecord

    // Прогресс файловой передачи из ядра (Фаза 5): форма uniffi-экспорта,
    // зеркало FileTransferProgress биндингов и замороженного состава CoreEvent.
    // state_string — sending | receiving | completed | failed. media_id событие
    // не несёт: домен берёт его из конверта media_ref, трекер передач ключует
    // по transfer_id.
    data class FileTransferProgress(
        val transferIdBytes32: ByteArray,
        val indexU64: Long,
        val totalU64: Long,
        val stateString: String
    ) : CoreEventRecord

    // Прогресс передачи медиа из ядра (форма uniffi-экспорта; зеркало в CoreEvent).
    data class MediaTransferProgress(
        val transferIdBytes32: ByteArray,
        val mediaIdBytes32: ByteArray,
        val receivedChunks: Int,
        val totalChunks: Int,
        val statusString: String  // PENDING / RECEIVING / RECEIVED / FAILED
    ) : CoreEventRecord

    // Состояние сессии звонка из ядра (форма uniffi-экспорта; зеркало в CoreEvent).
    data class CallSessionStateChanged(
        val sessionIdBytes32: ByteArray,
        val stateCode: Byte,      // код CallSessionState (0x01..0x05)
        val participants: List<String>,  // hex ключи участников
        val updatedAtMs: Long
    ) : CoreEventRecord
}

// Плоские имена ошибок ядра как в Rust enum CoreError.
enum class CoreErrorName {
    TransportNoRoute,
    TransportHolePunchFailed,
    TransportRelayFallback,
    TransportTimeout,
    ProtocolBadEnvelope,
    ProtocolBadSignature,
    ProtocolReplayDetected,
    ProtocolUnknownVersion,
    ProtocolUnknownType,
    CryptoHandshakeFailed,
    CryptoDecryptFailed,
    CryptoIdentityMismatch,
    StorageMigrationFailed,
    StorageCorruptionDetected;

    // Код C7 по таблице core-taxonomy §1; null — имя не из контракта.
    val code: Int?
        get() = when (this) {
            TransportNoRoute -> 0x0101
            TransportHolePunchFailed -> 0x0102
            TransportRelayFallback -> 0x0103
            TransportTimeout -> 0x0104
            ProtocolBadEnvelope -> 0x0201
            ProtocolBadSignature -> 0x0202
            ProtocolReplayDetected -> 0x0203
            ProtocolUnknownVersion -> 0x0204
            ProtocolUnknownType -> 0x0205
            CryptoHandshakeFailed -> 0x0301
            CryptoDecryptFailed -> 0x0302
            CryptoIdentityMismatch -> 0x0303
            StorageMigrationFailed -> 0x0401
            StorageCorruptionDetected -> 0x0402
        }
}

// Поток событий ядра в форме C5 v2: pull-интерфейс EventStream.next(timeout_ms).
fun interface EventPuller {
    // null — таймаут истёк либо ядро не запущено.
    fun next(timeoutMs: Int): CoreEventRecord?
}

interface CoreGateway {
    // core_start(config) -> Result<(), CoreError>
    fun coreStart(config: CoreConfigRecord): DomainResult<Unit>

    // core_stop()
    fun coreStop()

    // swarm_announce() -> Result<(), CoreError>
    fun swarmAnnounce(): DomainResult<Unit>

    // peer_lookup(key_bytes) -> Result<Vec<String>, CoreError>
    fun peerLookup(keyBytes: ByteArray): DomainResult<List<String>>

    // channel_open(room_id) -> Result<ChannelHandle, CoreError>
    fun channelOpen(roomId: ByteArray): DomainResult<ChannelHandleRecord>

    // channel_send(channel, envelope_bytes) -> Result<(), CoreError>
    fun channelSend(
        channel: ChannelHandleRecord,
        envelopeBytes: ByteArray
    ): DomainResult<Unit>

    // core_last_error_reason() -> Option<String> (C7): причина последней ошибки ядра,
    // чтобы в логах клиента не оставалось пустых причин ("транспорт: ").
    fun coreLastErrorReason(): String?

    // core_x25519_public() -> Result<Vec<u8>, CoreError> (аддитивный экспорт A1, B1,
    // вне C5 v2): свой X25519 публичный ключ устройства. Им адресуются SF-блобы —
    // поля recipient_key/sender_key заголовка v2. Ed25519 авторский ключ конверта
    // (C1/C2) для адресации НЕ годится: ядро отклоняет его CryptoIdentityMismatch.
    // Default-throw по тому же правилу (БЛОКЕР №27).
    fun coreX25519Public(): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит coreX25519Public")

    // core_author_key() -> Result<Vec<u8>, CoreError> (аддитивный экспорт, F-07):
    // эффективный ed25519 авторский ключ исходящих конвертов. В паре с
    // coreX25519Public() клиент регистрирует свою пару в SfAddressBook.
    fun coreAuthorKey(): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит coreAuthorKey")

    // Спаривание устройств (C2/F-z51): сборка payload'а гранта для конверта 0x10.
    // Подпись primary сохранённой личности ставит ядро; конверт C1 собирает клиент.
    // Default намеренно бросает (БЛОКЕР №27): инкремент интерфейса не должен ломать
    // компиляцию клиентских фейков, но молчаливого «не поддержано» тоже нет —
    // реализация шлюза проводит операцию явно.
    fun deviceLinkGrantPayload(
        linkedDeviceKey: ByteArray,
        deviceIndex: UInt
    ): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит deviceLinkGrantPayload")

    // Спаривание устройств (C2/F-z51): сборка запечатанного ответа кандидату.
    // trusted-сторона — primary сохранённой личности; candidate — X25519 кандидата.
    fun deviceLinkReplyPayload(
        sessionBytes32: ByteArray,
        candidateX25519Key: ByteArray,
        status: UByte,
        payload: ByteArray
    ): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит deviceLinkReplyPayload")

    // Состав связок по primary-автору этого ядра (C2/F-z51): учтённые на пути
    // приёма гранты, чужие primary не видны. Default — тот же явный отказ.
    fun deviceLinkGrants(): DomainResult<List<DeviceLinkGrantRecord>> =
        throw IllegalStateException("шлюз не проводит deviceLinkGrants")

    // events() -> EventStream (C5 v2)
    fun events(): EventPuller

    // --- Идентичность (C2, резервная копия seed, Ф7) ---
    // Default-throw по тому же правилу (БЛОКЕР №27).

    // identity_create(seed_words) -> Result<IdentityHandle, CoreError>:
    // новая личность; seedWords = null — ядро сгенерирует 24 слова само.
    fun identityCreate(seedWords: List<String>?): DomainResult<IdentityHandleRecord> =
        throw IllegalStateException("шлюз не проводит identityCreate")

    // identity_restore(seed_words) -> Result<IdentityHandle, CoreError>:
    // восстановление личности по seed-фразе на другом своём устройстве (C2).
    fun identityRestore(seedWords: List<String>): DomainResult<IdentityHandleRecord> =
        throw IllegalStateException("шлюз не проводит identityRestore")

    // --- Store-and-forward (линия Ф6, аддитивный экспорт A1 вне C5 v2) ---
    // Default намеренно бросает (БЛОКЕР №27): инкремент интерфейса не ломает
    // компиляцию клиентских фейков, вызов без реализации — явный отказ.

    // sf_seal_blob(recipient_key, plaintext, ttl_ms) -> Result<Vec<u8>, CoreError>:
    // запечатать конверт в SF-блоб v1 для офлайн-адресата; ttlMs=0 — дефолт ядра.
    fun sfSealBlob(
        recipientKey: ByteArray,
        plaintext: ByteArray,
        ttlMs: Long
    ): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит sfSealBlob")

    // sf_push_blob(peer_key, blob) -> Result<(), CoreError>:
    // передать блоб на удержание онлайн-пиру.
    fun sfPushBlob(peerKey: ByteArray, blob: ByteArray): DomainResult<Unit> =
        throw IllegalStateException("шлюз не проводит sfPushBlob")

    // sf_request_blobs(peer_key) -> Result<(), CoreError>:
    // запросить у持ателя свои блобы; принятые приходят через sfNextBlob.
    fun sfRequestBlobs(peerKey: ByteArray): DomainResult<Unit> =
        throw IllegalStateException("шлюз не проводит sfRequestBlobs")

    // sf_open_blob(sender_key, blob) -> Result<Vec<u8>, CoreError>:
    // открыть полученный блоб; успех — сырые байты конверта для приёмного пути.
    fun sfOpenBlob(senderKey: ByteArray, blob: ByteArray): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит sfOpenBlob")

    // sf_next_blob(timeout_ms) -> Option<SfBlob>: принятый блоб (адресат — мы)
    // с таймаутом; null по таймауту либо когда ядро не запущено.
    fun sfNextBlob(timeoutMs: Int): SfBlobRecord? =
        throw IllegalStateException("шлюз не проводит sfNextBlob")

    // sf_held_len() -> u32: число блобов, удержанных этим узлом (диагностика Ф6).
    fun sfHeldLen(): UInt =
        throw IllegalStateException("шлюз не проводит sfHeldLen")

    // export_send_log() -> Vec<u8>: выгрузить журнал отправки в переносимый
    // формат (durable-resume медиа после рестарта). Пустой массив — ядро не
    // запущено либо журнал пуст.
    fun exportSendLog(): ByteArray =
        throw IllegalStateException("шлюз не проводит exportSendLog")

    // restore_send_log(journal) -> Result<(), CoreError>: влить восстановленный
    // журнал отправки; битый журнал — отказ (C7).
    fun restoreSendLog(journal: ByteArray): DomainResult<Unit> =
        throw IllegalStateException("шлюз не проводит restoreSendLog")

    // --- Шифрование покоя хранилища (C6.3, option C, аддитивный экспорт вне C5 v2) ---
    // Тонкие обёртки над spider_crypto::storage_crypto; сигнатуры один в один с
    // экспортом api.rs (список для A1/A2 — DESIGN-storage-v4-seal.md §2).
    // Default намеренно бросает (БЛОКЕР №27): инкремент интерфейса не ломает
    // компиляцию клиентских фейков, вызов без реализации — явный отказ.

    // storage_derive_key(pin, salt, m_cost_kib, t_cost, p_cost) -> Result<StorageKeyHandle, CoreError>:
    // Argon2id(pin, salt, params) -> 32-байтный ключ внутри ядра, наружу — handle.
    fun storageDeriveKey(
        pin: ByteArray,
        salt: ByteArray,
        mCostKib: UInt,
        tCost: UInt,
        pCost: UInt
    ): DomainResult<StorageKeyHandleRecord> =
        throw IllegalStateException("шлюз не проводит storageDeriveKey")

    // storage_pin_verifier(key) -> Vec<u8> (32): HKDF от ключа, сам PIN не хранится.
    fun storagePinVerifier(key: StorageKeyHandleRecord): ByteArray =
        throw IllegalStateException("шлюз не проводит storagePinVerifier")

    // storage_verify_pin(key, expected_verifier) -> bool: сравнение в постоянном времени в ядре.
    fun storageVerifyPin(key: StorageKeyHandleRecord, expectedVerifier: ByteArray): Boolean =
        throw IllegalStateException("шлюз не проводит storageVerifyPin")

    // storage_seal_blob(key, plaintext, aad) -> Result<Vec<u8>, CoreError>:
    // AES-256-GCM, блоб v1 = version || nonce[12] || ciphertext || tag[16].
    fun storageSealBlob(
        key: StorageKeyHandleRecord,
        plaintext: ByteArray,
        aad: ByteArray
    ): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит storageSealBlob")

    // storage_open_blob(key, blob, aad) -> Result<Vec<u8>, CoreError>:
    // неверный ключ/повреждение -> CryptoDecryptFailed, чужая версия -> UnknownVersion.
    fun storageOpenBlob(
        key: StorageKeyHandleRecord,
        blob: ByteArray,
        aad: ByteArray
    ): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит storageOpenBlob")

    // --- Сопряжение устройств и резервная копия личности (C2/F14, экспорт ядра 2256b1d0) ---
    // Default намеренно бросает (БЛОКЕР №27): инкремент интерфейса не ломает
    // компиляцию клиентских фейков, вызов без реализации — явный отказ.

    // pairing_session_new() -> Vec<u8>: 32 байта сессии из CSPRNG ядра.
    fun pairingSessionNew(): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит pairingSessionNew")

    // identity_device_keys(device_index) -> Result<DevicePairingKeys, CoreError>:
    // публичные ключи устройства личности, секреты не покидают ядро.
    fun identityDeviceKeys(deviceIndex: UInt): DomainResult<DevicePairingKeysRecord> =
        throw IllegalStateException("шлюз не проводит identityDeviceKeys")

    // identity_seed_words() -> Result<Vec<String>, CoreError>: фраза для показа
    // пользователю при резервном копировании (F14).
    fun identitySeedWords(): DomainResult<List<String>> =
        throw IllegalStateException("шлюз не проводит identitySeedWords")

    // identity_fingerprint() -> Result<String, CoreError>: канонический отпечаток
    // личности; паритет с IdentityBackup.seedFingerprint.
    fun identityFingerprint(): DomainResult<String> =
        throw IllegalStateException("шлюз не проводит identityFingerprint")

    // --- Файловая передача (Ф5/F-z55, экспорт ядра file_*) ---

    // file_send_chunk(peer_key, transfer_id, index, total, blob, chain_hash).
    fun fileSendChunk(
        peerKey: ByteArray,
        transferId: ByteArray,
        index: ULong,
        total: ULong,
        blob: ByteArray,
        chainHash: ByteArray
    ): DomainResult<Unit> =
        throw IllegalStateException("шлюз не проводит fileSendChunk")

    // file_want_chunks(peer_key, transfer_id, indices): докачка недостающих чанков.
    fun fileWantChunks(
        peerKey: ByteArray,
        transferId: ByteArray,
        indices: List<ULong>
    ): DomainResult<Unit> =
        throw IllegalStateException("шлюз не проводит fileWantChunks")

    // file_chunk_plan(len) -> Result<FileChunkPlanRecord, CoreError>.
    fun fileChunkPlan(len: ULong): DomainResult<FileChunkPlanRecord> =
        throw IllegalStateException("шлюз не проводит fileChunkPlan")

    // file_seal_chunks(transfer_id, plaintext): AEAD-нарезка ключом файла внутри ядра.
    fun fileSealChunks(
        transferId: ByteArray,
        plaintext: ByteArray
    ): DomainResult<List<FileChunkOutRecord>> =
        throw IllegalStateException("шлюз не проводит fileSealChunks")

    // file_take_completed() -> Vec<CompletedFileRecord>: забрать собранные передачи.
    fun fileTakeCompleted(): List<CompletedFileRecord> =
        throw IllegalStateException("шлюз не проводит fileTakeCompleted")

    // file_export_sent_progress(peer_key, transfer_id) -> Option<Vec<u8>>: байты
    // колонки sent_chunks ядра; null — передача ядру неизвестна, старт с нуля.
    fun fileExportSentProgress(
        peerKey: ByteArray,
        transferId: ByteArray
    ): ByteArray? =
        throw IllegalStateException("шлюз не проводит fileExportSentProgress")

    // file_restore_sent_progress(peer_key, transfer_id, bitmap) -> Result<(), CoreError>:
    // влить bitmap отправленных чанков обратно в ядро после рестарта приложения.
    fun fileRestoreSentProgress(
        peerKey: ByteArray,
        transferId: ByteArray,
        bitmap: ByteArray
    ): DomainResult<Unit> =
        throw IllegalStateException("шлюз не проводит fileRestoreSentProgress")

    // file_resume_from_chunk(peer_key, transfer_id) -> Option<u64>: номер чанка
    // продолжения по прогрессу durable-resume; null — передача неизвестна.
    fun fileResumeFromChunk(
        peerKey: ByteArray,
        transferId: ByteArray
    ): ULong? =
        throw IllegalStateException("шлюз не проводит fileResumeFromChunk")

    // --- Сигналинг звонка (C3, конверты type = 0x09) ---
    // Форма кадра — доменная CallSignalOp (RoomOpsCodec): второго представления
    // того же провода в домене нет намеренно (F-z55).

    // call_signal_encode(signal) -> Result<Vec<u8>, CoreError>: кадр в payload конверта.
    fun callSignalEncode(op: CallSignalOp): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит callSignalEncode")

    // call_signal_decode(payload) -> Result<CallSignalRecord, CoreError>.
    fun callSignalDecode(payload: ByteArray): DomainResult<CallSignalOp> =
        throw IllegalStateException("шлюз не проводит callSignalDecode")

    // call_envelope_build(...) -> Result<Vec<u8>, CoreError>: конверт C1 с типом 0x09,
    // подпись нулевая — её ставит доменный слой автора до channel_send (C1).
    fun callEnvelopeBuild(
        roomId: ByteArray,
        authorKey: ByteArray,
        seq: ULong,
        prevHash: ByteArray,
        timestampMs: Long,
        op: CallSignalOp
    ): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит callEnvelopeBuild")

    // --- Аудиокадры звонка (Ф5, F-z55; call-audio-spec v1) ---
    // Кадр 0x09/0x04: PCM int16 LE, интерлирные сэмплы. Клиенты зовут биндинги
    // напрямую (как SF-операции), шлюз держит паритет границы.

    // call_audio_encode(frame) -> Result<Vec<u8>, CoreError>: кадр в payload конверта.
    fun callAudioEncode(frame: AudioFrameRecord): DomainResult<ByteArray> =
        throw IllegalStateException("шлюз не проводит callAudioEncode")

    // call_audio_decode(payload) -> Result<AudioFrameRecord, CoreError>.
    fun callAudioDecode(payload: ByteArray): DomainResult<AudioFrameRecord> =
        throw IllegalStateException("шлюз не проводит callAudioDecode")

    // call_audio_is_audio(payload) -> bool: быстрый отсев аудиокадров по подтипу.
    fun callAudioIsAudio(payload: ByteArray): Boolean =
        throw IllegalStateException("шлюз не проводит callAudioIsAudio")
}
