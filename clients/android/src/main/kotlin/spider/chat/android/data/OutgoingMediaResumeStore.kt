package spider.chat.android.data

import spider.chat.domain.CoreError
import spider.chat.domain.DomainResult
import spider.chat.domain.SentChunksBitmap
import java.io.File
import java.util.Base64

// Запись исходящей передачи в durable-журнале прогресса (§Ф5): прогресс —
// битмап ушедших чанков в переносимом формате колонки sent_chunks ядра.
// Байты файла здесь не хранятся, строка журнала не дублирует файл, поэтому
// журнал переживает смерть процесса дешево.
data class OutgoingResumeEntry(
    val transferIdHex: String,
    val peerKeyHex: String,
    val mediaIdHex: String,
    val totalChunks: Int,
    val totalSizeBytes: Long,
    val bitmap: SentChunksBitmap
) {
    // Ушедшие индексы — производные от битмапа прогресса (§Ф5): своего набора
    // чанков клиент не ведёт, авторитет отправки — реестр ядра.
    val sentIndices: Set<Int>
        get() = (0 until totalChunks).filter { bitmap.isSent(it) }.toSet()

    // Первый незасланный чанк — точка возобновления; равен totalChunks, когда всё ушло.
    val resumeFromChunk: Int
        get() = bitmap.firstUnsent()

    // Передача ещё не доправлена — есть что возобновлять.
    val isIncomplete: Boolean get() = bitmap.sentCount() < totalChunks
}

