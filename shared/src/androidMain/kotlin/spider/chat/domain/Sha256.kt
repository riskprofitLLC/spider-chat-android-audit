package spider.chat.domain

import java.security.MessageDigest
import java.security.SecureRandom

// SHA-256 через java.security (JDK и Android дают один и тот же алгоритм).
internal actual fun sha256Bytes(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

// Случайность для генерации seed-фразы: SecureRandom платформы.
internal actual fun secureRandomBytes(count: Int): ByteArray =
    ByteArray(count).also { SecureRandom().nextBytes(it) }
