package spider.chat.ui

import java.io.File

// Состояние передачи файла в скелете экрана файлов.
enum class TransferState { IN_PROGRESS, DONE }

// Передача файла: имя, размер и сколько байт «уже ушло».
data class FileTransfer(
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val sentBytes: Long,
    val state: TransferState
) {
    // Доля отправленного 0f..1f; пустой файл считаем переданным целиком.
    val progress: Float
        get() = if (sizeBytes <= 0L) 1f else sentBytes.toFloat() / sizeBytes.toFloat()

    // Процент отправленного 0..100.
    val percent: Int
        get() = (progress * 100).toInt()
}

// Передача из выбранного файла; содержимое пока не читаем — только метаданные.
fun transferFromFile(id: Long, file: File): FileTransfer =
    FileTransfer(
        id = id,
        name = file.name,
        sizeBytes = file.length(),
        sentBytes = 0L,
        state = TransferState.IN_PROGRESS
    )

// Размер в человекочитаемом виде без платформенного форматирования.
fun formatBytes(bytes: Long): String =
    when {
        bytes < 1024 -> "$bytes Б"
        bytes < 1024 * 1024 -> "${bytes / 1024} КБ"
        bytes < 1024L * 1024 * 1024 -> "${bytes / (1024 * 1024)} МБ"
        else -> "${bytes / (1024L * 1024 * 1024)} ГБ"
    }

// Результат выбора через нативный пикер: имя и размер файла.
data class PickedFile(val name: String, val sizeBytes: Long)

// Шаг заглушки прогресса: любая передача доходит до конца за STEP_COUNT шагов,
// чтобы экран был смотрибельным до подключения медиа-слоя.
private const val STEP_COUNT = 20

fun nextStep(transfer: FileTransfer): FileTransfer {
    if (transfer.state != TransferState.IN_PROGRESS) return transfer
    if (transfer.sizeBytes <= 0L) {
        return transfer.copy(sentBytes = 0L, state = TransferState.DONE)
    }
    val step = maxOf(1L, transfer.sizeBytes / STEP_COUNT)
    val next = transfer.sentBytes + step
    return if (next >= transfer.sizeBytes) {
        transfer.copy(sentBytes = transfer.sizeBytes, state = TransferState.DONE)
    } else {
        transfer.copy(sentBytes = next)
    }
}
