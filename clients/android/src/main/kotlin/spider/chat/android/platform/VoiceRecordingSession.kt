package spider.chat.android.platform

// Прерывание записи голосового сообщения (Ф6/F5 робастность): входящий звонок,
// выключение экрана, нехватка места, отзыв разрешения микрофона на середине записи.
enum class RecordingInterruption {
    INCOMING_CALL,
    SCREEN_OFF,
    LOW_STORAGE,
    PERMISSION_REVOKED
}

// Исход записи после прерывания: либо завершение (в т.ч. частичное — байты уже есть),
// либо чистый отказ с причиной, которую UI показывает пользователю.
sealed interface RecordingOutcome {
    data class Completed(val durationMs: Long, val sizeBytes: Long, val partial: Boolean) : RecordingOutcome
    data class Failed(val reason: String) : RecordingOutcome
}

// Чистое решение «завершить или отказать» по прерыванию и состоянию записи:
// LOW_STORAGE — всегда чистый отказ (файл мог быть записан не до конца, сохранять
// его нельзя); остальные прерывания завершают запись, если уже есть байты и она
// длиннее минимума, иначе — чистый отказ с причиной для UI.
fun decideRecordingOutcome(
    interruption: RecordingInterruption,
    elapsedMs: Long,
    hasBytes: Boolean
): RecordingOutcome {
    if (interruption == RecordingInterruption.LOW_STORAGE) {
        return RecordingOutcome.Failed("не хватает места для записи")
    }
    if (hasBytes && elapsedMs >= MIN_USABLE_RECORDING_MS) {
        return RecordingOutcome.Completed(
            durationMs = elapsedMs,
            sizeBytes = 0L, // размер подставит recorder по фактическому файлу
            partial = true
        )
    }
    return RecordingOutcome.Failed(reasonLabel(interruption))
}

// Причина отказа для UI по виду прерывания.
fun reasonLabel(interruption: RecordingInterruption): String = when (interruption) {
    RecordingInterruption.INCOMING_CALL -> "запись прервана входящим звонком"
    RecordingInterruption.SCREEN_OFF -> "запись прервана выключением экрана"
    RecordingInterruption.LOW_STORAGE -> "не хватает места для записи"
    RecordingInterruption.PERMISSION_REVOKED -> "разрешение на микрофон отозвано"
}

// Минимальная длительность, при которой частичная запись считается годной.
const val MIN_USABLE_RECORDING_MS = 500L
