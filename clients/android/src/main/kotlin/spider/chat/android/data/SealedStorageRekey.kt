package spider.chat.android.data

import spider.chat.domain.CoreGateway
import spider.chat.domain.DomainResult
import spider.chat.domain.StorageKdfParams
import spider.chat.domain.StorageSchema
import spider.chat.domain.StorageKeyHandleRecord
import spider.chat.domain.readFileBytes
import spider.chat.domain.writeFileAtomic
import java.security.SecureRandom

// Rekey запечатанного файла хранилища (смена PIN) ТОЛЬКО публичными примитивами
// CoreGateway.storage* + открытыми константами формата заголовка StorageSchema —
// без правок shared (запрос на shared-интерфейс `StorageRepository.changePin`
// зафиксирован в DECISIONS; пока его нет, rekey живёт здесь).
//
// Протокол: файл запечатан старым ключом -> derive(old pin, salt из заголовка) ->
// verifyPin по верификатору заголовка -> open_blob -> образ; далее новый salt,
// новый ключ от new pin, новый верификатор, seal_blob(образ) -> новый заголовок +
// блоб записываются атомарно. Старый PIN после rekey невалиден (новый верификатор).
object SealedStorageRekey {

    private val random = SecureRandom()

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun putLe32(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 4) b[off + i] = ((v shr (i * 8)) and 0xFF).toByte()
    }

    private fun buildHeader(
        salt: ByteArray,
        params: StorageKdfParams,
        verifier: ByteArray
    ): ByteArray {
        val h = ByteArray(StorageSchema.SEALED_HEADER_SIZE)
        StorageSchema.SEALED_MAGIC.toByteArray().copyInto(h, 0)
        h[StorageSchema.SEALED_MAGIC.length] = StorageSchema.STORAGE_BLOB_VERSION
        salt.copyInto(h, StorageSchema.SEALED_SALT_OFFSET)
        putLe32(h, StorageSchema.SEALED_M_OFFSET, params.mCostKib.toLong())
        putLe32(h, StorageSchema.SEALED_M_OFFSET + 4, params.tCost.toLong())
        putLe32(h, StorageSchema.SEALED_M_OFFSET + 8, params.pCost.toLong())
        verifier.copyInto(h, StorageSchema.SEALED_VERIFIER_OFFSET)
        return h // payload_len не нужен: payload идёт до конца файла
    }

    private fun deriveKey(
        gateway: CoreGateway,
        pin: String,
        salt: ByteArray,
        params: StorageKdfParams
    ): StorageKeyHandleRecord? =
        when (val r = gateway.storageDeriveKey(
            pin.toByteArray(), salt, params.mCostKib, params.tCost, params.pCost
        )) {
            is DomainResult.Success -> r.value
            is DomainResult.Error -> null
        }

    // true — файл перезапечатан новым PIN; false — старый PIN неверен либо файл не запечатан.
    // Вызывать только на запертом хранилище (после lock()): образ на диске консистентен.
    fun rekey(sealedPath: String, gateway: CoreGateway, oldPin: String, newPin: String): Boolean {
        val bytes = readFileBytes(sealedPath) ?: return false
        if (bytes.size < StorageSchema.SEALED_HEADER_SIZE) return false
        if (bytes.copyOfRange(0, StorageSchema.SEALED_MAGIC.length).decodeToString() !=
            StorageSchema.SEALED_MAGIC
        ) return false
        val header = bytes.copyOfRange(0, StorageSchema.SEALED_HEADER_SIZE)
        val salt = header.copyOfRange(
            StorageSchema.SEALED_SALT_OFFSET, StorageSchema.SEALED_M_OFFSET
        )
        val params = StorageKdfParams(
            le32(header, StorageSchema.SEALED_M_OFFSET).toUInt(),
            le32(header, StorageSchema.SEALED_M_OFFSET + 4).toUInt(),
            le32(header, StorageSchema.SEALED_M_OFFSET + 8).toUInt()
        )
        val verifier = header.copyOfRange(
            StorageSchema.SEALED_VERIFIER_OFFSET,
            StorageSchema.SEALED_VERIFIER_OFFSET + 32
        )
        val oldKey = deriveKey(gateway, oldPin, salt, params) ?: return false
        if (!gateway.storageVerifyPin(oldKey, verifier)) return false
        val blob = bytes.copyOfRange(StorageSchema.SEALED_HEADER_SIZE, bytes.size)
        val image = when (val r = gateway.storageOpenBlob(
            oldKey, blob, StorageSchema.STORAGE_SEAL_AAD
        )) {
            is DomainResult.Success -> r.value
            is DomainResult.Error -> return false
        }
        val newSalt = ByteArray(16).also { random.nextBytes(it) }
        val newKey = deriveKey(gateway, newPin, newSalt, params) ?: return false
        val newVerifier = gateway.storagePinVerifier(newKey)
        val newBlob = when (val r = gateway.storageSealBlob(
            newKey, image, StorageSchema.STORAGE_SEAL_AAD
        )) {
            is DomainResult.Success -> r.value
            is DomainResult.Error -> return false
        }
        writeFileAtomic(
            sealedPath,
            buildHeader(newSalt, params, newVerifier) + newBlob
        )
        return true
    }
}
