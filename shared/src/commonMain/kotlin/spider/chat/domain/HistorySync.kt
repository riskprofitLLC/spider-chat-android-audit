package spider.chat.domain

// Перенос истории между своими устройствами (C2/C4, Ф7): новое устройство после
// импорта seed догоняет лог конвертов, который пропустило, — тем же путём
// приёма, что и обычная репликация (EnvelopeLog.accept: валидация -> подпись ->
// дедуп по C1), без нового механизма. После импорта видны недокачанные диапазоны
// (gapFillRequests) — по ним клиент запрашивает остаток у старого устройства.
class HistorySync(
    private val log: EnvelopeLog,
    private val verifier: SignatureVerifier
) {

    // Отчёт импорта порции записей лога со старого устройства.
    data class ImportReport(
        val accepted: Int,
        val duplicates: Int,
        val rejected: Int
    )

    // Импорт сырых байт конвертов в лог нового устройства: каждая запись проходит
    // обычный accept (подпись проверяется verifier'ом, дедуп по (author_key, seq)).
    fun importRecords(records: List<ByteArray>): ImportReport {
        var accepted = 0
        var duplicates = 0
        var rejected = 0
        for (bytes in records) {
            when (log.accept(bytes, verifier)) {
                is AcceptResult.Accepted -> accepted++
                is AcceptResult.Duplicate -> duplicates++
                is AcceptResult.Rejected -> rejected++
            }
        }
        return ImportReport(accepted, duplicates, rejected)
    }

    // Недокачанные диапазоны лога автора после (возможно, частичного) импорта —
    // по ним запрашиваем остаток у старого устройства (существующий gap-fill путь).
    fun pendingGaps(authorKeyHex: String): List<GapFillRequest> =
        log.gapFillRequests(RoomOpsCodec.hexToBytes(authorKeyHex))
}
