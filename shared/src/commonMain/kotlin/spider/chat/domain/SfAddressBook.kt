package spider.chat.domain

// Адресация SF-блобов (B1, code-review step5 2026-11-28): поля recipient_key/sender_key
// заголовка блоба v2 — X25519 публичные ключи устройств, а НЕ ed25519 авторские ключи
// конвертов (C1/C2). Ed25519-байты в recipient_key ядро отклоняет громко
// (CryptoIdentityMismatch), поэтому домен НИКОГДА не подставляет авторский ключ
// в seal: есть только честный реестр «авторский ключ -> X25519-адрес».
//
// Свой X25519-адрес клиент берёт из экспорта core_x25519_public() (CoreGateway),
// чужие — когда пир сообщил свой (обмен ключами пира — задача клиентов); до
// регистрации адресата seal для него отклоняется громко — fail-safe вместо молчаливой отправки.
class SfAddressBook {

    // authorKeyHex (ed25519, C1/C2) -> X25519 публичный адрес устройства (32 байта).
    private val x25519ByAuthor = mutableMapOf<String, ByteArray>()

    // Зарегистрировать X25519-адрес устройства по его авторскому ключу.
    fun register(authorKeyHex: String, x25519AddressHex: String) {
        val addr = RoomOpsCodec.hexToBytes(x25519AddressHex)
        require(addr.size == 32) { "X25519-адрес должен быть 32 байтами" }
        x25519ByAuthor[authorKeyHex.lowercase()] = addr
    }

    // Главная честная функция границы: авторский ключ -> X25519-адрес адресата SF-блоба.
    // Error(IdentityMismatch) — адрес не зарегистрирован: подставлять ed25519-байты
    // author key в recipient_key нельзя, ядро такой блоб не откроет никогда.
    fun x25519AddressOf(authorKeyHex: String): DomainResult<ByteArray> {
        val addr = x25519ByAuthor[authorKeyHex.lowercase()]
            ?: return DomainResult.Error(
                CoreError.Crypto.IdentityMismatch(
                    "нет X25519-адреса для author key $authorKeyHex: ed25519 author key " +
                        "недопустим в recipient_key SF-блоба (B1)"
                )
            )
        return DomainResult.Success(addr)
    }

    // Адресат уже известен как X25519 (например, свой из core_x25519_public()).
    fun isRegistered(authorKeyHex: String): Boolean =
        x25519ByAuthor.containsKey(authorKeyHex.lowercase())
}
