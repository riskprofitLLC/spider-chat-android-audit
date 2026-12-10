package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

// Хранилище seed-фразы (C2): шифрование, отказы и очистка проверяются на JVM —
// ключ подменяется обычным AES вместо AndroidKeystore, хранилище — картой в памяти.
class SeedVaultTest {

    private class MapStore : KeyValueStore {
        val values = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }

        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private fun aesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun vault(store: KeyValueStore, key: SecretKey) =
        SeedVault(store) { key }

    // Round-trip: сохранённая фраза читается обратно расшифрованной.
    @Test
    fun savedPhraseLoadsBack() {
        val store = MapStore()
        val key = aesKey()
        assertTrue(vault(store, key).save("alpha bravo charlie"))
        assertEquals("alpha bravo charlie", vault(store, key).load())
    }

    // В хранилище остаётся только шифртекст с IV — самой фразы в открытом виде нет.
    @Test
    fun phraseNotStoredInPlainText() {
        val store = MapStore()
        vault(store, aesKey()).save("alpha bravo charlie")
        assertFalse(store.values.toString().contains("alpha"))
        assertTrue(store.values.keys.containsAll(listOf("ciphertext", "iv")))
    }

    // Смена ключа keystore делает старую запись нечитаемой, а не чужой фразой.
    @Test
    fun loadAfterKeyChangeReturnsNull() {
        val store = MapStore()
        vault(store, aesKey()).save("alpha bravo charlie")
        assertNull(vault(store, aesKey()).load())
    }

    // Подменённый шифртекст отвергается (GCM-тег не сходится).
    @Test
    fun tamperedCiphertextReturnsNull() {
        val store = MapStore()
        val key = aesKey()
        vault(store, key).save("alpha bravo charlie")
        store.values["ciphertext"] = store.values["ciphertext"]!!.reversed()
        assertNull(vault(store, key).load())
    }

    // Пустое хранилище и очистка дают null — личности для восстановления нет.
    @Test
    fun emptyAndClearedStorageReturnNull() {
        val store = MapStore()
        val key = aesKey()
        assertNull(vault(store, key).load())
        vault(store, key).save("alpha bravo charlie")
        vault(store, key).clear()
        assertNull(vault(store, key).load())
    }

    // hasStoredPhrase отличает «фразы нет» от «фраза есть, но не читается»:
    // второе при молчаливом CreateNew сменило бы авторский ключ пользователя.
    @Test
    fun storedPhraseFlagDistinguishesMissingFromUnreadable() {
        val store = MapStore()
        val key = aesKey()
        assertFalse(vault(store, key).hasStoredPhrase(), "пустое хранилище")

        assertTrue(vault(store, key).save("alpha bravo charlie"))
        assertTrue(vault(store, key).hasStoredPhrase())

        // Тем же хранилищем, но другим ключом: фраза есть, читать её нечем.
        val otherKey = aesKey()
        assertNull(vault(store, otherKey).load())
        assertTrue(vault(store, otherKey).hasStoredPhrase(), "шифртекст на месте")

        vault(store, otherKey).clear()
        assertFalse(vault(store, otherKey).hasStoredPhrase())
    }
}
