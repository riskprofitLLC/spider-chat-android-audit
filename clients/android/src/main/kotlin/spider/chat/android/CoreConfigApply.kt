package spider.chat.android

// Применение конфига ядра — побочный эффект старта активности, а не часть UI:
// он обязан выполняться всегда, независимо от состояния гейтов экрана (диагноз A7 —
// ранний выход по PIN-гейту гасил переприменение конфига, и ядро оставалось на
// дефолтном эмуляторном адресе). Здесь только чистые правила и строки лога, их
// гоняют хост-тесты зоны без устройства.

// Строка лога применения конфига: адреса, с которых ядро ищет пиров.
internal fun bootstrapAddrsLogLine(addrs: List<String>): String =
    "bootstrap_addrs=" + addrs.joinToString(",")

// Строка лога результата применения конфига: всегда непустая, чтобы «применилось
// молча» нельзя было спутать с «не применялось».
internal fun coreStartLogLine(resultLabel: String): String =
    "coreStart result=$resultLabel"

// Решение о конфиге ядра на момент разблокировки PIN: применённый на старте адрес
// совпал с текущим — повторное применение не нужно; ушёл за время гейта — догоняем.
internal sealed interface UnlockCoreConfigAction {
    data object AlreadyApplied : UnlockCoreConfigAction
    data class Reapply(val fromAddrs: List<String>, val toAddrs: List<String>) : UnlockCoreConfigAction
}

internal fun unlockCoreConfigAction(
    startupAddrs: List<String>,
    currentAddrs: List<String>
): UnlockCoreConfigAction =
    if (infraConfigChanged(startupAddrs, currentAddrs)) {
        UnlockCoreConfigAction.Reapply(startupAddrs, currentAddrs)
    } else {
        UnlockCoreConfigAction.AlreadyApplied
    }