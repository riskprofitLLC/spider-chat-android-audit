package spider.chat.domain

// Зеркало реестра кодов типа ядра (core-rust/spider-core/src/type_codes.rs):
// ратифицированные контрактом C3 v2.2 коды и явная причина отказа приёма.
// uniffi-экспорта у реестра нет, поэтому домен держит копию — её сверяет
// CoreTypeCodeParityTest по исходнику ядра, иначе расхождение всплыло бы
// молчащим отказом приёма в проде.
object TypeCodeRegistry {

    // Коды, ратифицированные контрактом C3 v2.2 (§3 спеки провода): 0x01–0x09,
    // 0x10–0x13 (модерация 0x11 mute / 0x12 kick / 0x13 ban), 0x15 pin и
    // 0x16 epoch_keys (инкремент C3 v2.2, решение оператора 2026-12-09).
    val RATIFIED: Set<Int> = setOf(
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09,
        0x10, 0x11, 0x12, 0x13, 0x15, 0x16
    )

    // Код pin сообщения (C3 v2.2, модерация).
    const val PIN_CODE: Int = 0x15

    // Код записи групповых эпох epoch_keys (C3 v2.2, групповая крипта).
    const val EPOCH_KEYS_CODE: Int = 0x16
}

// Статус кода типа на приёме: принят или не занят вовсе.
sealed interface TypeCodeStatus {
    data object Ratified : TypeCodeStatus
    data object Unknown : TypeCodeStatus

    // Принимается ли код приёмом ядра.
    val accepted: Boolean get() = this is Ratified
}

fun classifyTypeCode(code: Int): TypeCodeStatus =
    if (code in TypeCodeRegistry.RATIFIED) TypeCodeStatus.Ratified else TypeCodeStatus.Unknown

// Явная причина отказа приёма кода типа; null — код принимается. Формулировка
// дословно как type_code_rejection_reason ядра: диагностика клиента и лог ядра
// говорят об одном отказе одними словами.
fun typeCodeRejectionReason(code: Int): String? = when (classifyTypeCode(code)) {
    TypeCodeStatus.Ratified -> null
    TypeCodeStatus.Unknown -> "тип ${code.toHex()} не занят моделью ядра"
}

// Причина отказа по байту типа конверта; null — тип принимается или байта типа
// нет (это уже отказ длины, а не наш случай).
fun envelopeTypeRejectionReason(envelope: ByteArray): String? =
    envelope.getOrNull(1)?.let { typeCodeRejectionReason(it.toInt() and 0xFF) }

internal fun Int.toHex(): String = "0x" + toString(16).padStart(2, '0')
