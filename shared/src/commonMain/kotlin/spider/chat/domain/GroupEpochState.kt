package spider.chat.domain

// Групповая крипта: точка интеграции домена (F-z54, group-scheme-spec §1–§9).
// Состояние и правила apply зеркалят GroupState ядра (group.rs) — это контракт
// на два языка, а не реализация: крипты здесь нет намеренно. derive_sender_key,
// распаковка wrapped_sk и печать сообщений остаются в ядре (A2); домен владеет
// членством, каноническим поколением и возможностями расшифровки.
// Тип операции epoch_keys (§8 спеки) за владельцем — модуль принимает вид
// записи параметром и кода C3 не хардкодит.

// Причина объявления поколения (§2 спеки). Объявление без причины на валидации
// ошибочно (BadEnvelope); состояние такое объявление переносит без отбрасывания.
enum class EpochRekeyReason { PERIODIC, ROLE_REKEY, LEAVE_APPLIED }

// Вид записи лога комнаты для группового apply (§2 спеки).
enum class GroupRecordKind { JOIN, LEAVE, DECLARATION, DISTRIBUTION }

// Запись рассылки обёрнутого sender-key'а одному получателю (§3 спеки).
data class GroupDistributionEntry(
    val recipientKeyHex: String,
    val dmSeq: ULong,
    val wrappedSk: ByteArray
) {
    // ByteArray в data class: равенство по содержимому, как у записей лога.
    override fun equals(other: Any?): Boolean =
        this === other || (other is GroupDistributionEntry &&
            recipientKeyHex == other.recipientKeyHex && dmSeq == other.dmSeq &&
            wrappedSk.contentEquals(other.wrappedSk))

    override fun hashCode(): Int {
        var result = recipientKeyHex.hashCode()
        result = 31 * result + dmSeq.hashCode()
        result = 31 * result + wrappedSk.contentHashCode()
        return result
    }
}

// Запись лога комнаты в виде группового apply (§4 спеки).
data class GroupRecord(
    val authorKeyHex: String,
    val seq: ULong,
    val timestampMs: Long,
    val kind: GroupRecordKind,
    // Объявляемое поколение (declaration / leave-rekey), §2.
    val newGen: ULong? = null,
    // Причина объявления; null у записи без объявления.
    val reason: EpochRekeyReason? = null,
    // Поколение записи рассылки, §3.
    val epoch: ULong? = null,
    // Записи рассылки вида distribution.
    val entries: List<GroupDistributionEntry> = emptyList()
)

// Исход применения группового сообщения на пути приёма (§4 спеки): отсутствие sk
// не ошибка состояния — запись помечается «ожидает ключей», докачка переоткрывает.
sealed interface GroupMessageStatus {
    object Decodable : GroupMessageStatus
    data class AwaitingKeys(val declaredGen: ULong) : GroupMessageStatus
}

// Запрос редистрибуции отставшему автору (§9 спеки).
data class GroupRedistributionRequest(
    val authorKeyHex: String,
    val winningGen: ULong,
    val announcedAtMs: Long,
    val deadlineMs: Long
)

class GroupEpochState {

    var canonicalGen: ULong = 0uL
        private set

    // Членство и возможности расшифровки member->author->gen (§4–§6).
    private val memberSet = LinkedHashSet<String>()
    private val caps = LinkedHashSet<Triple<String, String, ULong>>()

    // Членство комнаты в порядке ключей (детерминированный вывод).
    fun members(): List<String> = memberSet.sorted()

    fun isMember(keyHex: String): Boolean = keyHex in memberSet

    // Возможность member расшифровывать сообщения автора под поколением gen:
    // запись рассылки применена ранее И обе стороны в членстве (§4).
    fun canDecrypt(memberKeyHex: String, authorKeyHex: String, gen: ULong): Boolean =
        memberKeyHex in memberSet && authorKeyHex in memberSet &&
            Triple(memberKeyHex, authorKeyHex, gen) in caps

    // Статус сообщения автора под объявленным поколением для конкретного участника.
    fun messageStatus(
        memberKeyHex: String,
        authorKeyHex: String,
        declaredGen: ULong
    ): GroupMessageStatus =
        if (canDecrypt(memberKeyHex, authorKeyHex, declaredGen)) {
            GroupMessageStatus.Decodable
        } else {
            GroupMessageStatus.AwaitingKeys(declaredGen)
        }

