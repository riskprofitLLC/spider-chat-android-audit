package spider.chat.domain

// Клиентский поток SF-блобов в общем домене (линия Ф6, store-forward-client.md §2):
// отправная часть (STORE_FORWARD-запись -> seal/push держателям) и приёмная
// (sfNextBlob -> SfBlobReceiver -> open -> байты конверта для приёмного пути).
// Единая реализация для обоих клиентов поверх CoreGateway (uniffi-экспорт A1).
//
// B1 (code-review step5): в sfSealBlob уходит ТОЛЬКО X25519 публичный адрес адресата,
// полученный из SfAddressBook (свой — из core_x25519_public()). Авторский ключ
// конверта (ed25519, C1/C2) принимается на вход и резолвится честно; без
// зарегистрированного X25519-адреса seal отклоняется громко и в ядро не уходит.
class SfClientFlow(
    private val gateway: CoreGateway,
    private val sfTtlMs: Long = StoreForwardPolicy.DEFAULT_SF_TTL_MS,
    private val addressBook: SfAddressBook = SfAddressBook()
) {

    // Последний громкий отказ seal на границе домена (B1): author key без
    // X25519-адреса. null — последний seal либо прошёл адресацию, либо не вызывался.
    var lastSealRefusal: CoreError? = null
        private set

    // Онлайн-пиры, которые могут держать наши блобы (по событиям PeerConnected).
    private val holders = mutableSetOf<String>()

    // Единая точка приёма блобов (§3a): дедуп по SHA-256 + cheap-проверка до AEAD.
    private val receiver = SfBlobReceiver()

    // Записи outbox, для которых блоб уже запечатан и разослан: повторный дренаж
    // (тик цикла, событие о пире) не спамит держателей тем же блобом.
    private val sealedOutboxIds = mutableSetOf<Long>()

    // Пир снова в сети: он становится держателем, у него запрашиваем свои блобы (§2.3).
    fun onPeerConnected(peerKeyHex: String) {
        holders += peerKeyHex
        gateway.sfRequestBlobs(RoomOpsCodec.hexToBytes(peerKeyHex))
    }

    fun onPeerDisconnected(peerKeyHex: String) {
        holders -= peerKeyHex
    }

    // Хук дренажа: запись ушла в STORE_FORWARD — конверт запечатывается в SF-блоб
    // для адресата и рассылается онлайн-держателям (кроме самого адресата).
    // recipientAuthorKeyHex — ed25519 авторский ключ адресата (C1/C2); в seal уходит
    // его X25519-адрес из addressBook. Без адреса — громкий отказ (lastSealRefusal),
    // блоб не уходит. Срок хранения истёк или блоб уже ушёл — блоб не уходит.
    // Возвращает число держателей, принявших блоб.
    fun onStoreForward(entry: OutboxEntry, recipientAuthorKeyHex: String, nowMs: Long): Int {
        if (StoreForwardPolicy.isExpired(entry.createdAtMs, sfTtlMs, nowMs)) return 0
        if (entry.id in sealedOutboxIds) return 0
        val recipientX25519 = when (val addr = addressBook.x25519AddressOf(recipientAuthorKeyHex)) {
            is DomainResult.Success -> addr.value
            is DomainResult.Error -> {
                lastSealRefusal = addr.error
                return 0
            }
        }
        val blob = when (val sealed = gateway.sfSealBlob(recipientX25519, entry.envelopeRaw, sfTtlMs)) {
            is DomainResult.Error -> return 0
            is DomainResult.Success -> sealed.value
        }
        sealedOutboxIds += entry.id
        var pushed = 0
        for (holder in holders - recipientAuthorKeyHex) {
            when (gateway.sfPushBlob(RoomOpsCodec.hexToBytes(holder), blob)) {
                is DomainResult.Success -> pushed++
                is DomainResult.Error -> {}
            }
        }
        return pushed
    }

    // Готовый хук для конструктора OutboxDrainer (onStoreForward).
    fun drainerHook(recipientAuthorKeyHex: String, nowMs: () -> Long): (OutboxEntry) -> Unit =
        { entry -> onStoreForward(entry, recipientAuthorKeyHex, nowMs()) }

    // Принятый от держателя блоб: дедуп и cheap-проверка (SfBlobReceiver) ДО
    // открытия; успех — сырые байты конверта для обычного приёмного пути (§2.3).
    // senderKeyHex — X25519 публичный ключ отправителя из заголовка блоба v2
    // (sender_key в AAD), а не ed25519 author key: nextBlob отдаёт его из записи ядра.
    // null — дубликат, отказ cheap-проверки либо отказ открытия (TTL/AEAD/адресат).
    fun onBlobReceived(senderKeyHex: String, blob: ByteArray, nowMs: Long): ByteArray? {
        when (val intake = receiver.intake(blob, nowMs)) {
            is SfBlobReceiver.IntakeResult.Duplicate -> return null
            is SfBlobReceiver.IntakeResult.Rejected -> return null
            is SfBlobReceiver.IntakeResult.Ready -> Unit
        }
        return when (val opened = gateway.sfOpenBlob(RoomOpsCodec.hexToBytes(senderKeyHex), blob)) {
            is DomainResult.Error -> null
            is DomainResult.Success -> opened.value
        }
    }

    // Очередь принятых блобов ядра: (senderKeyHex, blob) либо null по таймауту.
    fun nextBlob(timeoutMs: Int): Pair<String, ByteArray>? =
        gateway.sfNextBlob(timeoutMs)?.let { record ->
            RoomOpsCodec.bytesToHex(record.senderKeyBytes32) to record.blob
        }

    // Диагностика: число блобов, удержанных этим узлом для офлайн-адресатов.
    fun heldLen(): UInt = gateway.sfHeldLen()
}
