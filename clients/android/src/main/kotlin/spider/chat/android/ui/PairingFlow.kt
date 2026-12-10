package spider.chat.android.ui

import spider.chat.android.data.CorePairingGateway
import spider.chat.android.data.PairingOutcome
import spider.chat.domain.RoomOpsCodec

// Итог принятого сопряжения (C2): контакт сохраняется только после того, как грант
// проверился подписью primary и ответ открылся на ключе устройства этого клиента.
data class AcceptedPairing(
    // ed25519 primary доверенного устройства — ключ контакта.
    val contactKeyHex: String,
    val trustedX25519Hex: String,
    val deviceIndex: UInt,
    val sessionHex: String,
    val replyPayload: ByteArray
)

// Сценарий blind-pairing C2 поверх крипто-API ядра. Каждый шаг либо настоящий вызов
// ядра, либо отказ с причиной — имитации обмена нет ни на одном пути.
class PairingFlow(private val gateway: CorePairingGateway) {

    // Кандидат, шаг 1: сессия из CSPRNG ядра (не из клиентского ГПСЧ).
    fun newSession(): PairingOutcome<ByteArray> = gateway.pairingSessionNew()

    // Кандидат, шаг 2: материал для доверенного устройства — свои публичные ключи.
    fun buildOffer(sessionBytes32: ByteArray, deviceIndex: UInt): PairingOutcome<String> {
        if (sessionBytes32.size != 32) {
            return PairingOutcome.Refused("сессия сопряжения должна быть 32 байта")
        }
        val keys = when (val v = gateway.identityDeviceKeys(deviceIndex)) {
            is PairingOutcome.Done -> v.value
            is PairingOutcome.Refused -> return v
        }
        if (keys.ed25519Public.size != 32 || keys.x25519Public.size != 32) {
            return PairingOutcome.Refused("ядро вернуло ключи устройства неожиданной длины")
        }
        return PairingOutcome.Done(
            encodePairingOffer(
                PairingOffer(
                    sessionBytes32 = sessionBytes32,
                    deviceKeyBytes32 = keys.ed25519Public,
                    x25519Bytes32 = keys.x25519Public,
                    deviceIndex = keys.deviceIndex
                )
            )
        )
    }

    // Кандидат, шаг 3: проверка гранта подписью primary и открытие ответа на своём
    // секрете устройства. Offer сверяется с ответом до крипты — перепутанный ответ
    // должен давать точную причину, а не отказ дешифровки.
    fun acceptResponse(
        offer: PairingOffer,
        responseText: String
    ): PairingOutcome<AcceptedPairing> {
        val response = when (val v = decodePairingResponse(responseText)) {
            is PairingOutcome.Done -> v.value
            is PairingOutcome.Refused -> return v
        }
        if (!response.sessionBytes32.contentEquals(offer.sessionBytes32)) {
            return PairingOutcome.Refused(
                "сессия ответа не совпадает с сессией этого сопряжения: материал от другого устройства"
            )
        }
        if (!response.linkedKeyBytes32.contentEquals(offer.deviceKeyBytes32)) {
            return PairingOutcome.Refused(
                "грант выдан не на ключ этого устройства: ответ предназначен другому кандидату"
            )
        }
        if (response.deviceIndex != offer.deviceIndex) {
            return PairingOutcome.Refused(
                "индекс устройства в гранте (${response.deviceIndex}) не равен индексу этого " +
                    "устройства (${offer.deviceIndex})"
            )
        }
        val verified = gateway.deviceLinkVerifyGrant(
            primaryPublicKey = response.primaryKeyBytes32,
            linkedDeviceKey = response.linkedKeyBytes32,
            deviceIndex = response.deviceIndex,
            timestampMs = response.timestampMs,
            signature = response.signatureBytes64
        )
        if (verified is PairingOutcome.Refused) {
            return PairingOutcome.Refused("грант не принят: " + verified.reason)
        }
        val opened = gateway.deviceLinkOpenReply(
            sessionBytes32 = offer.sessionBytes32,
            trustedX25519Key = response.trustedX25519Bytes32,
            replyPayload = response.replyPayload,
            deviceIndex = offer.deviceIndex
        )
        val reply = when (opened) {
            is PairingOutcome.Done -> opened.value
            is PairingOutcome.Refused -> return PairingOutcome.Refused("ответ не открыт: " + opened.reason)
        }
        // Код исхода 0 — принято (спека §2); ненулевой код назначает приглашающая
        // сторона, поэтому клиент честно показывает номер, а не угадывает причину.
        if (reply.status != STATUS_ACCEPTED) {
            return PairingOutcome.Refused(
                "доверенное устройство отклонило сопряжение: код исхода ${reply.status}"
            )
        }
        return PairingOutcome.Done(
            AcceptedPairing(
                contactKeyHex = RoomOpsCodec.bytesToHex(response.primaryKeyBytes32),
                trustedX25519Hex = RoomOpsCodec.bytesToHex(response.trustedX25519Bytes32),
                deviceIndex = offer.deviceIndex,
                sessionHex = RoomOpsCodec.bytesToHex(offer.sessionBytes32),
                replyPayload = reply.payload
            )
        )
    }

