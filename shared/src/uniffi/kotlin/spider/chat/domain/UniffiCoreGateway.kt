package spider.chat.domain

import uniffi.spider_core.ChannelHandle
import uniffi.spider_core.CoreConfig
import uniffi.spider_core.CoreException
import uniffi.spider_core.CoreException.TransportNoRoute
import uniffi.spider_core.CoreException.TransportHolePunchFailed
import uniffi.spider_core.CoreException.TransportRelayFallback
import uniffi.spider_core.CoreException.TransportTimeout
import uniffi.spider_core.CoreException.ProtocolBadEnvelope
import uniffi.spider_core.CoreException.ProtocolBadSignature
import uniffi.spider_core.CoreException.ProtocolReplayDetected
import uniffi.spider_core.CoreException.ProtocolUnknownVersion
import uniffi.spider_core.CoreException.ProtocolUnknownType
import uniffi.spider_core.CoreException.CryptoHandshakeFailed
import uniffi.spider_core.CoreException.CryptoDecryptFailed
import uniffi.spider_core.CoreException.CryptoIdentityMismatch
import uniffi.spider_core.CoreException.StorageMigrationFailed
import uniffi.spider_core.CoreException.StorageCorruptionDetected
import uniffi.spider_core.uniffiEnsureInitialized
import java.io.File

// Реальная реализация CoreGateway над сгенерированными uniffi-биндингами spider-core (C5 v2).
// Делегирует все вызовы в нативный крейт spider-core (libspider_core.so) через JNA.
//
// Путь к нативной библиотеке:
//   переменная окружения SPIDER_CORE_LIB > системное свойство spider.core.lib >
//   target/debug/libspider_core.so относительно рабочей директории (для jvm-тестов —
//   корень репозитория, см. workingDir в shared/build.gradle.kts).
// Значение записывается в системное свойство uniffi.component.spider_core.libraryOverride,
// которое биндинги читают при загрузке; уже заданное свойство (например, из jvmArgs) не переопределяется.
//
// Ошибки CoreException маппятся на доменные CoreError по таксономии C7 (коды 0x0101..0x0402,
// core-taxonomy §1). События CoreEvent маппятся на CoreEventRecord (форма uniffi-экспорта);
// доменная форма с hex-полями (core-taxonomy §3) получается в RealTransportRepository.toDomainEvent.
// Временные расхождения с экспортом (viaRelay=false, author_key="", причина="")
// зафиксированы как требующие инкремента экспорта (ответ оператора, п.4).

class UniffiCoreGateway : CoreGateway {

    init {
        if (System.getProperty("uniffi.component.spider_core.libraryOverride") == null) {
            val libPath = System.getenv("SPIDER_CORE_LIB")
                ?: System.getProperty("spider.core.lib")
                ?: defaultCoreLibPath()
            System.setProperty("uniffi.component.spider_core.libraryOverride", libPath)
        }
        // Загружает нативную библиотеку и проверяет контрольные суммы API uniffi (C5).
        uniffiEnsureInitialized()
    }

    // target/debug/libspider_core.so относительно рабочей директории (корня проекта).
    private fun defaultCoreLibPath(): String =
        File(System.getProperty("user.dir"), "target/debug/libspider_core.so").absolutePath

