package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

// CoreIdentity — обёртка над uniffi identity_create. Вызов обязан падать мягко
// (null), иначе старт клиента уронил бы UnsatisfiedLinkError вместо работы с
// демо-автором (F-07). В среде с собранной libspider_core.so ядро создаёт
// личность и отдаёт ключ — оба исхода допустимы, падать процесс не должен.
class CoreIdentityTest {

    @Test
    fun createNeverThrowsAndReturnsKeyOrNull() {
        val key = try {
            CoreIdentity.create()
        } catch (e: Throwable) {
            error("CoreIdentity.create уронил процесс вместо мягкого отказа: $e")
        }
        if (key != null) {
            assertEquals(32, key.size)
        } else {
            assertNull(key)
        }
    }

    // hex-представление ключа личности — формат логов и поля author_key.
    @Test
    fun hexFormatsKeyLowercase() {
        val key = ByteArray(4) { 0xAB.toByte() }
        assertEquals("abababab", CoreIdentity.hex(key))
    }
}