    // Доверенное устройство: по материалу кандидата выдать грант и запечатанный ответ.
    // accepted=false — отказ приглашающей стороны: кандидат получит ненулевой код
    // исхода и честный отказ вместо молчания. Свои ключи берутся у primary устройства
    // этой же личности (индекс 0) — тем же экспортом ядра, секреты не покидают ядро.
    fun buildResponse(offerText: String, accepted: Boolean): PairingOutcome<String> {
        val offer = when (val v = decodePairingOffer(offerText)) {
            is PairingOutcome.Done -> v.value
            is PairingOutcome.Refused -> return v
        }
        val own = when (val v = gateway.identityDeviceKeys(PRIMARY_DEVICE_INDEX)) {
            is PairingOutcome.Done -> v.value
            is PairingOutcome.Refused ->
                return PairingOutcome.Refused("свои ключи недоступны: " + v.reason)
        }
        val grantPayload = when (val v = gateway.deviceLinkGrantPayload(
            linkedDeviceKey = offer.deviceKeyBytes32,
            deviceIndex = offer.deviceIndex
        )) {
            is PairingOutcome.Done -> v.value
            is PairingOutcome.Refused -> return PairingOutcome.Refused("грант не собран: " + v.reason)
        }
        val fields = when (val v = parseGrantPayload(grantPayload)) {
            is PairingOutcome.Done -> v.value
            is PairingOutcome.Refused ->
                return PairingOutcome.Refused("payload гранта ядра не разобран: " + v.reason)
        }
        // Сверка выход ядра с материалом кандидата: грант обязан адресовать именно то
        // устройство, которое просило, иначе ответ ушёл бы неизвестному ключу.
        if (!fields.linkedDeviceKey.contentEquals(offer.deviceKeyBytes32) ||
            fields.deviceIndex != offer.deviceIndex
        ) {
            return PairingOutcome.Refused(
                "ядро собрало грант не на те поля: ключ или индекс устройства не совпали с материалом"
            )
        }
        val replyPayload = when (val v = gateway.deviceLinkReplyPayload(
            sessionBytes32 = offer.sessionBytes32,
            candidateX25519Key = offer.x25519Bytes32,
            status = if (accepted) STATUS_ACCEPTED else STATUS_REJECTED,
            payload = ByteArray(0)
        )) {
            is PairingOutcome.Done -> v.value
            is PairingOutcome.Refused ->
                return PairingOutcome.Refused("ответ не запечатан: " + v.reason)
        }
        return PairingOutcome.Done(
            encodePairingResponse(
                PairingResponse(
                    primaryKeyBytes32 = own.ed25519Public,
                    trustedX25519Bytes32 = own.x25519Public,
                    linkedKeyBytes32 = fields.linkedDeviceKey,
                    deviceIndex = fields.deviceIndex,
                    timestampMs = fields.timestampMs,
                    signatureBytes64 = fields.signature,
                    sessionBytes32 = offer.sessionBytes32,
                    replyPayload = replyPayload
                )
            )
        )
    }

    private companion object {
        // Коды исхода операции 2 спеки pairing-scheme.md: 0 — принято; ненулевой
        // назначает приглашающая сторона, здесь он означает отказ.
        val STATUS_ACCEPTED: UByte = 0u.toUByte()
        val STATUS_REJECTED: UByte = 1u.toUByte()
        val PRIMARY_DEVICE_INDEX: UInt = 0u
    }
}
