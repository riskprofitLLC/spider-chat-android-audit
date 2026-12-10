package spider.chat.domain

// Резервная копия личности (C2, Ф7): экспорт/импорт seed-фразы 24 слова.
// Экспорт — нормализованная валидная фраза (клиент показывает её пользователю);
// импорт на другом своём устройстве — валидация ДО ядра (Mnemonic.violation,
// F-27: битая фраза не должна порождать личность) + identity_restore в ядре.
// Канонический fingerprint фразы — для сравнения «та же личность» на устройствах
// без раскрытия ключей: одинаковая фраза даёт одинаковый fingerprint и один
// identity handle в ядре.
class IdentityBackup(private val gateway: CoreGateway) {

    // Экспорт seed: возвращает каноническую (trim, одиночные пробелы) фразу.
    // Невалидная фраза — отказ с причиной, пользователю показывается она.
    fun exportSeed(phrase: String): DomainResult<String> {
        val normalized = normalize(phrase)
        val violation = Mnemonic.violation(normalized)
        return if (violation == null) {
            DomainResult.Success(normalized)
        } else {
            DomainResult.Error(CoreError.Protocol.BadEnvelope("seed: $violation"))
        }
    }

    // Импорт seed на новом устройстве: валидация, затем восстановление личности
    // через ядро (identity_restore). До валидной фразы ядро не зовём.
    fun importSeed(phrase: String): DomainResult<IdentityHandleRecord> {
        return when (val exported = exportSeed(phrase)) {
            is DomainResult.Error -> exported
            is DomainResult.Success ->
                gateway.identityRestore(exported.value.split(" "))
        }
    }

    // Канонический отпечаток seed-фразы (sha256 нормализованной фразы, hex):
    // одинаковая фраза на двух устройствах даёт одинаковый fingerprint —
    // «восстановлена та же личность». Невалидная фраза — отказ.
    // Деривацию отпечатка отдаёт ядро (identity_fingerprint); локальное зеркало
    // остаётся только для фразы, не совпадающей с загруженной личностью.
    fun seedFingerprint(phrase: String): DomainResult<String> {
        return when (val exported = exportSeed(phrase)) {
            is DomainResult.Error -> exported
            is DomainResult.Success -> {
                val normalized = exported.value
                val fromCore = coreFingerprintIfLoaded(normalized)
                if (fromCore != null) {
                    DomainResult.Success(fromCore)
                } else {
                    DomainResult.Success(
                        RoomOpsCodec.bytesToHex(
                            sha256Bytes(normalized.toByteArray(Charsets.UTF_8))
                        )
                    )
                }
            }
        }
    }

    // Отпечаток ядра для загруженной личности, если её фраза равна данной; иначе
    // null. Шлюз без новых членов бросает (БЛОКЕР №27) — это отсутствие ответа,
    // а не отказ деривации, поэтому домен падает на локальное зеркало.
    private fun coreFingerprintIfLoaded(normalizedPhrase: String): String? {
        return try {
            val words = when (val seed = gateway.identitySeedWords()) {
                is DomainResult.Error -> return null
                is DomainResult.Success -> seed.value
            }
            if (words.joinToString(" ") != normalizedPhrase) return null
            when (val fingerprint = gateway.identityFingerprint()) {
                is DomainResult.Error -> null
                is DomainResult.Success -> fingerprint.value
            }
        } catch (_: IllegalStateException) {
            null
        }
    }

    private fun normalize(phrase: String): String =
        phrase.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
}
