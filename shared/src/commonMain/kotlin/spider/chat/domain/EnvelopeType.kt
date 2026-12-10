package spider.chat.domain

// Типы операций конверта (C3 v2.2). Код = байт type в wire-раскладке C1.
// Неизвестный код при version = 0x01 отклоняется с UnknownType (C7).
enum class EnvelopeType(val code: Int) {
    MESSAGE(0x01),
    EDIT(0x02),
    DELETE(0x03),
    JOIN(0x04),
    LEAVE(0x05),
    ROLE(0x06),
    ROOM_META(0x07),
    MEDIA_REF(0x08),
    CALL_SIGNAL(0x09),
    DEVICE_LINK(0x10),
    // Модерация комнаты (C3 v2.1 — журнал решений в promts/contracts.md, находка F-05 аудита): mute / kick / ban.
    MUTE(0x11),
    KICK(0x12),
    BAN(0x13),
    // Закрепление сообщения (C3 v2.2, решение оператора 2026-12-09): модерация,
    // как 0x11–0x13. Код из реестра кодов типа ядра — единая точка смены.
    PIN(TypeCodeRegistry.PIN_CODE),
    // epoch_keys — рассылка ключей групповой эпохи (group-scheme-spec §3).
    // Код ратифицирован инкрементом C3 v2.2 (решение оператора 2026-12-09).
    EPOCH_KEYS(TypeCodeRegistry.EPOCH_KEYS_CODE);

    companion object {
        // Известные коды для версии 0x01; null → UnknownType на валидации.
        fun fromCode(code: Int): EnvelopeType? = entries.firstOrNull { it.code == code }
    }
}
