package spider.chat.android.service

// Причина падения старта ядра для пользователя (F15 аудита клиентов): исключение
// из foreground-сервиса уходило только в logcat, а постоянное уведомление
// продолжало утверждать «сервис жив». Теперь причина называется в уведомлении и
// в состоянии приложения — молчаливой деградации нет.
fun coreStartFailureNotice(error: Throwable): String {
    val reason = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    return coreStartFailureNoticeText(reason)
}

fun coreStartFailureNoticeText(reason: String): String =
    "Ядро swarm не запущено: $reason"
