package spider.chat.domain

// Журнал отправки ядра (§Ф5, C5 v3): байты export_send_log непрозрачны для
// клиента — ядро само разбирает их при restore_send_log. Клиент лишь держит
// файл между запусками и вливает его обратно при старте.
class SendLogJournal(
    private val path: String,
    private val gateway: CoreGateway?,
    // Минимальный интервал между выгрузками при потоковой отправке: журнал
    // содержит блобы всех передач, выгрузка на каждый чанк — квадратичная работа.
    private val minIntervalMs: Long = 2_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private var lastPersistMs: Long = -minIntervalMs

    // Восстановление после рестарта: влить сохранённый журнал в ядро.
    // null — восстанавливать нечего (нет файла, пустой файл или ядро не подключено).
    fun restore(): DomainResult<Unit>? {
        val gw = gateway ?: return null
        val bytes = readFileBytes(path) ?: return null
        if (bytes.isEmpty()) return null
        return gw.restoreSendLog(bytes)
    }

    // Выгрузка журнала ядра в файл. Пустой экспорт файл не затирает: отличить
    // «ядро не запущено» от «журнал пуст» нельзя, а потеря журнала хуже лишнего файла.
    // force=false — не чаще minIntervalMs; завершение/отказ передают force=true.
    fun persist(force: Boolean = false): Boolean {
        val gw = gateway ?: return false
        val now = nowMs()
        if (!force && now - lastPersistMs < minIntervalMs) return false
        val bytes = try {
            gw.exportSendLog()
        } catch (e: Exception) {
            return false
        }
        if (bytes.isEmpty()) return false
        writeFileAtomic(path, bytes)
        lastPersistMs = now
        return true
    }
}
