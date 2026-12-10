package spider.chat.android.data

import spider.chat.domain.CoreGateway
import spider.chat.domain.StorageRepository
import spider.chat.domain.StorageUnlock
import spider.chat.domain.StorageWipePolicy
import spider.chat.domain.fileExists

// Контроллер PIN-экрана (C6.3 option C, UX решением владельца): создание PIN на
// первом запуске, разблокировка, смена PIN, «зabyt PIN» -> wipe с честным
// предупреждением о потере данных. Вся логика — чистые переходы состояния,
// покрывается хост-тестами без устройства; UI (ui/PinScreen) только отображает.
class PinController(
    private val storage: StorageRepository,
    private val gateway: CoreGateway,
    private val sealedPath: String,
    maxFailedPinAttempts: Int = StorageWipePolicy.DEFAULT_MAX_ATTEMPTS
) {
    sealed interface PinState {
        // Профиля ещё нет (файла запечатанного хранилища нет) — первый запуск, PIN создаётся.
        object NeedsCreation : PinState
        // Хранилище заперто, ждём верный PIN; remaining — сколько неверных попыток до wipe.
        data class NeedsUnlock(val remaining: Int) : PinState
        object Unlocked : PinState
        // Wipe уже случился (5 неверных PIN или «зabyt PIN»): данные стёрты, дальше — создание нового PIN.
        object Wiped : PinState
    }

    sealed interface PinResult {
        object Created : PinResult
        object Unlocked : PinResult
        data class WrongPin(val remaining: Int) : PinResult
        object Wiped : PinResult
        data class PinTooShort(val minLength: Int) : PinResult
        object PinsDoNotMatch : PinResult
        object RekeyFailed : PinResult
    }

    private val wipePolicy = StorageWipePolicy(storage, maxFailedPinAttempts)

    val maxFailedPinAttempts: Int = maxFailedPinAttempts

    // Само хранилище — для UI/тестов после разблокировки (запись демо-данных и т.п.).
    val repository: StorageRepository get() = storage

    val state: PinState
        get() = when {
            !fileExists(sealedPath) -> PinState.NeedsCreation
            storage.locked -> PinState.NeedsUnlock(wipePolicy.failedPinAttempts.let {
                maxFailedPinAttempts - it
            })
            else -> PinState.Unlocked
        }

    // Создание PIN на первом запуске: хранилище в режиме Missing, unlock создаёт
    // новое запечатанное хранилище и сразу открывает его.
    fun createPin(pin: String, confirm: String): PinResult {
        if (!pinValid(pin)) return PinResult.PinTooShort(MIN_PIN_LENGTH)
        if (pin != confirm) return PinResult.PinsDoNotMatch
        if (fileExists(sealedPath)) return PinResult.RekeyFailed
        return when (storage.unlock(pin)) {
            StorageUnlock.Unlocked -> {
                wipePolicy.onSuccessfulPinAttempt()
                PinResult.Created
            }
            else -> PinResult.RekeyFailed
        }
    }

    // Если запечатанный файл есть, а in-memory режим остался Missing (сессия первого
    // запуска: create -> lock до конца процесса), open() перечитывает заголовок и
    // переводит хранилище в режим Sealed — иначе unlock создал бы новое пустое хранилище
    // по любому PIN. open() при разблокированном хранилище — no-op.
    private fun refreshModeFromDisk() {
        if (fileExists(sealedPath)) storage.open()
    }

    // Разблокировка существующего хранилища. Неверный PIN считает StorageWipePolicy;
    // на пороге — wipeSecrets (потеря данных, честно surfaced в UI состоянием Wiped).
    fun unlock(pin: String): PinResult {
        if (!pinValid(pin)) return PinResult.PinTooShort(MIN_PIN_LENGTH)
        refreshModeFromDisk()
        return when (storage.unlock(pin)) {
            StorageUnlock.Unlocked -> {
                wipePolicy.onSuccessfulPinAttempt()
                PinResult.Unlocked
            }
            StorageUnlock.WrongPin -> {
                when (val r = wipePolicy.onFailedPinAttempt()) {
                    is StorageWipePolicy.PinAttemptResult.Wiped -> PinResult.Wiped
                    is StorageWipePolicy.PinAttemptResult.NotWiped ->
                        PinResult.WrongPin(r.remaining)
                }
            }
            StorageUnlock.Unsupported -> PinResult.RekeyFailed
        }
    }

    // Смена PIN: сначала lock() (образ перезапечатывается старым ключом и затирается
    // plain-temp), затем rekey файла новым PIN, затем повторный open+unlock —
    // in-memory состояние репозитория перечитывает новый заголовок.
    fun changePin(oldPin: String, newPin: String, confirm: String): PinResult {
        if (!pinValid(newPin)) return PinResult.PinTooShort(MIN_PIN_LENGTH)
        if (newPin != confirm) return PinResult.PinsDoNotMatch
        if (storage.locked) {
            refreshModeFromDisk()
            if (storage.unlock(oldPin) != StorageUnlock.Unlocked) return PinResult.WrongPin(0)
        }
        storage.lock()
        if (!SealedStorageRekey.rekey(sealedPath, gateway, oldPin, newPin)) {
            // Не должно случаться после успешного unlock старым PIN; если случилось —
            // хранилище осталось запертым старым ключом, unlock(oldPin) восстановит доступ.
            storage.open()
            return PinResult.RekeyFailed
        }
        storage.open()
        return when (storage.unlock(newPin)) {
            StorageUnlock.Unlocked -> {
                wipePolicy.onSuccessfulPinAttempt()
                PinResult.Unlocked
            }
            else -> PinResult.RekeyFailed
        }
    }

    // «Зabyt PIN»: немедленный wipe с потерей данных — решено владельцем (duress).
    // После wipeSecrets следующий unlock создаст новое пустое хранилище (режим Missing).
    fun forgotPinWipe(): PinResult {
        storage.wipeSecrets()
        wipePolicy.onSuccessfulPinAttempt() // wipe сам погасил счётчик неудачных попыток
        return PinResult.Wiped
    }

    companion object {
        const val MIN_PIN_LENGTH = 4

        // PIN — только цифры, не короче MIN_PIN_LENGTH (UX решением владельца).
        fun pinValid(pin: String): Boolean =
            pin.length >= MIN_PIN_LENGTH && pin.all { it in '0'..'9' }
    }
}
