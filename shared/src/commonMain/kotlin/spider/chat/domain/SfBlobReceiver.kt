package spider.chat.domain

// Приём SF-блобов на стороне домена (линия Ф6, store-forward-client.md §3):
// дедуп по хешу сырых байт (репликация в mesh, повторный пуш держателя) +
// cheap-проверка StoreForwardPolicy.verifyCheap ДО AEAD. Успех — разобранный
// заголовок для клиента, который открывает блоб ключом приёмной цепочки.
class SfBlobReceiver(
    // Ёмкость множества «уже виденных» блобов, FIFO по порядку приёма
    // (как знаки вытесненных записей, retention.md §2.1).
    private val seenCapacity: Int = SEEN_CAPACITY
) {
    sealed interface IntakeResult {
        // Тот же блоб уже принимался — повтор не обрабатывается (без воскрешения).
        data class Duplicate(val blobHash: ByteArray) : IntakeResult
        // Cheap-проверка отказала (структура/версия/длина/TTL/антиспам) — код C7.
        data class Rejected(val error: StoreForwardPolicy.SfCheapError) : IntakeResult
        // Блоб валиден и свеж: клиент открывает его AEAD и подаёт конверт в приёмный путь.
        data class Ready(val header: StoreForwardPolicy.SfHeader, val blobHash: ByteArray) : IntakeResult
    }

    private val seen = ArrayDeque<ByteArray>(seenCapacity)
    private val seenSet = HashSet<String>(seenCapacity * 2)

    fun intake(blob: ByteArray, nowMs: Long): IntakeResult {
        val hash = sha256Bytes(blob)
        val key = RoomOpsCodec.bytesToHex(hash)
        if (!seenSet.add(key)) return IntakeResult.Duplicate(hash)
        if (seen.size >= seenCapacity) {
            val evicted = seen.removeFirst()
            seenSet.remove(RoomOpsCodec.bytesToHex(evicted))
        }
        seen.addLast(hash)
        return when (val cheap = StoreForwardPolicy.verifyCheap(blob, nowMs)) {
            is StoreForwardPolicy.SfCheapResult.Valid -> IntakeResult.Ready(cheap.header, hash)
            is StoreForwardPolicy.SfCheapResult.Rejected -> IntakeResult.Rejected(cheap.error)
        }
    }

    companion object {
        const val SEEN_CAPACITY = 4096
    }
}
