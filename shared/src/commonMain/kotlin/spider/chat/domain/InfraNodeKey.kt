package spider.chat.domain

import kotlin.io.encoding.Base64

// Ключ инфра-узла из multiaddr и сверка с заявленным pubkey подписанного списка
// узлов (F-z100 аудита): общая точка домена на оба клиента вместо двух копий
// base58/multihash в clients/android и clients/desktop.
object InfraNodeKey {

    // Префикс identity-multihash ed25519-публичного ключа в PeerId (12D3KooW...),
    // зеркало transport.rs ядра: без него байты PeerId не приводятся к 32-байтному
    // авторскому ключу.
    private val ED25519_MH_PREFIX = byteArrayOf(0x00, 0x24, 0x08, 0x01, 0x12, 0x20)

    // Длина полного multihash PeerId: префикс (6 байт) + 32 байта ключа.
    private const val PEER_ID_BYTES = 38

    // Алфавит base58 (Bitcoin): без 0, I, O, l.
    private const val BASE58_ALPHABET =
        "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    // Ключ узла из multiaddr /ip4/host/tcp/port/p2p/<PeerId>: 32 байта ed25519
    // после multihash-префикса, hex как в событиях ядра; null — адрес без peer ID,
    // с чужим форматом multihash или не-base58 строкой.
    fun peerKeyHexFromAddr(addr: String): String? {
        val peerId = addr.substringAfterLast("/p2p/", "")
            .takeIf { it.isNotEmpty() && !it.contains('/') } ?: return null
        val bytes = base58Decode(peerId) ?: return null
        return peerKeyHexFromBytes(bytes)
    }

    // Ключ узла из сырых байтов PeerId (события ядра и векторы дают байты, не адрес):
    // 32 байта ed25519 после префикса identity-multihash; null — длина не 38 или
    // префикс чужой.
    fun peerKeyHexFromBytes(peerIdBytes: ByteArray): String? {
        if (peerIdBytes.size != PEER_ID_BYTES) return null
        for (i in ED25519_MH_PREFIX.indices) {
            if (peerIdBytes[i] != ED25519_MH_PREFIX[i]) return null
        }
        return RoomOpsCodec.bytesToHex(peerIdBytes.copyOfRange(ED25519_MH_PREFIX.size, peerIdBytes.size))
    }

    // Сверка заявленного pubkey манифеста с ключом из peer ID адреса (F-z100):
    // действительная подпись документа не должна иметь возможности направить
    // peer ID на произвольный адрес незамеченным. Пустой или непарсящийся pubkey,
    // а также адрес без корректного peer ID — несовпадение.
    fun declaredPubkeyMatchesAddr(pubkeyBase64: String, addr: String): Boolean {
        val expected = peerKeyHexFromAddr(addr) ?: return false
        if (pubkeyBase64.isBlank()) return false
        val declared = try {
            Base64.decode(pubkeyBase64)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return RoomOpsCodec.bytesToHex(declared).equals(expected, ignoreCase = true)
    }

    // Base58 без платформенных зависимостей: общий код домена не тянет java.math (C5).
    private fun base58Decode(text: String): ByteArray? {
        if (text.isEmpty()) return null
        // Оценка размера результата: log(58)/log(256) ≈ 0.7325 байта на символ.
        val bytes = ByteArray((text.length * 733 / 1000) + 1)
        for (char in text) {
            val digit = BASE58_ALPHABET.indexOf(char)
            if (digit < 0) return null
            var carry = digit
            var i = bytes.size - 1
            while (i >= 0) {
                carry += 58 * (bytes[i].toInt() and 0xFF)
                bytes[i] = (carry and 0xFF).toByte()
                carry /= 256
                i--
            }
            if (carry != 0) return null // значение не влезло в оценку — мусор длины
        }
        var start = 0
        while (start < bytes.size && bytes[start].toInt() == 0) start++
        // Ведущие '1' в base58 — нулевые байты значения.
        val leadingZeros = text.takeWhile { it == '1' }.length
        return ByteArray(leadingZeros) + bytes.copyOfRange(start, bytes.size)
    }
}