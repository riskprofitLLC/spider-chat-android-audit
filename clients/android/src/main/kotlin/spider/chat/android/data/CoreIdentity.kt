package spider.chat.android.data

import uniffi.spider_core.IdentityHandle
import uniffi.spider_core.identityCreate
import uniffi.spider_core.identityRestore

// Идентичность Android-клиента в ядре (C2). Публичный ключ primary-устройства —
// именно его ядро проставляет авторским ключом исходящего конверта
// (sign_envelope_bytes перезаписывает авторский ключ своим), поэтому клиент
// обязан узнать его из API ядра, а не держать своего демо-автора (F-07 аудита).
// Вызывать ДО core_start: ядро берёт keypair из созданной личности, иначе
// эфемерный ключ, и клиент не знает своего автора.
object CoreIdentity {

    // Создать личность в ядре и вернуть публичный ключ primary-устройства.
    // null — ядро отвергло создание либо нативная библиотека недоступна.
    fun create(): ByteArray? = try {
        val handle: IdentityHandle = identityCreate(null)
        handle.keyBytes32Pubkey
    } catch (e: LinkageError) {
        null
    } catch (e: Exception) {
        null
    }

    // Восстановить личность по seed-фразе (C2). Фраза должна быть валидной
     // (Mnemonic.violation == null) — иначе ядро отвергнет restore.
     fun restore(seedWords: List<String>): ByteArray? = try {
         val handle: IdentityHandle = identityRestore(seedWords)
         handle.keyBytes32Pubkey
     } catch (e: LinkageError) {
         null
     } catch (e: Exception) {
         null
     }

     // hex через общий кодекк, а не своей копией формата.
     fun hex(key: ByteArray): String = spider.chat.domain.RoomOpsCodec.bytesToHex(key)
}