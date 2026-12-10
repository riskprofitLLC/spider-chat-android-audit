package spider.chat.domain

// Durable-resume отправителя медиа (§Ф5): прогресс отправки как bitmap чанков —
// содержание колонки sent_chunks хранилища media_transfers. Формат и канон
// дословно как SentChunksBitmap ядра (file_transfer.rs): строка БД держит
// прогресс, а не блобы, поэтому слой аддитивен и дешёв.
//
// Экспорт прогресса проведён через домен (CoreGateway.fileExportSentProgress,
// fileRestoreSentProgress, fileResumeFromChunk); разборщик формата остаётся здесь
// для колонки sent_chunks самого хоста (C6) — расхождение с ядром ловит
// CoreSentProgressParityTest по исходнику.

object MediaSentProgress {

    // Версия переносимого формата bitmap отправленных чанков.
    const val FORMAT_VERSION: Int = 1

    // Предел общего числа чанков передачи — окно отправки ядра.
    const val MAX_TOTAL_CHUNKS: Int = 65_536

    // Байт в слове bitmap и бит в байте — общая арифметика формата.
    const val WORD_BYTES: Int = 8
    const val BITS_IN_WORD: Int = 64

    // Предел слов bitmap при максимальном объёме.
    const val MAX_WORDS: Int = (MAX_TOTAL_CHUNKS + 63) / BITS_IN_WORD

    // Длина непереносимой части формата: version(u8) | total(u64) | words(u32).
    const val HEADER_LEN: Int = 13

    // Число слов bitmap под заявленный объём; null — объём вне окна отправки.
    fun wordsFor(total: Int): Int? =
        if (total <= 0 || total > MAX_TOTAL_CHUNKS) null else (total + 63) / BITS_IN_WORD

    // Точка возобновления отправителя по сохранённому прогрессу; null —
    // прогресса нет, хосту начинать с нуля.
    fun resumeFromChunk(progress: SentChunksBitmap?): Int? =
        progress?.firstUnsent()
}

class SentChunksBitmap private constructor(
    val total: Int,
    private val bits: LongArray
) {
    companion object {
        private const val VERSION_WIDTH = 1
        private const val VERSION_OFFSET = 0
        private const val TOTAL_OFFSET = VERSION_OFFSET + VERSION_WIDTH
        private const val LONG_BYTES = 8
        private const val INT_BYTES = 4
        private const val BYTE_BITS = 8
        private const val WORD_BITS_INT = 64

        // Новый bitmap под заявленный объём; null — объём вне окна отправки.
        fun of(total: Int): SentChunksBitmap? {
            val words = MediaSentProgress.wordsFor(total) ?: return null
            return SentChunksBitmap(total, LongArray(words))
        }

        // Разбор переносимого формата. Враждебный ввод — отказ по C7 до любой
        // аллокации: версия, окно объёма, точное число слов, точная длина буфера
        // и нули выше объёма проверяются до выделения массива.
        fun decode(bytes: ByteArray): DomainResult<SentChunksBitmap> {
            fun bad(reason: String) = DomainResult.Error(
                CoreError.Protocol.BadEnvelope("sent_chunks: $reason")
            )
            if (bytes.size < MediaSentProgress.HEADER_LEN) return bad("буфер короче заголовка")
            if (bytes[0].toInt() and 0xFF != MediaSentProgress.FORMAT_VERSION) {
                return bad("версия формата не ${MediaSentProgress.FORMAT_VERSION}")
            }
            var offset = TOTAL_OFFSET
            var total = readLE(bytes, offset, LONG_BYTES)
            offset += LONG_BYTES
            if (total <= 0 || total > MediaSentProgress.MAX_TOTAL_CHUNKS.toLong()) {
                return bad("объём $total вне окна отправки")
            }
            val words = readLE(bytes, offset, INT_BYTES)
            offset += INT_BYTES
            val expectedWords = MediaSentProgress.wordsFor(total.toInt())
                ?: return bad("объём $total вне окна отправки")
            if (words != expectedWords.toLong() || words > MediaSentProgress.MAX_WORDS.toLong()) {
                return bad("число слов $words не по канону для объёма $total")
            }
            if (bytes.size != (MediaSentProgress.HEADER_LEN + words * LONG_BYTES).toInt()) {
                return bad("длина буфера не совпадает с числом слов")
            }
            val parsed = LongArray(words.toInt())
            for (w in parsed.indices) {
                parsed[w] = readLE(bytes, offset, LONG_BYTES)
                offset += LONG_BYTES
            }
            // Канон: биты вне окна объёма обязаны быть нулями — иначе запись
            // заявляет отправку несуществующих чанков.
            val tailBits = total % WORD_BITS_LONG
            if (tailBits != 0L && parsed[parsed.size - 1] ushr tailBits.toInt() != 0L) {
                return bad("биты выше объёма $total не нули")
            }
            return DomainResult.Success(SentChunksBitmap(total.toInt(), parsed))
        }

        private const val WORD_BITS_LONG = 64L

        private fun readLE(bytes: ByteArray, at: Int, width: Int): Long {
            var value = 0L
            var shift = 0
            while (shift < width * BYTE_BITS) {
                value = value or ((bytes[at + shift / BYTE_BITS].toLong() and 0xFF) shl shift)
                shift += BYTE_BITS
            }
            return value
        }

        private fun writeLE(out: ByteArray, at: Int, value: Long, width: Int): Int {
            var offset = at
            var shift = 0
            while (shift < width * BYTE_BITS) {
                putByte(out, offset, ((value ushr shift).and(0xFF)).toInt())
                offset++
                shift += BYTE_BITS
            }
            return offset
        }

        private fun putByte(out: ByteArray, at: Int, value: Int) {
            out[at] = value.toByte()
        }
    }

    // Отметить чанк отправленным; false — индекс вне окна объёма.
    fun mark(index: Int): Boolean {
        if (index < 0 || index >= total) return false
        bits[index / WORD_BITS_INT] =
            bits[index / WORD_BITS_INT] or (1L shl (index % WORD_BITS_INT))
        return true
    }

    // Был ли чанк отправлен; индекс вне окна объёма — не отправлен.
    fun isSent(index: Int): Boolean {
        if (index < 0 || index >= total) return false
        return (bits[index / WORD_BITS_INT] shr (index % WORD_BITS_INT)) and 1L == 1L
    }

    // Первый незасланный чанк; равен объёму, когда отправлены все.
    fun firstUnsent(): Int {
        for ((w, word) in bits.withIndex()) {
            val inv = word.inv()
            if (inv != 0L) {
                val idx = w * WORD_BITS_INT + java.lang.Long.numberOfTrailingZeros(inv)
                return minOf(idx, total)
            }
        }
        return total
    }

    // Сколько чанков отмечено отправленными.
    fun sentCount(): Int = bits.sumOf { java.lang.Long.bitCount(it) }

    // Сериализация в переносимый формат колонки sent_chunks:
    // version(u8) | total(u64 LE) | words(u32 LE) | слова LE.
    fun encode(): ByteArray {
        val out = ByteArray(MediaSentProgress.HEADER_LEN + bits.size * LONG_BYTES)
        putByte(out, VERSION_OFFSET, MediaSentProgress.FORMAT_VERSION)
        var offset = writeLE(out, TOTAL_OFFSET, total.toLong(), LONG_BYTES)
        offset = writeLE(out, offset, bits.size.toLong(), INT_BYTES)
        for (word in bits) {
            offset = writeLE(out, offset, word, LONG_BYTES)
        }
        return out
    }
}
