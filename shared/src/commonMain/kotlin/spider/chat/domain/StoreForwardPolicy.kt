package spider.chat.domain

// Политика store-and-forward на стороне домена (линия Ф6): зеркало констант и
// чистой арифметики store_forward.rs v1 (спека store-forward-scheme.md) —
// единый источник для обоих клиентов и будущего JVM-порта блобов SF.
object StoreForwardPolicy {

    // Версия формата блоба и длина фиксированного заголовка (v1: 71 байт LE).
    const val SF_BLOB_VERSION: Int = 1
    const val HEADER_LEN = 71
    // v2 (B1-A, коммит A1 1e1f7c8): version=2 || sender_key(32) || recipient(32) || ... = 103 байта;
    // ядро теперь печатает только v2, v1 отклоняет (purge-and-resend), но разбор v1 оставлен.
    const val SF_BLOB_VERSION_V2: Int = 2
    const val HEADER_LEN_V2 = 103

    // Длина заголовка по байту версии; null — чужая версия (UnknownVersion).
    fun headerLenOf(version: Int): Int? = when (version) {
        SF_BLOB_VERSION -> HEADER_LEN
        SF_BLOB_VERSION_V2 -> HEADER_LEN_V2
        else -> null
    }

    // Тег AEAD и потолок открытого текста блоба (зеркало MAX_SF_PLAINTEXT).
    const val SF_TAG_LEN = 16
    const val MAX_SF_PLAINTEXT = 4L * 1024 * 1024

    // Сложность антиспама по умолчанию (именной параметр схемы v1).
    const val DEFAULT_DIFFICULTY_BITS = 16

    // TTL блоба по умолчанию — предложение 24 ч (гейт Ф6 — час офлайна);
    // фиксируется решением оператора вместе с инкрементом C6 (F-z45).
    const val DEFAULT_SF_TTL_MS = 24L * 60 * 60 * 1000

    // Префикс входа токена антиспама.
    val TOKEN_PREFIX = "spider-chat/v1/sf-token/".toByteArray()

    // Блоб короче заголовка — структурный отказ до разбора полей (BadEnvelope).
    fun hasValidHeaderLength(blobLen: Int): Boolean = blobLen >= HEADER_LEN

    // Потолок тела блоба: payload_len <= MAX_SF_PLAINTEXT + TAG (до AEAD, F-z62).
    fun withinPayloadCeiling(payloadLen: Long): Boolean =
        payloadLen in 0..(MAX_SF_PLAINTEXT + SF_TAG_LEN)

    // TTL: просрочено если now > created_at + ttl (BadEnvelope). ttl как u64:
    // отрицательный Long = значение >= 2^63 — срок в далёком будущем, не истёк.
    // Сложение насыщающее — ни created_at = Long.MIN_VALUE, ни ttl = MAX не дают заворота.
    fun isExpired(createdAtMs: Long, ttlMs: Long, nowMs: Long): Boolean {
        if (ttlMs < 0) return false
        val room = Long.MAX_VALUE - createdAtMs
        val expiresAt = if (ttlMs > room) Long.MAX_VALUE else createdAtMs + ttlMs
        return nowMs > expiresAt
    }

    // D3 аудита 2026-11-27 (cross-language drift с ядром): токен антиспама привязан к
    // телу блоба и ttl — SHA-256(prefix || body_hash || recipient || created_at LE ||
    // ttl LE || nonce LE), байт в байт как antispam_token_bound в core-rust
    // (spider-core/src/sf.rs, коммиты b2c52ca + f1ac9bf). Wire-формат блоба не меняется.
    fun antispamToken(
        bodyHash: ByteArray,
        recipientKey: ByteArray,
        createdAtMs: Long,
        ttlMs: Long,
        nonce: Long
    ): ByteArray {
        val data = TOKEN_PREFIX + bodyHash + recipientKey +
            le64(createdAtMs) + le64(ttlMs) + le64(nonce)
        return sha256Bytes(data)
    }

    // body_hash блоба: sha256 по CIPHERTEXT без тега AEAD (зеркало sf_body_hash):
    // в GCM ciphertext от AAD не зависит, хеш стабилен при смене nonce в заголовке.
    // Тело короче тега (payload_len < SF_TAG_LEN) — хеш пустого тела, без падения.
    // Длина заголовка зависит от версии блоба (v1=71, v2=103).
    fun bodyHash(blob: ByteArray): ByteArray {
        val hlen = if (blob.isNotEmpty()) headerLenOf(blob[0].toInt() and 0xFF) ?: HEADER_LEN else HEADER_LEN
        val bodyEnd = maxOf(hlen, blob.size - SF_TAG_LEN)
        return sha256Bytes(blob.copyOfRange(hlen, bodyEnd))
    }

