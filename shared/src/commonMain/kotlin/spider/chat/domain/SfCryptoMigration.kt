package spider.chat.domain

// Зона A3 после решения владельца по A101/A102 (2026-11-30,
// operator/reports/A1-decision-a101-a102-2026-11-30.md): формула варианта 1 с
// признаком направления, cut-over B-window, bound-вход токена антиспама.
// Источники: shared/docs/DECISION-sf-blob-direction-separation.md,
// shared/docs/DECISION-sf-antispam-token-binding.md,
// core-rust/spider-crypto/docs/A1-migration-plan-a101-a102.md (§1 формула и cut-over).

object SfMigrationFlags {

    // Режим деривации ключа блоба (A101):
    // DIRECTION_NONE      — легаси-формула без dir в info (только внутри окна приёма);
    // DIRECTION_INFO_BYTE — вариант 1 DECISION-A101, признак направления байтом в info.
    const val DIRECTION_NONE = 0
    const val DIRECTION_INFO_BYTE = 1

    // Активный режим после решения владельца — разделение направлений.
    var directionMode: Int = DIRECTION_INFO_BYTE

    // Окно двойного приёма (cut-over B-window плана миграции §1.1), мс; зеркало
    // именной константы ядра SF_BLOB_KEY_FALLBACK_WINDOW_MS. 0 или меньше — окно
    // выключено, fallback на старую формулу из кода убран.
    const val SF_BLOB_KEY_FALLBACK_WINDOW_MS: Long = 24L * 60 * 60 * 1000

    var dualReceptionWindowMs: Long = SF_BLOB_KEY_FALLBACK_WINDOW_MS

    // A102: домен принимает только bound-вход токена (совпадает с ядром и крейтом);
    // легаси unbound остаётся за веткой заголовков v1.
    var rejectUnboundAntispamToken: Boolean = true

    // Сброс к состоянию после решения владельца — точка возврата для тестов и клиентов.
    fun reset() {
        directionMode = DIRECTION_INFO_BYTE
        dualReceptionWindowMs = SF_BLOB_KEY_FALLBACK_WINDOW_MS
        rejectUnboundAntispamToken = true
    }
}

object SfBlobDirection {

    const val PUB_KEY_LEN = 32

    // Канонический признак направления пары (вариант 1 DECISION-A101 §1):
    // лексикографическое сравнение двух публичных ключей по 32 байтам.
    const val DIR_A2B = 0x00
    const val DIR_B2A = 0x01

    const val BLOB_KEY_PREFIX_TEXT = "spider-chat/v2/sf-blob/"
    const val BLOB_NONCE_PREFIX_TEXT = "spider-chat/v2/sf-nonce/"

    val BLOB_KEY_PREFIX = BLOB_KEY_PREFIX_TEXT.toByteArray()
    val BLOB_NONCE_PREFIX = BLOB_NONCE_PREFIX_TEXT.toByteArray()

    // Канонический dir обеими сторонами пары; равные ключи дают DIR_B2A,
    // чтобы результат был определён при own_pub == peer_pub (план миграции §S0).
    fun dirOf(ownPub: ByteArray, peerPub: ByteArray): Int {
        require(ownPub.size == PUB_KEY_LEN && peerPub.size == PUB_KEY_LEN) {
            "dirOf: ожидается два публичных ключа по $PUB_KEY_LEN байт"
        }
        for (i in 0 until PUB_KEY_LEN) {
            val a = ownPub[i].toInt() and 0xFF
            val b = peerPub[i].toInt() and 0xFF
            if (a != b) return if (a < b) DIR_A2B else DIR_B2A
        }
        return DIR_B2A
    }

    // Формула после решения владельца (A101): prefix || dir || dm_seq LE.
    fun blobKeyInfoDirection(dmSeq: Long, ownPub: ByteArray, peerPub: ByteArray): ByteArray =
        BLOB_KEY_PREFIX + byteArrayOf(dirOf(ownPub, peerPub).toByte()) + le64(dmSeq)

