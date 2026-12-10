package spider.chat.android.data

import spider.chat.domain.CoreError
import spider.chat.domain.CoreGateway
import spider.chat.domain.DomainResult
import spider.chat.domain.OutboxEntry
import spider.chat.domain.RoomOpsCodec
import spider.chat.domain.SfAddressBook
import spider.chat.domain.SfClientFlow
import spider.chat.domain.StoreForwardPolicy

// Результат попытки запечатать запись outbox в SF-блобы (B1): сколько держателей
// приняло блоб и для каких адресатов seal отклонён громко (нет X25519-адреса).
data class SfSealReport(
    val pushed: Int,
    val refusedRecipients: List<String>,
    val refusal: CoreError?
)

// Платформенная обвязка клиентского SF-потока (линия Ф6) поверх общего
// SfClientFlow домена: seal/push при STORE_FORWARD-записи outbox, запрос своих
// блобов при реконнекте пира, приём блобов через next_sf_blob. Общий поток
// живёт в commonMain — здесь только проводка событий ядра и статуса доставки.
// gateway == null (хостовые тесты без нативной библиотеки) — проводка выключена,
// все методы становятся no-op, а не падают.
class SfClientCoordinator(
    gateway: CoreGateway?,
    sfTtlMs: Long = StoreForwardPolicy.DEFAULT_SF_TTL_MS,
    private val logDebug: (String) -> Unit = {},
    // Durable-журнал обработанных блобов: после смерти процесса/перезагрузки
    // перезапрошенные блобы фильтруются по нему — применяются только недостающие.
    private val seenJournal: DurableSfBlobJournal? = null,
    // B1: реестр «авторский ключ -> X25519-адрес» для seal SF-блобов (shared SfAddressBook);
    // без зарегистрированного адреса адресата seal отклоняется громко.
    private val addressBook: SfAddressBook = SfAddressBook()
) {
    private val flow = gateway?.let { SfClientFlow(it, sfTtlMs, addressBook) }

    // Зарегистрировать X25519-адрес устройства-адресата по его авторскому ключу (обмен ключами пира).
    fun registerRecipient(authorKeyHex: String, x25519AddressHex: String) =
        addressBook.register(authorKeyHex, x25519AddressHex)

    // B1: адресат уже зарегистрирован как X25519 (свой — из core_x25519_public(), чужой — из обмена ключами).
    fun isRecipientRegistered(authorKeyHex: String): Boolean = addressBook.isRegistered(authorKeyHex)

    // B1: последний громкий отказ seal на границе домена (адресат без X25519-адреса).
    val lastSealRefusal: CoreError? get() = flow?.lastSealRefusal

    // Проводка активна только с подключённым шлюзом ядра.
    val active: Boolean get() = flow != null

    // Пир в сети: становится держателем наших блобов, у него запрашиваем свои (§2.3).
    fun onPeerConnected(peerKeyHex: String) {
        val f = flow ?: return
        f.onPeerConnected(peerKeyHex)
        logDebug("sf: пир $peerKeyHex в сети — запрошены свои блобы")
    }

    fun onPeerDisconnected(peerKeyHex: String) {
        flow?.onPeerDisconnected(peerKeyHex)
    }

    // Запись outbox ушла в STORE_FORWARD: конверт запечатывается в SF-блоб для
    // каждого адресата (участники комнаты кроме автора) и пушится онлайн-держателям.
    // Возвращает суммарное число успешных пушей. Дедуп по outbox id — внутри SfClientFlow.
    fun onStoreForward(entry: OutboxEntry, recipients: List<String>, nowMs: Long): Int =
        sealEntry(entry, recipients, nowMs).pushed

    // B1: то же, что onStoreForward, но с честным отчётом: для каких адресатов seal
    // отклонён громко (lastSealRefusal в SfClientFlow), чтобы клиент показал
    // «нельзя доставить», а не «ждёт/доставлено».
    fun sealEntry(entry: OutboxEntry, recipients: List<String>, nowMs: Long): SfSealReport {
        val f = flow ?: return SfSealReport(0, emptyList(), null)
        var pushed = 0
        val refused = mutableListOf<String>()
        var refusal: CoreError? = null
        for (recipient in recipients) {
            val refusalBefore = f.lastSealRefusal
            pushed += f.onStoreForward(entry, recipient, nowMs)
            val r = f.lastSealRefusal
            if (r != null && r !== refusalBefore) {
                refused += recipient
                refusal = r
            } else {
                // A4-B1-06: seal адресован — маркер с ПОЛНЫМ X25519-адресом адресата
                // (формат см. sfX25519Marker в RoomController); при повторном дренаже
                // (дедуп по outbox id) маркер повторяет адрес, которым блоб запечатан.
                when (val addr = addressBook.x25519AddressOf(recipient)) {
                    is DomainResult.Success -> logDebug(
                        "SF_X25519_MARKER event=seal author=$recipient " +
                            "x25519=${RoomOpsCodec.bytesToHex(addr.value)}"
                    )
                    is DomainResult.Error -> {}
                }
            }
        }
        if (pushed > 0) {
            logDebug("sf: блоб для записи outbox #${entry.id} ушёл держателям: $pushed")
        }
        if (refused.isNotEmpty()) {
            logDebug("sf: seal отклонён для ${refused.size} адресата(ов) записи #${entry.id}: ${refusal?.message}")
        }
        return SfSealReport(pushed, refused, refusal)
    }

    // Принятый блоб: дедуп + cheap-проверка + открытие общим потоком; успех —
    // сырые байты конверта для обычного приёмного пути, null — дубликат/отказ.
    // Блоб, уже обработанный до смерти процесса (есть в durable-журнале), после
    // рестарта отклоняется до открытия — применяются только недостающие блобы.
    fun onBlobReceived(senderKeyHex: String, blob: ByteArray, nowMs: Long): ByteArray? {
        val f = flow ?: return null
        if (seenJournal?.isSeen(blob) == true) {
            logDebug("sf: блоб от $senderKeyHex уже обработан до рестарта — пропуск")
            return null
        }
        val raw = f.onBlobReceived(senderKeyHex, blob, nowMs) ?: return null
        seenJournal?.markSeen(blob)
        return raw
    }

    // Очередь принятых блобов ядра: (senderKeyHex, blob) либо null по таймауту.
    fun nextBlob(timeoutMs: Int): Pair<String, ByteArray>? = flow?.nextBlob(timeoutMs)

    // Возобновление SF после смерти процесса/перезагрузки: у каждого пира на связи
    // снова запрашиваем свои блобы — прерванный приём (процесс убит между
    // next_sf_blob и open) приходит повторно, т.к. держатель хранит блоб до TTL.
    fun resumeAfterProcessDeath(connectedPeers: Collection<String>) {
        val f = flow ?: return
        for (peer in connectedPeers) f.onPeerConnected(peer)
    }

    // Диагностика: сколько SF-блобов этот узел держит для офлайн-адресатов.
    fun heldLen(): UInt = flow?.heldLen() ?: 0u
}
