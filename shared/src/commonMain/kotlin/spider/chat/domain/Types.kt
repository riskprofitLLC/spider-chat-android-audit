package spider.chat.domain

// Доменный результат операции: успех со значением или ошибка C7.
// Аналог kotlin.Result, но с CoreError вместо Throwable.
sealed interface DomainResult<out T> {
    data class Success<T>(val value: T) : DomainResult<T>
    data class Error(val error: CoreError) : DomainResult<Nothing>
}
