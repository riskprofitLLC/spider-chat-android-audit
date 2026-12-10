package spider.chat.domain

// Доменные операции над медиа-чанками без крипты (аудит, фаза 2.16 — зона A3):
// план докачки пропусков и границы нарезки буфера. Клиенты получают общую
// логику запроса WANT вместо копий; крипта чанка остаётся в ядре и векторном
// порте jvmTest (CryptoVectorTest media_*).
object MediaChunkGapPlanner {

    // Сколько индексов просить в одном кадре WANT (зеркало FILE_WANT_BATCH ядра).
    const val WANT_BATCH = 64

    // Размер чанка по умолчанию (зеркало media.rs DEFAULT_CHUNK_SIZE).
    const val DEFAULT_CHUNK_SIZE = 64 * 1024

    // Недостающие индексы по возрастанию: всё, чего нет в принятом наборе.
    fun missingIndices(totalChunks: Int, receivedIndices: Set<Int>): List<Int> {
        require(totalChunks >= 0) { "totalChunks не может быть отрицательным" }
        return (0 until totalChunks).filter { it !in receivedIndices }
    }

    // Очередная порция запроса докачки: первые недостающие, не больше batch.
    fun nextWantBatch(
        totalChunks: Int,
        receivedIndices: Set<Int>,
        batch: Int = WANT_BATCH
    ): List<Int> {
        require(batch > 0) { "размер порции обязан быть положительным" }
        return missingIndices(totalChunks, receivedIndices).take(batch)
    }

    // Файл принят целиком: все индексы 0 until total на месте (дубли не мешают).
    fun isComplete(totalChunks: Int, receivedIndices: Set<Int>): Boolean =
        missingIndices(totalChunks, receivedIndices).isEmpty()

    // Границы чанков буфера фиксированным размером, последний — остаток;
    // пустой буфер не даёт чанков (зеркало media.rs chunk_bounds).
    fun chunkBounds(len: Int, chunkSize: Int = DEFAULT_CHUNK_SIZE): List<Pair<Int, Int>> {
        require(chunkSize > 0) { "размер чанка обязан быть положительным" }
        require(len >= 0) { "длина буфера не может быть отрицательной" }
        val out = mutableListOf<Pair<Int, Int>>()
        var start = 0
        while (start < len) {
            val end = minOf(start + chunkSize, len)
            out += start to end
            start = end
        }
        return out
    }
}