package spider.chat.domain

// Маппинг записей лога комнаты в групповые записи (GroupRecord) — проводка
// GroupEpochState в приёмный путь (A3-O02, F-z54). Код типа epoch_keys —
// 0x16, ратифицирован инкрементом C3 v2.2 (решение оператора 2026-12-09).

// Код типа epoch_keys: берётся из реестра кодов типа — единственная точка
// смены кода вместе с EnvelopeType.
const val EPOCH_KEYS_TYPE_CODE: Int = TypeCodeRegistry.EPOCH_KEYS_CODE
val EPOCH_KEYS_ENVELOPE_TYPE: EnvelopeType get() = EnvelopeType.EPOCH_KEYS

// Версия батч-формы payload рассылки ключей (group-scheme-spec §3, чанк 5).
private const val DISTRIBUTION_BATCH_VERSION: Int = 0x02

// Причина объявления поколения на проводе (u8): порядок как в enum.
private val REASON_WIRE = EpochRekeyReason.entries.mapIndexed { i, r -> i to r }.toMap()
private val REASON_BY_WIRE = REASON_WIRE.entries.associate { (k, v) -> k to v }

// Запись лога -> групповая запись; null — запись не участвует в групповом apply.
fun groupRecordOf(
    record: StoredEnvelope,
    epochKeysTypeCode: Int = EPOCH_KEYS_TYPE_CODE
): GroupRecord? {
    val base = GroupRecord(
        authorKeyHex = record.authorKeyHex,
        seq = record.seq.toULong(),
        timestampMs = record.timestampMs,
        kind = GroupRecordKind.JOIN // переопределяется ниже
    )
    return when (record.typeCode) {
        EnvelopeType.JOIN.code -> base.copy(kind = GroupRecordKind.JOIN)
        EnvelopeType.LEAVE.code -> base.copy(kind = GroupRecordKind.LEAVE)
        epochKeysTypeCode -> decodeEpochKeys(record, base)
        else -> null
    }
}

// Разбор payload epoch_keys: батч (0x02 | body) или legacy body; объявление —
// ровно 9 байт (new_gen u64 LE | reason u8). Иное — null (BadEnvelope на вызывающем).
private fun decodeEpochKeys(record: StoredEnvelope, base: GroupRecord): GroupRecord? {
    val p = record.payloadBytes
    // Объявление поколения: payload-header new_gen + причина, ровно 9 байт.
    if (p.size == 9) {
        val newGen = readLe64(p, 0).toULong()
        val reason = REASON_BY_WIRE[p[8].toInt() and 0xFF] ?: return null
        return base.copy(kind = GroupRecordKind.DECLARATION, newGen = newGen, reason = reason)
    }
    val (epoch, entries) = decodeDistribution(p) ?: return null // как в ядре: батч с фолбэком на legacy
    return base.copy(
        kind = GroupRecordKind.DISTRIBUTION,
        epoch = epoch.toULong(),
        entries = entries.map {
            GroupDistributionEntry(
                recipientKeyHex = RoomOpsCodec.bytesToHex(it.first),
                dmSeq = it.second.toULong(),
                wrappedSk = it.third
            )
        }
    )
}

// Тело рассылки: epoch u64 LE | count u32 LE | entries { recipient 32 | dm_seq u64 LE | len u32 LE | wrapped }.
// Как в ядре (group.rs decode_distribution): при первом байте 0x02 — сначала батч-разбор,
// при его несходимости — legacy-разбор (legacy-записи с младшим байтом epoch = 0x02
// остаются совместимыми); иначе — сразу legacy. null — BadEnvelope.
private fun decodeDistribution(bytes: ByteArray): Pair<Long, List<Triple<ByteArray, Long, ByteArray>>>? {
    if (bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) == DISTRIBUTION_BATCH_VERSION) {
        decodeDistributionBody(bytes, 1)?.let { return it }
    }
    return decodeDistributionBody(bytes, 0)
}

private fun decodeDistributionBody(
    bytes: ByteArray,
    startAt: Int
): Pair<Long, List<Triple<ByteArray, Long, ByteArray>>>? {
    var at = startAt
    fun takeU32(): Long? {
        if (bytes.size < at + 4) return null
        val v = readLe32(bytes, at); at += 4; return v
    }
    fun takeU64(): Long? {
        if (bytes.size < at + 8) return null
        val v = readLe64(bytes, at); at += 8; return v
    }
    val epoch = takeU64() ?: return null
    val count = takeU32() ?: return null
    if (count < 0 || count > 1_000_000) return null
    val entries = mutableListOf<Triple<ByteArray, Long, ByteArray>>()
    for (i in 0 until count) {
        if (bytes.size < at + 32) return null
        val recipient = bytes.copyOfRange(at, at + 32); at += 32
        val dmSeq = takeU64() ?: return null
        val wrappedLen = takeU32() ?: return null
        if (wrappedLen < 0 || bytes.size < at + wrappedLen) return null
        val wrapped = bytes.copyOfRange(at, at + wrappedLen.toInt()); at += wrappedLen.toInt()
        entries.add(Triple(recipient, dmSeq, wrapped))
    }
    if (at != bytes.size) return null // хвост недопустим — payload каноничен
    return epoch to entries
}

private fun readLe64(bytes: ByteArray, at: Int): Long {
    var v = 0L
    for (i in 7 downTo 0) v = (v shl 8) or (bytes[at + i].toLong() and 0xFF)
    return v
}

private fun readLe32(bytes: ByteArray, at: Int): Long =
    (bytes[at].toLong() and 0xFF) or
        ((bytes[at + 1].toLong() and 0xFF) shl 8) or
        ((bytes[at + 2].toLong() and 0xFF) shl 16) or
        ((bytes[at + 3].toLong() and 0xFF) shl 24)