    // Число ведущих нулевых бит хеша.
    fun leadingZeroBits(hash: ByteArray): Int {
        var bits = 0
        for (b in hash) {
            if (b.toInt() == 0) {
                bits += 8
            } else {
                // leading_zeros байта (u8), не 32-битного Int: 0x80 -> 0, 0x01 -> 7.
                bits += Integer.numberOfLeadingZeros(b.toInt() and 0xFF) - 24
                break
            }
        }
        return bits
    }

    // Проверка выполнения работы антиспама (проверяющая сторона, без секрета).
    fun antispamOk(
        bodyHash: ByteArray,
        recipientKey: ByteArray,
        createdAtMs: Long,
        ttlMs: Long,
        nonce: Long,
        difficultyBits: Int
    ): Boolean = leadingZeroBits(antispamToken(bodyHash, recipientKey, createdAtMs, ttlMs, nonce)) >= difficultyBits

    // Разобранный заголовок блоба: v1 (71 байт) — version || recipient || ...;
    // v2 (103 байта) — version || sender_key(32) || recipient(32) || ... (B1-A).
    // senderKey у v1 — нули, как parse_header ядра.
    data class SfHeader(
        val senderKey: ByteArray,
        val recipientKey: ByteArray,
        val createdAtMs: Long,
        val ttlMs: Long,
        val dmSeq: Long,
        val difficultyBits: Int,
        val antispamNonce: Long,
        val payloadLen: Long
    )

    // Отказ cheap-проверки до AEAD; имена — коды C7 ядра.
    enum class SfCheapError { BadEnvelope, UnknownVersion, Invalid }

    // Результат cheap-проверки: разобранный заголовок либо отказ с кодом C7.
    sealed interface SfCheapResult {
        data class Valid(val header: SfHeader) : SfCheapResult
        data class Rejected(val error: SfCheapError) : SfCheapResult
    }

    // Дешёвая проверка блоба до расшифровки (зеркало verify_sf_blob_cheap /
    // open_sf_blob, store_forward.rs): порядок «от дешёвых к дорогим» —
    // структура/версия -> точная длина -> потолок тела -> TTL (i128, без
    // заворота) -> антиспам. Успех — разобранный заголовок, хост его не читает.
    fun verifyCheap(blob: ByteArray, nowMs: Long): SfCheapResult {
        if (blob.size < HEADER_LEN) return SfCheapResult.Rejected(SfCheapError.BadEnvelope)
        val version = blob[0].toInt() and 0xFF
        val hlen = headerLenOf(version)
            ?: return SfCheapResult.Rejected(SfCheapError.UnknownVersion)
        // Заголовок v2 длиннее: короткий блоб с версией 2 — BadEnvelope до разбора полей
        // (как take_* с bounds-check в parse_header ядра).
        if (blob.size < hlen) return SfCheapResult.Rejected(SfCheapError.BadEnvelope)
        // v2: sender_key сразу после версии, recipient сдвинут на 32 байта.
        val sender = if (version == SF_BLOB_VERSION_V2) blob.copyOfRange(1, 33) else ByteArray(32)
        val recipientOff = if (version == SF_BLOB_VERSION_V2) 33 else 1
        val recipient = blob.copyOfRange(recipientOff, recipientOff + 32)
        val createdAtMs = readLe64(blob, recipientOff + 32)
        val ttlMs = readLe64(blob, recipientOff + 40)
        val dmSeq = readLe64(blob, recipientOff + 48)
        val difficultyBits = readLe16(blob, recipientOff + 56)
        val antispamNonce = readLe64(blob, recipientOff + 58)
        val payloadLen = readLe32(blob, recipientOff + 66)
        // Точная длина: сложение насыщающее, без заворота (D26).
        val expected = if (payloadLen > Long.MAX_VALUE - hlen) Long.MAX_VALUE
            else payloadLen + hlen
        if (expected != blob.size.toLong()) return SfCheapResult.Rejected(SfCheapError.BadEnvelope)
        // Потолок тела до аллокации и AEAD (F-z62).
        if (payloadLen > MAX_SF_PLAINTEXT + SF_TAG_LEN) return SfCheapResult.Rejected(SfCheapError.Invalid)
        if (isExpired(createdAtMs, ttlMs, nowMs)) return SfCheapResult.Rejected(SfCheapError.BadEnvelope)
        // Тело уже проверено по точной длине выше — bodyHash безопасно считать от заголовка.
        if (!antispamOk(bodyHash(blob), recipient, createdAtMs, ttlMs, antispamNonce, difficultyBits)) {
            return SfCheapResult.Rejected(SfCheapError.Invalid)
        }
        return SfCheapResult.Valid(
            SfHeader(sender, recipient, createdAtMs, ttlMs, dmSeq, difficultyBits, antispamNonce, payloadLen)
        )
    }

    private fun le64(v: Long) = ByteArray(8).also {
        for (i in 0..7) it[i] = (v shr (8 * i)).toByte()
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

    private fun readLe16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
}