    // Точка расширения деривации ключа блоба по флагу миграции: активная формула -
    // с признаком направления, легаси пробуется только внутри окна двойного приёма.
    fun blobKeyInfo(dmSeq: Long, ownPub: ByteArray, peerPub: ByteArray): ByteArray =
        if (SfMigrationFlags.directionMode == SfMigrationFlags.DIRECTION_INFO_BYTE) {
            blobKeyInfoDirection(dmSeq, ownPub, peerPub)
        } else {
            blobKeyInfoLegacy(dmSeq)
        }

    // Легаси-формула без признака направления: prefix || dm_seq LE. Действует только
    // внутри окна двойного приёма B-window у получателя.
    fun blobKeyInfoLegacy(dmSeq: Long): ByteArray =
        BLOB_KEY_PREFIX + le64(dmSeq)

    // info деривации nonce блоба от формулы ключа не зависит и остаётся прежней.
    fun blobNonceInfo(dmSeq: Long): ByteArray =
        BLOB_NONCE_PREFIX + le64(dmSeq)

    private fun le64(v: Long) = ByteArray(8).also { out ->
        for (i in 0..7) out[i] = (v shr (8 * i)).toByte()
    }
}

// Формула ключа блоба, которой пробуют открыть принимающая сторона.
enum class SfBlobKeyFormula { LEGACY_V2, DIRECTION_SEPARATED }

// Активная формула по флагу миграции; после решения владельца — разделение направлений.
fun currentSfBlobKeyFormula(): SfBlobKeyFormula =
    if (SfMigrationFlags.directionMode == SfMigrationFlags.DIRECTION_INFO_BYTE) {
        SfBlobKeyFormula.DIRECTION_SEPARATED
    } else {
        SfBlobKeyFormula.LEGACY_V2
    }

// Порядок проб при окне двойного приёма (подвариант B-window плана миграции §1.1):
// активная формула первой, вторая — для блобов в полёте; вне окна только активная.
fun sfReceptionAttemptOrder(windowOpenNow: Boolean): List<SfBlobKeyFormula> {
    val active = currentSfBlobKeyFormula()
    if (!windowOpenNow) return listOf(active)
    val other = if (active == SfBlobKeyFormula.DIRECTION_SEPARATED) {
        SfBlobKeyFormula.LEGACY_V2
    } else {
        SfBlobKeyFormula.DIRECTION_SEPARATED
    }
    return listOf(active, other)
}

// Причины отказа миграции SF вместо строк: клиент показывает причину по варианту,
// а не разбирает текст сообщения ядра или крейта.
enum class SfMigrationRejectReason {
    // A101 cut-over B-window: старую формулу пробуют после истечения окна.
    LEGACY_FORMULA_OUTSIDE_WINDOW,
    // A102: токен антиспама посчитан по легаси unbound входу крейта.
    UNBOUND_ANTISPAM_TOKEN,
    // A102 негативный вектор реплея: тот же токен на другом теле блоба.
    TOKEN_REPLAY_OTHER_BODY,
    TOKEN_REPLAY_SHIFTED_TTL,
    RESEAL_REQUIRED;

    // true — отказ снимается перезапечаткой и ресендом отправителя (purge-and-resend).
    val retryableAfterResend get() =
        this == RESEAL_REQUIRED || this == LEGACY_FORMULA_OUTSIDE_WINDOW
}

// Отказ миграции в таксономию передачи клиента без изменения существующих типов:
// всё крипто/протокольное до AEAD — PROTOCOL; перезапечатка ждёт доставки заново.
fun SfMigrationRejectReason.toTransferInterrupt(): TransferInterrupt =
    if (this == SfMigrationRejectReason.RESEAL_REQUIRED) TransferInterrupt.CHANNEL_LOST else TransferInterrupt.PROTOCOL

enum class AntispamTokenInput { UNBOUND_LEGACY_CRATE, BOUND_BODY_TTL_CORE }

// Активный вход токена антиспама по флагу A102: после решения владельца домен
// считает bound-вход (ядро D3 и крейт байт в байт) единственным зеркалом.
fun antispamTokenInputMode(): AntispamTokenInput =
    if (SfMigrationFlags.rejectUnboundAntispamToken) AntispamTokenInput.BOUND_BODY_TTL_CORE else AntispamTokenInput.UNBOUND_LEGACY_CRATE

