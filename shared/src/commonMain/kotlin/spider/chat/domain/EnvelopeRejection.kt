package spider.chat.domain

// Отказ приёма конверта ядром (C7): строка состояния канала
// «e2ee-rejected:<код>(<причина>)». Причину по коду типа называет реестр
// type_codes ядра — клиент показывает её, а не молчаливый «конверт отклонён».
// Разбор и подписи одни на оба клиента: копии в clients/* расходились бы при
// первой же правке формулировки.
data class EnvelopeRejection(
    val code: String,
    val reason: String?
)

// Принятый отказ приёма для UI: комната конверта, отказ и время события ядра.
data class EnvelopeRejectionNotice(
    val roomIdHex: String,
    val rejection: EnvelopeRejection,
    val timestampMs: Long
)

// Префикс строки состояния канала с отказом приёма (ядро, transport.rs).
const val E2EE_REJECTED_PREFIX: String = "e2ee-rejected:"

// Разбор строки состояния канала: null — состояние не отказ приёма. Причина в
// скобках может содержать свои скобки («тип 0x16 (epoch_keys) …»), поэтому
// берётся всё между первой скобкой и последней.
fun envelopeRejectionOf(stateString: String): EnvelopeRejection? {
    if (!stateString.startsWith(E2EE_REJECTED_PREFIX)) return null
    val body = stateString.removePrefix(E2EE_REJECTED_PREFIX)
    val open = body.indexOf('(')
    if (open < 0) {
        return EnvelopeRejection(body.trim(), null)
    }
    if (!body.endsWith(")")) {
        return EnvelopeRejection(body.substring(0, open).trim(), null)
    }
    return EnvelopeRejection(
        code = body.substring(0, open).trim(),
        reason = body.substring(open + 1, body.length - 1).takeIf { it.isNotBlank() }
    )
}

// Подпись кода отказа C7 словами — зеркало c7_code ядра: пользователю видно, что
// именно отвергнуто, а не только имя кода из провода.
fun c7CodeLabel(code: String): String = when (code) {
    "BadSignature" -> "подпись не провернулась"
    "ReplayDetected" -> "повторная доставка записи"
    "BadEnvelope" -> "структура конверта не по спеке"
    "UnknownVersion" -> "неизвестная версия формата"
    "UnknownType" -> "неизвестный код типа операции"
    "IdentityMismatch" -> "личность не создана и не восстановлена"
    "DecryptFailed" -> "конверт не расшифрован"
    "HandshakeFailed" -> "криптообмен не сложился"
    else -> "отказ приёма"
}

// Подпись отказа для UI: причина ядра по коду типа дополняет словами сам код.
fun envelopeRejectionCaption(rejection: EnvelopeRejection): String = buildString {
    append("Конверт отклонён ядром: ")
    append(c7CodeLabel(rejection.code))
    rejection.reason?.let {
        append(" (")
        append(it)
        append(")")
    }
}