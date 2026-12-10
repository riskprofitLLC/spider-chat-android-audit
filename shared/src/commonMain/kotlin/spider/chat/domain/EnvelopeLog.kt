package spider.chat.domain

// Слой применения конвертов лога автора (C1/C4).
// Порядок обязателен (спек §5): валидация -> подпись -> дедуп.
// Водяной знак last_have — последний подтверждённый непрерывный seq автора,
// который лог подтвердил having (аналог marks в spider-core transport).
// Монотонный, никогда не откатывается. Записи с seq <= last_have уже применены
// и могут быть прюняты политикой хранения; выше — в буфере, нужны для сходимости
// и докачки пропусков.
interface EnvelopeLog {
    fun accept(bytes: ByteArray, verifier: SignatureVerifier): AcceptResult

    // Водяной знак автора: последний подтверждённый непрерывный seq (last_have).
    // null — водяной знак ещё не установлен (записей автора нет).
    fun lastHave(authorKey: ByteArray): Long?

    // Применить политику хранения: удалить доставленные (seq <= last_have)
    // записи, превышающие лимит по числу и возрасту. last_have не меняется
    // (монотонно), записи выше водяного знака не трогаются.
    fun prune(policy: RetentionPolicy, nowMs: Long): PruneReport

    // Диапазоны пропусков (from..to включительно) в логе автора между
    // last_have + 1 и последнимknown seq — для запроса докачки диапазонами
    // (from..to вместо поштучного Want).
    fun missingRanges(authorKey: ByteArray): List<LongRange>

    // Запросы докачки диапазонов для автора: по одному на каждый пробел в логе.
    // Каждый запрос — непрерывный диапазон from..to вместо поштучного Want.
    fun gapFillRequests(authorKey: ByteArray): List<GapFillRequest>
}

// Запрос докачки пропущенного диапазона лога автора (from..to включительно).
data class GapFillRequest(
    val authorKeyHex: String,
    val from: Long,
    val to: Long
)

sealed interface AcceptResult {
    data class Accepted(val envelope: Envelope) : AcceptResult
    data class Duplicate(val envelope: Envelope) : AcceptResult
    data class Rejected(val error: CoreError) : AcceptResult
}