    override fun coreStart(config: CoreConfigRecord): DomainResult<Unit> {
        return try {
            uniffi.spider_core.coreStart(coreConfigOf(config))
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // Спаривание устройств (C2/F-z51): сборка payload'ов гранта и ответа ядром.
    override fun deviceLinkGrantPayload(
        linkedDeviceKey: ByteArray,
        deviceIndex: UInt
    ): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(
                uniffi.spider_core.deviceLinkGrantPayload(linkedDeviceKey, deviceIndex)
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun deviceLinkReplyPayload(
        sessionBytes32: ByteArray,
        candidateX25519Key: ByteArray,
        status: UByte,
        payload: ByteArray
    ): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(
                uniffi.spider_core.deviceLinkReplyPayload(
                    sessionBytes32, candidateX25519Key, status, payload
                )
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // Состав связок личности (C2/F-z51): записи биндингов -> доменные.
    override fun deviceLinkGrants(): DomainResult<List<DeviceLinkGrantRecord>> {
        return try {
            DomainResult.Success(
                uniffi.spider_core.deviceLinkListGrants().map { grant ->
                    DeviceLinkGrantRecord(
                        linkedDeviceKey = grant.linkedDeviceKey,
                        deviceIndex = grant.deviceIndex,
                        timestampMs = grant.timestampMs
                    )
                }
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun coreStop() {
        uniffi.spider_core.coreStop()
    }

    override fun swarmAnnounce(): DomainResult<Unit> {
        return try {
            uniffi.spider_core.swarmAnnounce()
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun peerLookup(keyBytes: ByteArray): DomainResult<List<String>> {
        return try {
            DomainResult.Success(uniffi.spider_core.peerLookup(keyBytes))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun coreLastErrorReason(): String? =
        uniffi.spider_core.coreLastErrorReason()

    // Свой X25519 публичный ключ устройства (B1): адресация SF-блобов идёт им,
    // а не ed25519 авторским ключом конверта.
    override fun coreX25519Public(): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(uniffi.spider_core.`coreX25519Public`())
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // Эффективный ed25519 авторский ключ исходящих конвертов (F-07).
    override fun coreAuthorKey(): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(uniffi.spider_core.`coreAuthorKey`())
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun channelOpen(roomId: ByteArray): DomainResult<ChannelHandleRecord> {
        return try {
            val handle = uniffi.spider_core.channelOpen(roomId)
            DomainResult.Success(ChannelHandleRecord(handle.roomIdBytes32))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun channelSend(
        channel: ChannelHandleRecord,
        envelopeBytes: ByteArray
    ): DomainResult<Unit> {
        return try {
            uniffi.spider_core.channelSend(
                ChannelHandle(channel.roomIdBytes32),
                envelopeBytes
            )
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun events(): EventPuller {
        val stream = uniffi.spider_core.events()
        return EventPuller { timeoutMs ->
            val event = stream.next(timeoutMs.toUInt())
            if (event == null) null else coreEventToDomainRecord(event) // null — вариант ядра без маппинга; пропуск
        }
    }

    // --- Идентичность (C2, резервная копия seed, Ф7) ---

    override fun identityCreate(seedWords: List<String>?): DomainResult<IdentityHandleRecord> {
        return try {
            val handle = uniffi.spider_core.identityCreate(seedWords)
            DomainResult.Success(IdentityHandleRecord(handle.keyBytes32Pubkey))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun identityRestore(seedWords: List<String>): DomainResult<IdentityHandleRecord> {
        return try {
            val handle = uniffi.spider_core.identityRestore(seedWords)
            DomainResult.Success(IdentityHandleRecord(handle.keyBytes32Pubkey))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // --- Store-and-forward (линия Ф6, аддитивный uniffi-экспорт A1 вне C5 v2) ---

    override fun sfSealBlob(
        recipientKey: ByteArray,
        plaintext: ByteArray,
        ttlMs: Long
    ): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(
                uniffi.spider_core.sfSealBlob(recipientKey, plaintext, ttlMs.toULong())
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun sfPushBlob(peerKey: ByteArray, blob: ByteArray): DomainResult<Unit> {
        return try {
            uniffi.spider_core.sfPushBlob(peerKey, blob)
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun sfRequestBlobs(peerKey: ByteArray): DomainResult<Unit> {
        return try {
            uniffi.spider_core.sfRequestBlobs(peerKey)
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun sfOpenBlob(senderKey: ByteArray, blob: ByteArray): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(uniffi.spider_core.sfOpenBlob(senderKey, blob))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun sfNextBlob(timeoutMs: Int): SfBlobRecord? =
        uniffi.spider_core.sfNextBlob(timeoutMs.toUInt())?.let { blob ->
            SfBlobRecord(
                senderKeyBytes32 = blob.senderKeyBytes32,
                blob = blob.blob
            )
        }

    override fun sfHeldLen(): UInt = uniffi.spider_core.sfHeldLen()

    override fun exportSendLog(): ByteArray = uniffi.spider_core.`exportSendLog`()

    override fun restoreSendLog(journal: ByteArray): DomainResult<Unit> {
        return try {
            uniffi.spider_core.`restoreSendLog`(journal)
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // --- Шифрование покоя хранилища (C6.3, экспорты A1 ab08d3d, аддитивно вне C5 v2) ---
    // Ключ ходит как байты (форма экспортов): StorageKeyHandleRecord — обёртка над ними.

    override fun storageDeriveKey(
        pin: ByteArray,
        salt: ByteArray,
        mCostKib: UInt,
        tCost: UInt,
        pCost: UInt
    ): DomainResult<StorageKeyHandleRecord> {
        return try {
            val header = uniffi.spider_core.StorageHeaderRecord(
                salt = salt,
                params = uniffi.spider_core.StorageParamsRecord(
                    mCostKib = mCostKib,
                    tCost = tCost,
                    pCost = pCost
                )
            )
            DomainResult.Success(
                StorageKeyHandleRecord(uniffi.spider_core.`storageDeriveKey`(pin, header))
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun storagePinVerifier(key: StorageKeyHandleRecord): ByteArray =
        uniffi.spider_core.`storagePinVerifier`(key.keyBytes32)

    override fun storageVerifyPin(key: StorageKeyHandleRecord, expectedVerifier: ByteArray): Boolean =
        uniffi.spider_core.`storageVerifyPin`(key.keyBytes32, expectedVerifier)

    override fun storageSealBlob(
        key: StorageKeyHandleRecord,
        plaintext: ByteArray,
        aad: ByteArray
    ): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(
                uniffi.spider_core.`storageSealBlob`(key.keyBytes32, plaintext, aad)
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

 override fun storageOpenBlob(
        key: StorageKeyHandleRecord,
        blob: ByteArray,
        aad: ByteArray
    ): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(
                uniffi.spider_core.`storageOpenBlob`(key.keyBytes32, blob, aad)
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // --- Сопряжение и резервная копия личности (C2/F14, экспорт ядра 2256b1d0) ---

    override fun pairingSessionNew(): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(uniffi.spider_core.`pairingSessionNew`())
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun identityDeviceKeys(deviceIndex: UInt): DomainResult<DevicePairingKeysRecord> {
        return try {
            val keys = uniffi.spider_core.`identityDeviceKeys`(deviceIndex)
            DomainResult.Success(
                DevicePairingKeysRecord(
                    deviceIndex = keys.deviceIndex,
                    ed25519Public = keys.ed25519Public,
                    x25519Public = keys.x25519Public
                )
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun identitySeedWords(): DomainResult<List<String>> {
        return try {
            DomainResult.Success(uniffi.spider_core.`identitySeedWords`())
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // Канонический отпечаток личности считает ядро: домен не держит вторую
    // реализацию той же деривации (паритет с IdentityBackup.seedFingerprint).
    override fun identityFingerprint(): DomainResult<String> {
        return try {
            DomainResult.Success(uniffi.spider_core.`identityFingerprint`())
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // --- Файловая передача (Ф5/F-z55, экспорт ядра file_*) ---

    override fun fileSendChunk(
        peerKey: ByteArray,
        transferId: ByteArray,
        index: ULong,
        total: ULong,
        blob: ByteArray,
        chainHash: ByteArray
    ): DomainResult<Unit> {
        return try {
            uniffi.spider_core.`fileSendChunk`(peerKey, transferId, index, total, blob, chainHash)
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun fileWantChunks(
        peerKey: ByteArray,
        transferId: ByteArray,
        indices: List<ULong>
    ): DomainResult<Unit> {
        return try {
            uniffi.spider_core.`fileWantChunks`(peerKey, transferId, indices)
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun fileChunkPlan(len: ULong): DomainResult<FileChunkPlanRecord> {
        return try {
            val plan = uniffi.spider_core.`fileChunkPlan`(len)
            DomainResult.Success(
                FileChunkPlanRecord(
                    chunkSize = plan.chunkSize,
                    total = plan.total,
                    bounds = plan.bounds.map { FileChunkBoundRecord(offset = it.offset, len = it.len) }
                )
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun fileSealChunks(
        transferId: ByteArray,
        plaintext: ByteArray
    ): DomainResult<List<FileChunkOutRecord>> {
        return try {
            DomainResult.Success(
                uniffi.spider_core.`fileSealChunks`(transferId, plaintext).map { chunk ->
                    FileChunkOutRecord(
                        index = chunk.index,
                        total = chunk.total,
                        blob = chunk.blob,
                        chainHash = chunk.chainHash
                    )
                }
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun fileTakeCompleted(): List<CompletedFileRecord> =
        uniffi.spider_core.`fileTakeCompleted`().map { record ->
            CompletedFileRecord(
                data = record.data,
                transferId = record.transferId,
                finalHash = record.finalHash
            )
        }

    // Прогресс отправки медиа (§Ф5, durable-resume): байты колонки sent_chunks
    // живут на хосте (C6), ядро только отдаёт и принимает их обратно.
    override fun fileExportSentProgress(peerKey: ByteArray, transferId: ByteArray): ByteArray? =
        uniffi.spider_core.`fileExportSentProgress`(peerKey, transferId)

    override fun fileRestoreSentProgress(
        peerKey: ByteArray,
        transferId: ByteArray,
        bitmap: ByteArray
    ): DomainResult<Unit> {
        return try {
            uniffi.spider_core.`fileRestoreSentProgress`(peerKey, transferId, bitmap)
            DomainResult.Success(Unit)
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun fileResumeFromChunk(peerKey: ByteArray, transferId: ByteArray): ULong? =
        uniffi.spider_core.`fileResumeFromChunk`(peerKey, transferId)

    // --- Сигналинг звонка (C3, конверты type = 0x09) ---

    override fun callSignalEncode(op: CallSignalOp): DomainResult<ByteArray> {
        // Версию кадра пишет ядро: расхождение с доменной константой — отказ,
        // а не молчаливая перезапись (F-z55).
        if (op.version != RoomOpsCodec.CALL_SIGNAL_VERSION) {
            return DomainResult.Error(
                CoreError.Protocol.UnknownVersion("call_signal: версия ${op.version}")
            )
        }
        return try {
            DomainResult.Success(
                uniffi.spider_core.`callSignalEncode`(callSignalRecordOf(op))
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun callSignalDecode(payload: ByteArray): DomainResult<CallSignalOp> {
        return try {
            DomainResult.Success(callSignalOpOf(uniffi.spider_core.`callSignalDecode`(payload)))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun callEnvelopeBuild(
        roomId: ByteArray,
        authorKey: ByteArray,
        seq: ULong,
        prevHash: ByteArray,
        timestampMs: Long,
        op: CallSignalOp
    ): DomainResult<ByteArray> {
        if (op.version != RoomOpsCodec.CALL_SIGNAL_VERSION) {
            return DomainResult.Error(
                CoreError.Protocol.UnknownVersion("call_signal: версия ${op.version}")
            )
        }
        return try {
            DomainResult.Success(
                uniffi.spider_core.`callEnvelopeBuild`(
                    roomId, authorKey, seq, prevHash, timestampMs, callSignalRecordOf(op)
                )
            )
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    // --- Аудиокадры звонка (Ф5, F-z55; call-audio-spec v1) ---

    override fun callAudioEncode(frame: uniffi.spider_core.AudioFrameRecord): DomainResult<ByteArray> {
        return try {
            DomainResult.Success(uniffi.spider_core.`callAudioEncode`(frame))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun callAudioDecode(payload: ByteArray): DomainResult<uniffi.spider_core.AudioFrameRecord> {
        return try {
            DomainResult.Success(uniffi.spider_core.`callAudioDecode`(payload))
        } catch (e: CoreException) {
            DomainResult.Error(coreErrorFromException(e))
        }
    }

    override fun callAudioIsAudio(payload: ByteArray): Boolean =
        uniffi.spider_core.`callAudioIsAudio`(payload)

    // --- маппинг ошибок: CoreException -> CoreError (таблица C7 / core-taxonomy §1) ---
    private fun coreErrorFromException(e: CoreException): CoreError {
        return when (e) {
            is TransportNoRoute -> CoreError.Transport.NoRoute(e.message)
            is TransportHolePunchFailed -> CoreError.Transport.HolePunchFailed(e.message)
            is TransportRelayFallback -> CoreError.Transport.RelayFallback(e.message)
            is TransportTimeout -> CoreError.Transport.Timeout(e.message)
            is ProtocolBadEnvelope -> CoreError.Protocol.BadEnvelope(e.message)
            is ProtocolBadSignature -> CoreError.Protocol.BadSignature(e.message)
            is ProtocolReplayDetected -> CoreError.Protocol.ReplayDetected(e.message)
            is ProtocolUnknownVersion -> CoreError.Protocol.UnknownVersion(e.message)
            is ProtocolUnknownType -> CoreError.Protocol.UnknownType(e.message)
            is CryptoHandshakeFailed -> CoreError.Crypto.HandshakeFailed(e.message)
            is CryptoDecryptFailed -> CoreError.Crypto.DecryptFailed(e.message)
            is CryptoIdentityMismatch -> CoreError.Crypto.IdentityMismatch(e.message)
            is StorageMigrationFailed -> CoreError.Storage.MigrationFailed(e.message)
            is StorageCorruptionDetected -> CoreError.Storage.CorruptionDetected(e.message)
        }
    }

}

// Маппинг кадра сигналинга домен <-> биндинги: чистые функции без нативной
// библиотеки, проводка проверяется в jvmTest (прецедент coreConfigOf).
internal fun callSignalRecordOf(op: CallSignalOp): uniffi.spider_core.CallSignalRecord =
    uniffi.spider_core.CallSignalRecord(
        kind = when (op.kind) {
            CallSignalKind.OFFER -> uniffi.spider_core.CallKindRecord.OFFER
            CallSignalKind.ANSWER -> uniffi.spider_core.CallKindRecord.ANSWER
            CallSignalKind.ICE_CANDIDATE -> uniffi.spider_core.CallKindRecord.ICE_CANDIDATE
            CallSignalKind.BYE -> uniffi.spider_core.CallKindRecord.BYE
            CallSignalKind.DECLINE -> uniffi.spider_core.CallKindRecord.DECLINE
        },
        sessionId = RoomOpsCodec.hexToBytes(op.sessionIdHex),
        seq = op.seq.toULong(),
        body = when (val body = op.body) {
            is CallSignalBody.Offer -> uniffi.spider_core.CallBodyRecord.Sdp(body.sdp)
            is CallSignalBody.Answer -> uniffi.spider_core.CallBodyRecord.Sdp(body.sdp)
            is CallSignalBody.IceCandidate -> uniffi.spider_core.CallBodyRecord.Ice(
                uniffi.spider_core.IceCandidateRecord(
                    candidate = body.candidate,
                    sdpMid = body.sdpMid,
                    sdpMlineIndex = body.sdpMLineIndex.toUInt()
                )
            )
            CallSignalBody.Empty -> uniffi.spider_core.CallBodyRecord.Empty
        }
    )

internal fun callSignalOpOf(record: uniffi.spider_core.CallSignalRecord): CallSignalOp {
    val kind = when (record.kind) {
        uniffi.spider_core.CallKindRecord.OFFER -> CallSignalKind.OFFER
        uniffi.spider_core.CallKindRecord.ANSWER -> CallSignalKind.ANSWER
        uniffi.spider_core.CallKindRecord.ICE_CANDIDATE -> CallSignalKind.ICE_CANDIDATE
        uniffi.spider_core.CallKindRecord.BYE -> CallSignalKind.BYE
        uniffi.spider_core.CallKindRecord.DECLINE -> CallSignalKind.DECLINE
    }
    val body = when (val body = record.body) {
        is uniffi.spider_core.CallBodyRecord.Sdp ->
            if (kind == CallSignalKind.OFFER) CallSignalBody.Offer(body.v1)
            else CallSignalBody.Answer(body.v1)
        is uniffi.spider_core.CallBodyRecord.Ice -> CallSignalBody.IceCandidate(
            candidate = body.v1.candidate,
            sdpMid = body.v1.sdpMid,
            sdpMLineIndex = body.v1.sdpMlineIndex.toInt()
        )
        uniffi.spider_core.CallBodyRecord.Empty -> CallSignalBody.Empty
    }
    return CallSignalOp(
        version = RoomOpsCodec.CALL_SIGNAL_VERSION,
        kind = kind,
        sessionIdHex = RoomOpsCodec.bytesToHex(record.sessionId),
        seq = record.seq.toLong(),
        body = body
    )
}

// --- маппинг событий: сгенерированный CoreEvent -> CoreEventRecord (форма uniffi-экспорта) ---
// Чистая функция без нативной библиотеки — проводка событий тестируема в jvmTest
// (прецедент coreConfigOf). CallSessionState биндингов несёт сигнальный кадр
// (offer/answer/ice-candidate/bye/decline), а не код состояния: код выводим из
// kind — offer -> CALLING, answer -> ACTIVE, bye/decline -> ENDED; ice-candidate
// состояние не меняет и отбрасывается (null). Участники событием не передаются —
// пустой список, CallLifecycle сохраняет прежний состав.
internal fun coreEventToDomainRecord(event: uniffi.spider_core.CoreEvent): CoreEventRecord? =
    when (event) {
        is uniffi.spider_core.CoreEvent.PeerConnected ->
            CoreEventRecord.PeerConnected(event.keyBytes32)
        is uniffi.spider_core.CoreEvent.PeerDisconnected ->
            CoreEventRecord.PeerDisconnected(event.keyBytes32)
        is uniffi.spider_core.CoreEvent.EnvelopeReceived ->
            CoreEventRecord.EnvelopeReceived(event.roomIdBytes32, event.envelopeBytes)
        is uniffi.spider_core.CoreEvent.DeliveryAckReceived ->
            CoreEventRecord.DeliveryAckReceived(
                roomIdBytes32 = event.roomIdBytes32,
                seqU64 = event.seqU64.toLong()
            )
        is uniffi.spider_core.CoreEvent.ChannelStateChanged ->
            CoreEventRecord.ChannelStateChanged(
                roomIdBytes32 = event.roomIdBytes32,
                stateString = event.stateString
            )
        is uniffi.spider_core.CoreEvent.FileTransferProgress ->
            CoreEventRecord.FileTransferProgress(
                transferIdBytes32 = event.transferIdBytes32,
                indexU64 = event.indexU64.toLong(),
                totalU64 = event.totalU64.toLong(),
                stateString = event.stateString
            )
        is uniffi.spider_core.CoreEvent.CallSessionState -> {
            // Код состояния выводим из сигнального кадра: offer — исходящий вызов,
            // answer — соединение установлено, bye/decline — завершение (C3 v2.2).
            // ice-candidate состояния не меняет.
            val stateCode = when (event.kindString) {
                "offer" -> CallSessionState.CALLING.code
                "answer" -> CallSessionState.ACTIVE.code
                "bye", "decline" -> CallSessionState.ENDED.code
                else -> return null
            }
            CoreEventRecord.CallSessionStateChanged(
                sessionIdBytes32 = event.sessionIdBytes32,
                stateCode = stateCode,
                participants = emptyList(),
                updatedAtMs = System.currentTimeMillis()
            )
        }
        else -> null
    }

// Маппинг доменного конфига в конфиг биндингов (F-z87): чистая функция без
// нативной библиотеки — проводка проверенного списка узлов тестируема в jvmTest.
internal fun coreConfigOf(config: CoreConfigRecord): CoreConfig =
    CoreConfig(
        bootstrapAddrs = config.bootstrapAddrs,
        relayAddrs = config.relayAddrs,
        listenAddrs = config.listenAddrs,
        verifiedBootstrapAddrs = config.verifiedBootstrapAddrs
    )