// Отказ по A102 для kind'ов check/mine и пары seal/open крейта после решения владельца:
// легаси unbound вход больше не принимается; null — отказа нет.
fun antispamUnboundRejection(carriesBodyHashAndTtl: Boolean): SfMigrationRejectReason? =
    if (!carriesBodyHashAndTtl && antispamTokenInputMode() == AntispamTokenInput.BOUND_BODY_TTL_CORE) {
        SfMigrationRejectReason.UNBOUND_ANTISPAM_TOKEN
    } else {
        null
    }

data class SfDualReceptionWindow(val openedAtMs: Long, val durationMs: Long) {

    fun closesAtMs(): Long =
        if (durationMs <= 0) openedAtMs else if (durationMs > Long.MAX_VALUE - openedAtMs) Long.MAX_VALUE else openedAtMs + durationMs

    fun isOpen(nowMs: Long): Boolean =
        durationMs > 0 && nowMs < closesAtMs()

    companion object {
        fun closed() = SfDualReceptionWindow(0L, 0L)
        fun fromFlags(nowMs: Long): SfDualReceptionWindow =
            if (SfMigrationFlags.dualReceptionWindowMs > 0) {
                SfDualReceptionWindow(nowMs, SfMigrationFlags.dualReceptionWindowMs)
            } else {
                closed()
            }
    }
}

data class SfResealRequest(
    val peerKeyHex: String,
    val dmSeq: Long,
    val reason: SfMigrationRejectReason,
    val requestedAtMs: Long,
    val attempts: Int = 0
)

// Очередь перезапечатки блобов после смены формулы ключа или входа токена:
// дедуп по паре (peer_key, dm_seq), вытеснение FIFO по ёмкости — как множество
// «уже виденных» блобов в SfBlobReceiver.
class SfResealQueue(private val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity > 0) { "ёмкость очереди перезапечатки должна быть положительной" }
    }

    private val order = ArrayDeque<String>(capacity)
    private val byKey = HashMap<String, SfResealRequest>(capacity * 2)

    val size: Int get() = byKey.size

    // Заявка на перезапечатку; false — заявка на эту пару уже есть.
    fun request(
        peerKeyHex: String,
        dmSeq: Long,
        reason: SfMigrationRejectReason,
        nowMs: Long
    ): Boolean {
        require(peerKeyHex.isNotEmpty()) { "peer key hex пуст" }
        require(dmSeq >= 0L) { "dm_seq отрицательный" }
        val key = pairKey(peerKeyHex, dmSeq)
        if (byKey.containsKey(key)) return false
        if (order.size >= capacity) {
            val evicted = order.removeFirst()
            byKey.remove(evicted)
        }
        order.addLast(key)
        byKey[key] = SfResealRequest(peerKeyHex, dmSeq, reason, nowMs)
        return true
    }

    // Счётчик попыток перезапечатки; false — заявки нет.
    fun markAttempted(peerKeyHex: String, dmSeq: Long): Boolean {
        val key = pairKey(peerKeyHex, dmSeq)
        val current = byKey[key] ?: return false
        byKey[key] = current.copy(attempts = current.attempts + 1)
        return true
    }

    // Заявка закрыта (блоб перезапечатан и доставлен); false — заявки нет.
    fun drop(peerKeyHex: String, dmSeq: Long): Boolean {
        val key = pairKey(peerKeyHex, dmSeq)
        if (!byKey.containsKey(key)) return false
        byKey.remove(key)
        order.remove(key)
        return true
    }

    // Снимок очереди по порядку постановки (неизменяемый).
    fun pending(): List<SfResealRequest> =
        order.mapNotNull { byKey[it] }

    // Заявки одного пира — отправитель перезапечатывает пачкой по адресату.
    fun pendingFor(peerKeyHex: String): List<SfResealRequest> =
        pending().filter { it.peerKeyHex == peerKeyHex }

    private fun pairKey(peerKeyHex: String, dmSeq: Long): String =
        "$peerKeyHex@$dmSeq"

    companion object {
        const val DEFAULT_CAPACITY = 512
    }
}
