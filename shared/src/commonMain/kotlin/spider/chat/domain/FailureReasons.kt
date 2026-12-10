package spider.chat.domain

// Исчерпывающие причины отказов вместо строк (Ф5): клиент не разбирает текст
// исключения и не угадывает причину по имени статуса, а получает вариант
// таксономии домена. Новый вариант таксономии ядра или отказа ломает сборку
// здесь (when без else), а не молча уезжает в общую «неизвестну» причину.

// Ошибка ядра -> причина остановки передачи. when по sealed CoreError покрывает
// все варианты C7; транспортные — обрыв канала, протокольные и крипто —
// ошибка протокола передачи, сбой хранилища назван своим значением.
fun CoreError.toTransferInterrupt(): TransferInterrupt = when (this) {
    is CoreError.Transport.NoRoute -> TransferInterrupt.CHANNEL_LOST
    is CoreError.Transport.HolePunchFailed -> TransferInterrupt.CHANNEL_LOST
    is CoreError.Transport.RelayFallback -> TransferInterrupt.CHANNEL_LOST
    is CoreError.Transport.Timeout -> TransferInterrupt.CHANNEL_LOST
    is CoreError.Protocol.BadEnvelope -> TransferInterrupt.PROTOCOL
    is CoreError.Protocol.BadSignature -> TransferInterrupt.PROTOCOL
    is CoreError.Protocol.ReplayDetected -> TransferInterrupt.PROTOCOL
    is CoreError.Protocol.UnknownVersion -> TransferInterrupt.PROTOCOL
    is CoreError.Protocol.UnknownType -> TransferInterrupt.PROTOCOL
    // Крипто-сбой чанка на пути передачи — ошибка протокола передачи:
    // HASH_MISMATCH остаётся за целостностью целого файла.
    is CoreError.Crypto.HandshakeFailed -> TransferInterrupt.PROTOCOL
    is CoreError.Crypto.DecryptFailed -> TransferInterrupt.PROTOCOL
    is CoreError.Crypto.IdentityMismatch -> TransferInterrupt.PROTOCOL
    is CoreError.Storage.MigrationFailed -> TransferInterrupt.STORAGE_FAILURE
    is CoreError.Storage.CorruptionDetected -> TransferInterrupt.STORAGE_FAILURE
}

// Шлюз ядра пока бросает непейпизированные исключения, поэтому классификация по
// типу — лучшее доступное приближение: ошибки разбора и недопустимый аргумент
// относятся к протоколу передачи, всё остальное — к обрыву канала.
// Точное разделение ждёт типизированных ошибок ядра (эскалация A3 владельцу).
fun Exception.toTransferInterrupt(): TransferInterrupt = when (this) {
    is NumberFormatException, is IllegalArgumentException -> TransferInterrupt.PROTOCOL
    else -> TransferInterrupt.CHANNEL_LOST
}

// Отказ политики приёма в таксономии передачи: любой отказ политики — предел.
fun MediaRejection.toTransferInterrupt(): TransferInterrupt =
    TransferInterrupt.LIMIT_EXCEEDED

// Контекст окончания звонка на клиенте (§Ф5): событие ядра причину не несёт —
// это эскалация A3 §3.1 (причина на проводе требует инкремента C3/C5), поэтому
// клиент выводит причину из своего контекста, но таксономия при этом общая.
enum class CallEndContext {
    PEER_GONE,      // пир пропал посреди сессии или на этапе звонка
    LOCAL_CANCEL,   // пользователь завершил вызов сам
    UNKNOWN_EVENT   // событие без контекста (рестарт процесса, чужое устройство)
}

fun CallFailureReason.fromContext(context: CallEndContext): CallFailureReason = when (context) {
    CallEndContext.PEER_GONE -> CallFailureReason.NETWORK
    CallEndContext.LOCAL_CANCEL -> CallFailureReason.CANCELLED
    CallEndContext.UNKNOWN_EVENT -> CallFailureReason.UNKNOWN
}