// Durable-журнал прогресса ИСХОДЯЩИХ передач — клиентская половина durable-resume
// медиа поверх экспорта ядра (§Ф5): сохраняемые байты берутся из реестра ядра
// (file_export_sent_progress), а не считаются клиентом заново. Возобновление после
// смерти процесса продолжает с первого незасланного чанка вместо повтора файла с
// нуля; повреждённая запись — громкий отказ с причиной в таксономии домена.
class OutgoingMediaResumeStore(
    private val journalFile: File
) {
    private val entries = mutableMapOf<String, OutgoingResumeEntry>()

    // Битые строки журнала (§Ф5 «отказ с причиной»): считаем, чтобы UI назвал причину.
    var corruptLines: Int = 0
        private set

    // Повреждённые записи по transfer_id (§Ф5): передача помнится испорченной с
    // причиной — UI называет её вместо молчаливого старта файла с нуля.
    private val corruptions = mutableMapOf<String, String>()

    init {
        replay()
    }

    // Открыть или обновить запись передачи. Конфликт объёма — отказ: тот же
    // transfer_id с другим totalChunks это другая передача, путать их нельзя.
    fun open(
        transferIdHex: String,
        peerKeyHex: String,
        mediaIdHex: String,
        totalChunks: Int,
        totalSizeBytes: Long
    ): DomainResult<Unit> {
        if (totalChunks <= 0) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("заявленный объём передачи неизвестен")
            )
        }
        val existing = entries[transferIdHex]
        if (existing != null && existing.totalChunks != totalChunks) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope(
                    "конфликт объёма передачи ${transferIdHex.take(8)}… : было " +
                        "${existing.totalChunks}, заявлено $totalChunks"
                )
            )
        }
        entries[transferIdHex] = OutgoingResumeEntry(
            transferIdHex = transferIdHex,
            peerKeyHex = peerKeyHex,
            mediaIdHex = mediaIdHex,
            totalChunks = totalChunks,
            totalSizeBytes = totalSizeBytes,
            bitmap = existing?.bitmap ?: SentChunksBitmap.of(totalChunks)
                ?: return DomainResult.Error(
                    CoreError.Protocol.BadEnvelope("объём $totalChunks вне окна отправки")
                )
        )
        persist()
        return DomainResult.Success(Unit)
    }

    // Записать прогресс, выгруженный из реестра ядра (§Ф5): байты битмапа —
    // авторитет отправки, клиент их только хранит (C6). Конфликт объёма и битые
    // байты — отказ с причиной по C7; ушедшие индексы сливаются, прогресс не регрессирует.
    fun recordExported(transferIdHex: String, bitmapBytes: ByteArray): DomainResult<Unit> {
        val e = entries[transferIdHex]
            ?: return DomainResult.Error(
                CoreError.Protocol.BadEnvelope("передача ${transferIdHex.take(8)}… неизвестна")
            )
        val exported = when (val r = SentChunksBitmap.decode(bitmapBytes)) {
            is DomainResult.Error -> return r
            is DomainResult.Success -> r.value
        }
        if (exported.total != e.totalChunks) {
            return DomainResult.Error(
                CoreError.Protocol.BadEnvelope(
                    "конфликт объёма передачи ${transferIdHex.take(8)}… : в журнале " +
                        "${e.totalChunks}, ядро отдало ${exported.total}"
                )
            )
        }
        for (index in 0 until exported.total) {
            if (exported.isSent(index)) e.bitmap.mark(index)
        }
        persist()
        return DomainResult.Success(Unit)
    }

    // Байты прогресса для влива обратно в ядро после рестарта (§Ф5); null —
    // запись неизвестна.
    fun bitmapBytesOf(transferIdHex: String): ByteArray? =
        entries[transferIdHex]?.bitmap?.encode()

    // Незавершённые записи журнала (§Ф5): UI показывает возобновление по ним.
    fun incompleteEntries(): List<OutgoingResumeEntry> =
        entries.values.filter { it.isIncomplete }

    fun entryOf(transferIdHex: String): OutgoingResumeEntry? = entries[transferIdHex]

    fun sentIndicesOf(transferIdHex: String): Set<Int>? = entries[transferIdHex]?.sentIndices

    fun resumeFromOf(transferIdHex: String): Int? = entries[transferIdHex]?.resumeFromChunk

    // Причины отказа по повреждённым записям журнала (§Ф5): UI показывает их
    // рядом с карточкой передачи вместо молчаливого «начато заново».
    fun corruptionReasons(): Map<String, String> = corruptions.toMap()

    // Завершённые передачи из журнала убираем: возобновлять нечего.
    fun close(transferIdHex: String) {
        if (entries.remove(transferIdHex) != null) persist()
        corruptions.remove(transferIdHex)
    }

    fun clear() {
        entries.clear()
        corruptions.clear()
        persist()
    }

    // Запись журнала через временный файл (§Ф5): обрыв на середине не оставляет
    // битый журнал вместо прежнего хорошего.
    private fun persist() {
        val body = entries.values.joinToString("") { e ->
            listOf(
                e.transferIdHex,
                e.peerKeyHex,
                e.mediaIdHex,
                e.totalChunks.toString(),
                e.totalSizeBytes.toString(),
                Base64.getEncoder().encodeToString(e.bitmap.encode())
            ).joinToString("|") + "\n"
        }
        journalFile.parentFile?.mkdirs()
        val tmp = File(journalFile.parentFile, journalFile.name + ".tmp")
        tmp.writeText(body)
        if (!tmp.renameTo(journalFile)) {
            tmp.copyTo(journalFile, overwrite = true)
            tmp.delete()
        }
    }

    // Восстановление после смерти процесса (§Ф5): битые строки пропускаем и
    // передачу без объяснения.
    private fun replay() {
        if (!journalFile.isFile) return
        journalFile.readLines().forEach { line ->
            if (line.isBlank()) return@forEach
            val parts = line.trim().split('|')
            if (parts.size != FIELD_COUNT) {
                corruptLines++
                return@forEach
            }
            val total = parts[3].toIntOrNull()
            val size = parts[4].toLongOrNull()
            if (total == null || total <= 0 || size == null) {
                corruptLines++
                corruptions[parts[0]] = "битые поля объёма в записи прогресса"
                return@forEach
            }
            val bitmap = decodeProgressField(parts[5], total)
            if (bitmap == null) {
                corruptLines++
                corruptions[parts[0]] = "битые байты прогресса отправки"
                return@forEach
            }
            entries[parts[0]] = OutgoingResumeEntry(
                transferIdHex = parts[0],
                peerKeyHex = parts[1],
                mediaIdHex = parts[2],
                totalChunks = total,
                totalSizeBytes = size,
                bitmap = bitmap
            )
        }
    }

    // Разбор поля прогресса строки журнала (§Ф5): base64 байтов битмапа —
    // текущий формат; список индексов — довоенный формат, переводится в битмап,
    // чтобы прогресс пользователя не терялся из-за смены представления.
    private fun decodeProgressField(field: String, total: Int): SentChunksBitmap? {
        val fresh = SentChunksBitmap.of(total) ?: return null
        val bytes = try {
            Base64.getDecoder().decode(field)
        } catch (e: IllegalArgumentException) {
            null
        }
        if (bytes != null && bytes.isNotEmpty()) {
            return when (val r = SentChunksBitmap.decode(bytes)) {
                is DomainResult.Error -> null
                is DomainResult.Success -> r.value
            }
        }
        // Старый формат: «0,1,2» — индексы ушедших чанков.
        val raw = field.split(',')
        val indices = raw.mapNotNull { it.trim().toIntOrNull() }.filter { it in 0 until total }
        if (indices.size != raw.count { it.isNotBlank() }) return null
        indices.forEach { fresh.mark(it) }
        return fresh
    }

    companion object {
        // Имя файла журнала в каталоге приложения.
        const val JOURNAL_NAME = "media-outgoing-resume.txt"

        // Файл журнала для каталога приложения — единственная точка пути.
        fun journalFileIn(filesDir: File): File = File(filesDir, JOURNAL_NAME)

        // Число полей строки журнала.
        const val FIELD_COUNT = 6
    }
}
