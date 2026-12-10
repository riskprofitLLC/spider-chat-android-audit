package spider.chat.domain

// Пределы приёма медиа на стороне клиента (F-z62/Fz73 аудита): ядро не
// ограничивает ресурсы приёмника — число передач без предела и без TTL,
// заявленный total не проверяется. Клиент знает политику устройства и обязан
// отказывать ДО начала приёма явным статусом, а не расти буфером.
// Единая точка для Android и desktop вместо двух копий (симметрия Ф5/Ф6).
// Причина отказа политики приёма — перечисление, а не строка: клиент показывает
// причину по варианту и маппит её в TransferInterrupt без разбора текста.
enum class MediaRejection {
    FILE_TOO_LARGE,
    TOO_MANY_ACTIVE
}

object MediaTransferLimits {

    // Больше этого числа одновременных передач клиент новые не принимает.
    const val MAX_ACTIVE_TRANSFERS = 4

    // Файл больше этого размера отвергается по заявленному total_size.
    const val MAX_FILE_BYTES = 64L * 1024L * 1024L

    // Во сколько раз ужесточаются пределы под давлением на память.
    private const val PRESSURE_FILE_DIVISOR = 8L

    // Давление на память от системы (ComponentCallbacks2.onTrimMemory): под ним
    // клиент берёт одну передачу и файл кратно меньше — гейт Ф6 «выживание под
    // давлением ОС». Флаг пишется из платформенного колбэка и читается корутинами
    // на других диспетчерах, поэтому видимость обязана быть гарантирована (Fz74:
    // без волатильности пределы могут не ужесточиться).
    @kotlin.concurrent.Volatile
    var memoryPressure: Boolean = false

    // Действующий предел одновременных передач с учётом давления.
    fun effectiveMaxActive(): Int = if (memoryPressure) 1 else MAX_ACTIVE_TRANSFERS

    // Действующий предел размера файла с учётом давления.
    fun effectiveMaxFileBytes(): Long =
        if (memoryPressure) MAX_FILE_BYTES / PRESSURE_FILE_DIVISOR else MAX_FILE_BYTES

    // Причина отказа по политике либо null — принимать можно.
    fun rejection(
        activeCount: Int,
        totalSizeBytes: Long,
        maxActive: Int = effectiveMaxActive(),
        maxFileBytes: Long = effectiveMaxFileBytes()
    ): MediaRejection? = when {
        totalSizeBytes > maxFileBytes -> MediaRejection.FILE_TOO_LARGE
        activeCount >= maxActive -> MediaRejection.TOO_MANY_ACTIVE
        else -> null
    }

    // Текст причины для UI и лога: составлен из варианта перечисления.
    fun rejectionReason(
        activeCount: Int,
        totalSizeBytes: Long,
        maxActive: Int = effectiveMaxActive(),
        maxFileBytes: Long = effectiveMaxFileBytes()
    ): String? = when (rejection(activeCount, totalSizeBytes, maxActive, maxFileBytes)) {
        MediaRejection.FILE_TOO_LARGE ->
            "файл больше предела (" + maxFileBytes / 1024 / 1024 + " МБ)"
        MediaRejection.TOO_MANY_ACTIVE ->
            "слишком много одновременных передач (" + activeCount + "/" + maxActive + ")"
        null -> null
    }

    // Передачи, которые клиент держит активными: принятые и unfinished.
    fun activeOf(records: List<MediaTransferRecord>): List<MediaTransferRecord> =
        records.filter { it.status == MediaStatus.PENDING || it.status == MediaStatus.RECEIVING }
}