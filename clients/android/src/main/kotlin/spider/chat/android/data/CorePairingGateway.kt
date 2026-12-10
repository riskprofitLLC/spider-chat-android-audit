package spider.chat.android.data

import uniffi.spider_core.CoreException.CryptoDecryptFailed
import uniffi.spider_core.CoreException.CryptoHandshakeFailed
import uniffi.spider_core.CoreException.CryptoIdentityMismatch
import uniffi.spider_core.CoreException.ProtocolBadEnvelope
import uniffi.spider_core.CoreException.ProtocolBadSignature
import uniffi.spider_core.CoreException.ProtocolReplayDetected
import uniffi.spider_core.CoreException.ProtocolUnknownType
import uniffi.spider_core.CoreException.ProtocolUnknownVersion
import uniffi.spider_core.CoreException.StorageCorruptionDetected
import uniffi.spider_core.CoreException.StorageMigrationFailed
import uniffi.spider_core.CoreException.TransportHolePunchFailed
import uniffi.spider_core.CoreException.TransportNoRoute
import uniffi.spider_core.CoreException.TransportRelayFallback
import uniffi.spider_core.CoreException.TransportTimeout

// Результат вызова крипто-API сопряжения (C2): либо значение, либо причина отказа.
// Экран показывает причину словами — успех не имитируется ни на одном шаге.
sealed interface PairingOutcome<out T> {
    data class Done<out T>(val value: T) : PairingOutcome<T>
    data class Refused(val reason: String) : PairingOutcome<Nothing>
}

// Публичные ключи устройства личности по индексу (C2): форма зоны клиента.
data class DevicePairingKeysRecord(
    val deviceIndex: UInt,
    val ed25519Public: ByteArray,
    val x25519Public: ByteArray
) {
    override fun equals(other: Any?): Boolean =
        other is DevicePairingKeysRecord &&
            deviceIndex == other.deviceIndex &&
            ed25519Public.contentEquals(other.ed25519Public) &&
            x25519Public.contentEquals(other.x25519Public)

    override fun hashCode(): Int =
        (deviceIndex.hashCode() * 31 + ed25519Public.contentHashCode()) * 31 +
            x25519Public.contentHashCode()
}

// Открытый запечатанный ответ trusted-устройства (C2, операция 2 спеки).
data class PairingReplyRecord(
    val status: UByte,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean =
        other is PairingReplyRecord && status == other.status && payload.contentEquals(other.payload)

    override fun hashCode(): Int = (status.hashCode() * 31) + payload.contentHashCode()
}

// Крипто-API сопряжения и резервной копии личности ядра (C2/F14). Интерфейс в зоне:
// CoreGateway в shared не расширяется — как и для call/file слоёв ядра (F-z55).
interface CorePairingGateway {

    // Новая сессия сопряжения: 32 случайных байта из CSPRNG ядра.
    fun pairingSessionNew(): PairingOutcome<ByteArray>

    // Публичные ключи устройства личности по индексу (0 — primary).
    fun identityDeviceKeys(deviceIndex: UInt): PairingOutcome<DevicePairingKeysRecord>

    // Seed-фраза личности для резервной копии (24 слова). Секрет: вызывающая сторона
    // обязана не логировать его и не писать в отчёты.
    fun identitySeedWords(): PairingOutcome<List<String>>

    // Канонический отпечаток фразы (SHA-256-hex) — паритет с IdentityBackup.shared.
    fun identityFingerprint(): PairingOutcome<String>

    // Payload гранта связки для конверта 0x10 (trusted-сторона).
    fun deviceLinkGrantPayload(
        linkedDeviceKey: ByteArray,
        deviceIndex: UInt
    ): PairingOutcome<ByteArray>

    // Payload запечатанного ответа кандидату для конверта 0x10 (trusted-сторона).
    fun deviceLinkReplyPayload(
        sessionBytes32: ByteArray,
        candidateX25519Key: ByteArray,
        status: UByte,
        payload: ByteArray
    ): PairingOutcome<ByteArray>

    // Открытие запечатанного ответа секретом устройства кандидата.
    fun deviceLinkOpenReply(
        sessionBytes32: ByteArray,
        trustedX25519Key: ByteArray,
        replyPayload: ByteArray,
        deviceIndex: UInt
    ): PairingOutcome<PairingReplyRecord>

    // Проверка гранта для материала, пришедшего НЕ конвертом (кандидат).
    fun deviceLinkVerifyGrant(
        primaryPublicKey: ByteArray,
        linkedDeviceKey: ByteArray,
        deviceIndex: UInt,
        timestampMs: Long,
        signature: ByteArray
    ): PairingOutcome<Unit>
}

// Реальный шлюз поверх аддитивного uniffi-экспорта ядра (C2/F14, коммит A4 2256b1d0).
class UniffiCorePairingGateway : CorePairingGateway {

