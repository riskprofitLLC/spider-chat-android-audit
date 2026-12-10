package spider.chat.domain

// Политика затирания хранилища (C6): после maxFailedPinAttempts неудачных
// вводов PIN секреты хранилища затираются — идентичности (включая
// seed-фразы), устройства и контакты.
// Счётчик неудачных попыток ведёт сама политика. Верификатор PIN — на стороне
// крипты (задача А2 по аудиту), домен только считает попытки и решает о затирании.
class StorageWipePolicy(
    private val storage: StorageRepository,
    private val maxFailedPinAttempts: Int = DEFAULT_MAX_ATTEMPTS
) {

    val failedPinAttempts: Int
        get() = failedPinAttemptsValue

    private var failedPinAttemptsValue = 0

    // Регистрирует неудачный ввод PIN. При достижении порога затирает секреты
    // через хранилище и сбрасывает счётчик; иначе возвращает число оставшихся попыток.
    fun onFailedPinAttempt(): PinAttemptResult {
        failedPinAttemptsValue++
        return if (failedPinAttemptsValue >= maxFailedPinAttempts) {
            val attempts = failedPinAttemptsValue
            failedPinAttemptsValue = 0
            storage.wipeSecrets()
            PinAttemptResult.Wiped(attempts)
        } else {
            PinAttemptResult.NotWiped(maxFailedPinAttempts - failedPinAttempts)
        }
    }

    // Успешный ввод PIN сбрасывает счётчик неудачных попыток.
    fun onSuccessfulPinAttempt() {
        failedPinAttemptsValue = 0
    }

    sealed interface PinAttemptResult {
        data class NotWiped(val remaining: Int) : PinAttemptResult
        data class Wiped(val attempts: Int) : PinAttemptResult
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 5
    }
}
