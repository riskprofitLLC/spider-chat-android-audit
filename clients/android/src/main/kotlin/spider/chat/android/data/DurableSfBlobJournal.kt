package spider.chat.android.data

import spider.chat.domain.RoomOpsCodec
import java.io.File
import java.security.MessageDigest

// Durable-журнал обработанных SF-блобов (линия Ф6, гейт «Android survives OS
// pressure»): хеши (SHA-256 hex) блобов, успешно открытых и применённых к логу,
// живут в файле приложения. После убийства процесса ОС или перезагрузки
// перезапрошенные у держателя блобы фильтруются по журналу — применяются только
// недостающие, обработанные до смерти процесса не дублируются (приёмный лог и так
// дедупит конверты по (author_key, seq), журнал даёт cheap-отказ до открытия).
class DurableSfBlobJournal(
    private val journalFile: File
) {
    private val seen = mutableSetOf<String>()

    init {
        replay()
    }

    // Блоб уже обработан до смерти процесса — после рестарта не применяем повторно.
    fun isSeen(blob: ByteArray): Boolean = seen.contains(hashHex(blob))

    // Блоб успешно открыт и применён — помечаем, чтобы рестарт его не повторил.
    fun markSeen(blob: ByteArray) {
        if (seen.add(hashHex(blob))) persist()
    }

    // Число помеченных блобов — для диагностики и тестов.
    fun seenCount(): Int = seen.size

    private fun hashHex(blob: ByteArray): String = RoomOpsCodec.bytesToHex(
        MessageDigest.getInstance("SHA-256").digest(blob)
    )

    // Перезапись журнала текущим набором хешей через временный файл: обрыв на
    // середине не оставляет битый журнал (как в DurableOutboxStorage).
    private fun persist() {
        val body = seen.sorted().joinToString("") { it + "\n" }
        journalFile.parentFile?.mkdirs()
        val tmp = File(journalFile.parentFile, journalFile.name + ".tmp")
        tmp.writeText(body)
        if (!tmp.renameTo(journalFile)) {
            tmp.copyTo(journalFile, overwrite = true)
            tmp.delete()
        }
    }

    // Восстановление после смерти процесса/перезагрузки: битые строки пропускаем.
    private fun replay() {
        if (!journalFile.isFile) return
        journalFile.readLines().forEach { line ->
            if (line.isBlank()) return@forEach
            seen.add(line.trim())
        }
    }

    companion object {
        // Имя файла журнала в каталоге приложения.
        const val JOURNAL_NAME = "sf-blobs-seen.txt"

        // Файл журнала для каталога приложения — единственная точка пути.
        fun journalFileIn(filesDir: File): File = File(filesDir, JOURNAL_NAME)
    }
}
