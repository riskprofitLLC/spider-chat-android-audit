package spider.chat.android.ui

import spider.chat.domain.RoomOpsCodec
import java.security.MessageDigest

// Политика отправки медиа-ссылки (F5 аудита клиентов): конверт MEDIA_REF уходит
// только с настоящим SHA-256 содержимого. Кодек домена молча подставляет 32
// нулевых байта вместо отсутствующего хеша, поэтому получатель никогда не соберёт
// файл, а отправитель считает сообщение отправленным — контракт вызывающего
// нарушен. Здесь отказ даётся ДО кодирования, с причиной для пользователя.
object MediaRefSendPolicy {

    // Длина hex-строки SHA-256 (32 байта).
    const val HASH_HEX_LENGTH = 64

    // Причина отказа или null, если ссылку можно кодировать.
    // Пустой файл чанков не даёт — сверять нечего, хеш не нужен; любой непустой
    // файл обязан нести посчитанный хеш своего содержимого.
    fun hashRefusal(finalHashHex: String?, totalSizeBytes: Long): String? {
        if (finalHashHex == null) {
            return if (totalSizeBytes > 0L) {
                "содержимое недоступно: хеш файла не посчитан"
            } else {
                null
            }
        }
        if (finalHashHex.length != HASH_HEX_LENGTH ||
            !finalHashHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
            }) {
            return "хеш файла неверного формата: ожидается $HASH_HEX_LENGTH hex-символов"
        }
        return null
    }

    // Причина отказа по уже сохранённому файлу записи: пикер мог отозвать доступ
    // или кэш вычистился между сохранением и отправкой.
    fun unreadableFileRefusal(path: String): String =
        "файл записи недоступен для чтения: $path"

    // SHA-256 байтов, которые реально уходят чанками: хеш считается от
    // отправляемого содержимого, поэтому получатель всегда может свести файл.
    fun sha256Hex(data: ByteArray): String =
        RoomOpsCodec.bytesToHex(MessageDigest.getInstance("SHA-256").digest(data))

    // Сверка заявленного хеша с фактическим: расхождение — отказ, иначе в конверт
    // уйдёт заведомо несовпадающий хеш и файл не соберётся у получателя.
    fun mismatchRefusal(declaredHashHex: String?, actualHashHex: String): String? {
        if (declaredHashHex == null) return null
        if (!declaredHashHex.equals(actualHashHex, ignoreCase = true)) {
            return "хеш содержимого не совпадает с переданным ($declaredHashHex)"
        }
        return null
    }
}