    override fun pairingSessionNew(): PairingOutcome<ByteArray> =
        call { uniffi.spider_core.pairingSessionNew() }

    override fun identityDeviceKeys(deviceIndex: UInt): PairingOutcome<DevicePairingKeysRecord> =
        call { toRecord(uniffi.spider_core.identityDeviceKeys(deviceIndex)) }

    override fun identitySeedWords(): PairingOutcome<List<String>> =
        call { uniffi.spider_core.identitySeedWords() }

    override fun identityFingerprint(): PairingOutcome<String> =
        call { uniffi.spider_core.identityFingerprint() }

    override fun deviceLinkGrantPayload(
        linkedDeviceKey: ByteArray,
        deviceIndex: UInt
    ): PairingOutcome<ByteArray> = call {
        uniffi.spider_core.deviceLinkGrantPayload(linkedDeviceKey, deviceIndex)
    }

    override fun deviceLinkReplyPayload(
        sessionBytes32: ByteArray,
        candidateX25519Key: ByteArray,
        status: UByte,
        payload: ByteArray
    ): PairingOutcome<ByteArray> = call {
        uniffi.spider_core.deviceLinkReplyPayload(
            sessionBytes32, candidateX25519Key, status, payload
        )
    }

    override fun deviceLinkOpenReply(
        sessionBytes32: ByteArray,
        trustedX25519Key: ByteArray,
        replyPayload: ByteArray,
        deviceIndex: UInt
    ): PairingOutcome<PairingReplyRecord> = call {
        val reply = uniffi.spider_core.deviceLinkOpenReply(
            sessionBytes32, trustedX25519Key, replyPayload, deviceIndex
        )
        PairingReplyRecord(reply.status, reply.payload)
    }

    override fun deviceLinkVerifyGrant(
        primaryPublicKey: ByteArray,
        linkedDeviceKey: ByteArray,
        deviceIndex: UInt,
        timestampMs: Long,
        signature: ByteArray
    ): PairingOutcome<Unit> = call {
        uniffi.spider_core.deviceLinkVerifyGrant(
            primaryPublicKey, linkedDeviceKey, deviceIndex, timestampMs, signature
        )
    }

    private inline fun <T> call(block: () -> T): PairingOutcome<T> =
        try {
            PairingOutcome.Done(block())
        } catch (e: Throwable) {
            PairingOutcome.Refused(pairingRefusalReason(e))
        }
}

// Запись биндингов -> запись зоны клиента (чистая функция, тест без нативной библиотеки).
internal fun toRecord(keys: uniffi.spider_core.DevicePairingKeys): DevicePairingKeysRecord =
    DevicePairingKeysRecord(
        deviceIndex = keys.deviceIndex,
        ed25519Public = keys.ed25519Public,
        x25519Public = keys.x25519Public
    )

// Причина отказа вызова ядра словами пользователя (таксономия C7). Причина называется
// явно — молчаливого «не получилось» на пути сопряжения нет.
internal fun pairingRefusalReason(e: Throwable): String = when (e) {
    is ProtocolBadEnvelope ->
        "ядро отвергло материал по структуре (BadEnvelope): длина или раскладка полей не по спеке"
    is ProtocolBadSignature ->
        "подпись гранта не провернулась (BadSignature): материал не от доверенного primary"
    is ProtocolReplayDetected ->
        "повторная доставка материала по той же сессии (ReplayDetected)"
    is ProtocolUnknownVersion ->
        "неизвестная версия формата материала (UnknownVersion)"
    is ProtocolUnknownType ->
        "неизвестный тип операции связки (UnknownType)"
    is CryptoDecryptFailed ->
        "ответ не открылся на ключе этого устройства (DecryptFailed): чужая сессия, порча байт" +
            " либо ответ адресован другому устройству"
    is CryptoHandshakeFailed ->
        "криптообмен сопряжения не сложился (HandshakeFailed)"
    is CryptoIdentityMismatch ->
        "личность в ядре не создана и не восстановлена (IdentityMismatch): пройдите онбординг"
    is TransportNoRoute -> "нет маршрута до устройства (NoRoute)"
    is TransportHolePunchFailed -> "прямой путь не установлен (HolePunchFailed)"
    is TransportRelayFallback -> "связь ушла на релей (RelayFallback)"
    is TransportTimeout -> "истекло ожидание устройства (Timeout)"
    is StorageMigrationFailed -> "хранилище личности недоступно (MigrationFailed)"
    is StorageCorruptionDetected -> "хранилище личности повреждено (CorruptionDetected)"
    else -> e.message?.takeIf { it.isNotBlank() }
        ?: ("ядро отказало без пояснения (" + e::class.simpleName + ")")
}
