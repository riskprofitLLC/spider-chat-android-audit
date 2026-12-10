package spider.chat.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Seed-фраза личности (C2) под шифром AndroidKeystore: ключ AES живёт в keystore
// устройства, в SharedPreferences остаётся только ciphertext с IV. Без хранилища
// фраза существовала лишь в памяти процесса и терялась при перезапуске — личность
// не восстанавливалась, а авторский ключ менялся каждый запуск.
// Хранилище и источник ключа — узкие швы (KeyValueStore / keyProvider): на устройстве
// это prefs и AndroidKeyStore, в хостовых тестах — карта в памяти и обычный AES-ключ
// JVM, поэтому шифрование и отказы проверяются без железа.
class SeedVault(
    private val store: KeyValueStore,
    private val keyProvider: () -> SecretKey = { androidKeystoreSeedPhraseKey() }
) {

    constructor(context: Context) : this(
        PrefsKeyValueStore(
            context.applicationContext.getSharedPreferences("seed_vault", Context.MODE_PRIVATE)
        )
    )

    // true — фраза зашифрована и сохранена; false — keystore отверг операцию.
    fun save(phrase: String): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
            .apply { init(Cipher.ENCRYPT_MODE, keyProvider()) }
        val sealed = cipher.doFinal(phrase.toByteArray(Charsets.UTF_8))
        store.putString(KEY_CIPHERTEXT, b64(sealed))
        store.putString(KEY_IV, b64(cipher.iv))
        true
    } catch (e: Exception) {
        false
    }

    // Фраза или null: хранилище пустое либо расшифровка не удалась (сменился ключ).
    fun load(): String? {
        val cipherText = store.getString(KEY_CIPHERTEXT) ?: return null
        val iv = store.getString(KEY_IV) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_BITS, unb64(iv)))
            }
            String(cipher.doFinal(unb64(cipherText)), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    // В хранилище есть сохранённая фраза (шифртекст): отличает «фразы нет» от
    // «фраза есть, но не расшифровывается» (сменился ключ keystore) — второе
    // молча создало бы новую личность и меняло авторский ключ пользователя.
    fun hasStoredPhrase(): Boolean = store.getString(KEY_CIPHERTEXT) != null

    fun clear() {
        store.remove(KEY_CIPHERTEXT)
        store.remove(KEY_IV)
    }

}

// Ключ seed-фразы в AndroidKeystore устройства (путь по умолчанию на устройстве).
internal fun androidKeystoreSeedPhraseKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
    return generator.generateKey()
}

private fun b64(bytes: ByteArray): String =
    Base64.getEncoder().encodeToString(bytes)

private fun unb64(text: String): ByteArray =
    Base64.getDecoder().decode(text)

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val KEY_ALIAS = "spider-chat/seed-phrase"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val TAG_BITS = 128
private const val KEY_CIPHERTEXT = "ciphertext"
private const val KEY_IV = "iv"