    // Применение одной записи в уже упорядоченном потоке (§4). Порядок вызова —
    // ответственность вызывающего; fromRecords() сортирует сам.
    fun applyOne(record: GroupRecord) {
        when (record.kind) {
            GroupRecordKind.JOIN -> memberSet.add(record.authorKeyHex)

            GroupRecordKind.LEAVE -> {
                memberSet.remove(record.authorKeyHex)
                // Момент отбрасывания (§6): leave с причиной leave_applied.
                if (record.reason == EpochRekeyReason.LEAVE_APPLIED && record.newGen != null) {
                    canonicalGen = record.newGen
                    discardBelow()
                }
            }

            GroupRecordKind.DECLARATION -> {
                val gen = record.newGen ?: return
                canonicalGen = gen
                // PCS-митигация (§6 редакция 2026-11-16): любой рекей с причиной
                // стирает sender-key'и поколений ниже канонического.
                if (record.reason != null) discardBelow()
            }

            GroupRecordKind.DISTRIBUTION -> {
                if (record.authorKeyHex !in memberSet) return
                val epoch = record.epoch ?: return
                // Записи отброшенных поколений игнорируются (§6).
                if (epoch < canonicalGen) return
                for (entry in record.entries) {
                    if (entry.recipientKeyHex in memberSet) {
                        caps.add(Triple(entry.recipientKeyHex, record.authorKeyHex, epoch))
                    }
                }
            }
        }
    }

    // Стереть все возможности поколений ниже канонического (§6 спеки).
    private fun discardBelow() {
        val canonical = canonicalGen
        caps.removeAll { (_, _, gen) -> gen < canonical }
    }

    companion object {

        // Таймаут лайвнесс объявлений (§9 спеки): автор отставшего объявления
        // обязан переиздать ключи не позже этого срока после победившего.
        const val GEN_LIVENESS_TIMEOUT_MS = 300_000L

        // Глобальный порядок применения записей комнаты (§4 спеки): timestamp,
        // затем author_key, затем seq — тот же порядок, что у RoomEngine.
        private val order =
            compareBy<GroupRecord>({ it.timestampMs }, { it.authorKeyHex }, { it.seq })

        // Состояние с нуля по полному набору записей; порядок records не важен.
        fun fromRecords(records: Collection<GroupRecord>): GroupEpochState =
            GroupEpochState().also { state ->
                records.sortedWith(order).forEach(state::applyOne)
            }

        // Анализ лайвнесс (§9 спеки): список авторов, обязанных переиздать ключи
        // под каноническим поколением на момент nowMs. Автор учитывается, если он
        // член комнаты, объявлял поколение и не имеет рассылки с epoch == gen;
        // запрос выдаётся при nowMs >= дедлайна победившего объявления.
        fun redistributionRequests(
            records: Collection<GroupRecord>,
            nowMs: Long
        ): List<GroupRedistributionRequest> {
            var members = setOf<String>()
            var declared = setOf<String>()
            var distributed = mapOf<String, Set<ULong>>()
            var canonicalGen = 0uL
            var winnerTimestampMs = 0L

            for (r in records.sortedWith(order)) {
                when (r.kind) {
                    GroupRecordKind.JOIN -> members = members + r.authorKeyHex

                    GroupRecordKind.LEAVE -> members = members - r.authorKeyHex

                    GroupRecordKind.DECLARATION -> {
                        val gen = r.newGen ?: continue
                        declared = declared + r.authorKeyHex
                        canonicalGen = gen
                        winnerTimestampMs = r.timestampMs
                    }

                    GroupRecordKind.DISTRIBUTION -> {
                        val epoch = r.epoch ?: continue
                        distributed =
                            distributed + (r.authorKeyHex to (distributed[r.authorKeyHex].orEmpty() + epoch))
                    }
                }
            }

            if (declared.isEmpty()) return emptyList()
            val deadlineMs = saturatingAdd(winnerTimestampMs, GEN_LIVENESS_TIMEOUT_MS)
            if (nowMs < deadlineMs) return emptyList()

            return declared.filter { it in members }
                .filter { canonicalGen !in distributed[it].orEmpty() }
                .sorted()
                .map {
                    GroupRedistributionRequest(
                        authorKeyHex = it,
                        winningGen = canonicalGen,
                        announcedAtMs = winnerTimestampMs,
                        deadlineMs = deadlineMs
                    )
                }
        }

        // Сложение с насыщением i64 — как saturating_add в Rust до сравнения i128:
        // экстремумы timestamp_ms не заворачивают дедлайн редистрибуции.
        private fun saturatingAdd(a: Long, b: Long): Long {
            val c = a + b
            return when {
                b > 0 && c < a -> Long.MAX_VALUE
                b < 0 && c > a -> Long.MIN_VALUE
                else -> c
            }
        }
    }
}
