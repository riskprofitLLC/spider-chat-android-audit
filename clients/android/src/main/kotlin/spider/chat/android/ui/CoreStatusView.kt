package spider.chat.android.ui

// Статус ядра на домашнем экране (F10 аудита клиентов): отказ ядра показывался
// обычным текстом второстепенным цветом и не отличался от информационной строки.
// Состояние стало типизированным: FAILED несёт причину и рисуется ошибко-тоном
// (роль error + значок «!»), RUNNING/IDLE — приглушённо.
enum class CoreStatusKind { IDLE, RUNNING, FAILED }

data class CoreStatusView(
    val kind: CoreStatusKind,
    val reason: String = ""
) {
    val isError: Boolean get() = kind == CoreStatusKind.FAILED

    // Строка для статусной линии: у ошибки причина обязательна, иначе тон врёт.
    val text: String
        get() = when (kind) {
            CoreStatusKind.IDLE -> "ядро не запущено"
            CoreStatusKind.RUNNING -> "ядро запущено"
            CoreStatusKind.FAILED ->
                if (reason.isBlank()) "ядро: отказ без причины" else "ядро: $reason"
        }
}

fun coreStatusRunning(): CoreStatusView = CoreStatusView(CoreStatusKind.RUNNING)

fun coreStatusIdle(): CoreStatusView = CoreStatusView(CoreStatusKind.IDLE)

// Отказ ядра из DomainResult/исключения: причина доходит до пользователя целиком.
fun coreStatusFailed(reason: String): CoreStatusView =
    CoreStatusView(CoreStatusKind.FAILED, reason)