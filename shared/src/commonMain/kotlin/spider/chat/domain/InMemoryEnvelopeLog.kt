package spider.chat.domain

import kotlin.ranges.LongRange

// Лог конвертов в памяти: дедуп по PK (author_key, seq) согласно C1.
// Идентичный raw -> тихий игнор; иной raw -> ReplayDetected.
// Водяной знак last_have ведётся по автору: последний непрерывный seq,
// который лог подтвердил having (аналог marks в spider-core transport).
class InMemoryEnvelopeLog : EnvelopeLog {

    private class Key(val authorKey: ByteArray, val seq: Long) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Key) return false
            return seq == other.seq && authorKey.contentEquals(other.authorKey)
        }

        override fun hashCode(): Int {
            var result = authorKey.contentHashCode()
            result = 31 * result + seq.hashCode()
            return result
        }
    }

    // Храним полные полученные байты конверта (с подписью), чтобы запись можно
    // было снова разобрать после прюнинга/докачки.
    private data class LogEntry(val bytes: ByteArray, val timestampMs: Long)

    private val stored = HashMap<Key, LogEntry>()

    // Знаки вытесненных прюненгом записей (ключ -> хеш байт): дедуп по паре
    // (author_key, seq) переживает ретеншн (§2.1 спеки retention) — иначе повтор
    // доставленной записи воскрешал бы её в логе дублем. Ёмкость как у ядра
    // (MARK_TOMBSTONE_CAPACITY), вытеснение старых знаков — FIFO.
    private val prunedTombstones = object : LinkedHashMap<Key, ByteArray>() {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Key, ByteArray>?
        ) = size > TOMBSTONE_CAPACITY
    }

    // Следующий ожидаемый seq автора (водяной знак + 1, analog `marks`).
    // Ключ — hex author_key (ByteArray не подходит как ключ HashMap: identidad).
    // null — водяной знак ещё не установлен. Только растёт (монотонно).
    private val nextExpected = HashMap<String, Long>()

    private fun authorHex(authorKey: ByteArray) = RoomOpsCodec.bytesToHex(authorKey)

    val size: Int get() = stored.size

    override fun accept(bytes: ByteArray, verifier: SignatureVerifier): AcceptResult {
        val parsed = EnvelopeCodec.parse(bytes, verifier)
        if (parsed is EnvelopeCodec.ParseResult.Invalid) {
            return AcceptResult.Rejected(parsed.error)
        }
        parsed as EnvelopeCodec.ParseResult.Valid
        val envelope = parsed.envelope

        val key = Key(envelope.authorKey, envelope.seq)
        val previous = stored[key]
        if (previous != null) {
            // Дедуп по PK (C1): идентичный raw -> тихий игнор, иной raw -> отказ.
            return if (previous.bytes.contentEquals(bytes)) {
                AcceptResult.Duplicate(envelope)
            } else {
                AcceptResult.Rejected(
                    CoreError.Protocol.ReplayDetected("конфликт (author_key, seq) с иным содержимым")
                )
            }
        }

        // Запись вытеснена ретеншном, но знак помнит её содержимое: повтор тем же
        // содержимым — дубль без воскресания, иным — отказ по C1.
        prunedTombstones[key]?.let { hash ->
            return if (hash.contentEquals(sha256Bytes(bytes))) {
                AcceptResult.Duplicate(envelope)
            } else {
                AcceptResult.Rejected(
                    CoreError.Protocol.ReplayDetected(
                        "конфликт (author_key, seq) с иным содержимым после прюнинга"
                    )
                )
            }
        }

        stored[key] = LogEntry(bytes, envelope.timestampMs)

        // Первый конверт автора задаёт базовый водяной знак.
        val hex = authorHex(envelope.authorKey)
        if (!nextExpected.containsKey(hex)) {
            nextExpected[hex] = envelope.seq
        }
        // Продвинуть водяной знак по цепочке непрерывных записей (как в transport.rs).
        advanceWaterMark(envelope.authorKey)

        return AcceptResult.Accepted(envelope)
    }

    // Продвинуть nextExpected автора, пока contiguous цепочка в stored продолжается.
    private fun advanceWaterMark(authorKey: ByteArray) {
        var seq = nextExpected[authorHex(authorKey)] ?: return
        while (stored.containsKey(Key(authorKey, seq))) {
            seq++
        }
        nextExpected[authorHex(authorKey)] = seq
    }

    override fun lastHave(authorKey: ByteArray): Long? =
        nextExpected[authorHex(authorKey)]?.minus(1)

    override fun prune(policy: RetentionPolicy, nowMs: Long): PruneReport {
        var removed = 0
        var removedByAge = 0
        var removedByCount = 0

        val ageCutoff = nowMs - (policy.maxAgeMs ?: Long.MAX_VALUE)

        // Группируем ключи по автору и прюняем только доставленные (seq <= last_have).
        val byAuthor = stored.keys.groupBy { authorHex(it.authorKey) }
        for ((hex, keys) in byAuthor) {
            val lh = lastAfterHex(hex) ?: continue // ничего не доставлено — не прюняем

            // Доставленные записи подлежат прюнингу, отсортированные по seq убыванию
            // (самые свежие — ближе к last_have — храним в первую очередь).
            val delivered = keys.filter { it.seq <= lh }.sortedByDescending { it.seq }

            // Лимит по числу: храним maxDeliveredPerAuthor самых свежих доставленных.
            val keepByCount = delivered.take(policy.maxDeliveredPerAuthor).toSet()

            val toRemove = delivered.filter { entry ->
                entry !in keepByCount || (stored[entry]?.timestampMs ?: Long.MIN_VALUE) < ageCutoff
            }

            // Знаки вытесненных пишем по возрастанию seq: при переполнении ёмкости
            // остаются самые свежие вытеснения.
            for (entry in toRemove.sortedBy { it.seq }) {
                val entryTs = stored[entry]?.timestampMs ?: Long.MIN_VALUE
                stored.remove(entry)?.let { gone ->
                    prunedTombstones[entry] = sha256Bytes(gone.bytes)
                }
                removed++
                if (entryTs < ageCutoff) {
                    removedByAge++
                } else {
                    removedByCount++
                }
            }
        }

        return PruneReport(removed, removedByAge, removedByCount)
    }

    // lastHave, но по hex-ключу (избегаем проблем с ByteArray как ключом HashMap).
    private fun lastAfterHex(hex: String): Long? =
        nextExpected[hex]?.minus(1)

    override fun gapFillRequests(authorKey: ByteArray): List<GapFillRequest> =
        missingRanges(authorKey).map { range ->
            GapFillRequest(RoomOpsCodec.bytesToHex(authorKey), range.first, range.last)
        }

    override fun missingRanges(authorKey: ByteArray): List<LongRange> {
        val lh = lastHave(authorKey) ?: return emptyList()
        val authorSeqs =
            stored.keys.filter { it.authorKey.contentEquals(authorKey) }.map { it.seq }.toSortedSet()
        val maxSeq = authorSeqs.maxOrNull() ?: return emptyList()

        val ranges = mutableListOf<LongRange>()
        var from = lh + 1
        for (seq in authorSeqs.filter { it > lh }) {
            if (seq > from) {
                ranges.add(LongRange(from, seq - 1))
            }
            from = seq + 1
        }
        return ranges
    }

    // Есть ли уже запись автора с таким seq (для проверок и отладки).
    fun contains(authorKey: ByteArray, seq: Long): Boolean =
        stored.containsKey(Key(authorKey, seq))

    // Все записи лога — для повторного построения состояния RoomEngine после прюнинга.
    data class LogRecord(
        val authorKey: ByteArray,
        val seq: Long,
        val timestampMs: Long,
        val bytes: ByteArray
    )

    fun records(): List<LogRecord> =
        stored.map { (key, entry) ->
            LogRecord(key.authorKey.copyOf(), key.seq, entry.timestampMs, entry.bytes.copyOf())
        }

    companion object {
        // Ёмкость знаков вытесненных записей — как MARK_TOMBSTONE_CAPACITY ядра.
        internal const val TOMBSTONE_CAPACITY = 4096
    }
}
