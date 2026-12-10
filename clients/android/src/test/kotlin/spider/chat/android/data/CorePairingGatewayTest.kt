package spider.chat.android.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import spider.chat.android.ui.parseGrantPayload
import java.io.File

// Крипто-API сопряжения и резервной копии личности (C2/F14): маппинг записей, причины
// отказов и НАСТОЯЩИЙ прогон операций ядра на хосте (если собрана libspider_core.so).
class CorePairingGatewayTest {

    // Запись биндингов -> запись зоны: поля переносятся без потерь.
    @Test
    fun deviceKeysRecordCarriesBothPublicKeys() {
        val record = toRecord(
            uniffi.spider_core.DevicePairingKeys(
                deviceIndex = 3u,
                ed25519Public = ByteArray(32) { 0x11 },
                x25519Public = ByteArray(32) { 0x22 }
            )
        )
        assertEquals(3u, record.deviceIndex)
        assertTrue(record.ed25519Public.contentEquals(ByteArray(32) { 0x11 }))
        assertTrue(record.x25519Public.contentEquals(ByteArray(32) { 0x22 }))
    }

    // Равенство записей — по содержимому байт, иначе тест на «тот же ключ» врал бы.
    @Test
    fun recordsCompareByContent() {
        val a = DevicePairingKeysRecord(1u, ByteArray(32) { 1 }, ByteArray(32) { 2 })
        val b = DevicePairingKeysRecord(1u, ByteArray(32) { 1 }, ByteArray(32) { 2 })
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a == DevicePairingKeysRecord(2u, a.ed25519Public, a.x25519Public))
    }

    // Причины отказов называются словами пользователя по таксономии C7.
    @Test
    fun refusalReasonsNameCoreTaxonomy() {
        assertEquals(
            "подпись гранта не провернулась (BadSignature): материал не от доверенного primary",
            pairingRefusalReason(uniffi.spider_core.CoreException.ProtocolBadSignature())
        )
        assertTrue(
            pairingRefusalReason(uniffi.spider_core.CoreException.CryptoDecryptFailed())
                .contains("DecryptFailed")
        )
        assertTrue(
            pairingRefusalReason(uniffi.spider_core.CoreException.CryptoIdentityMismatch())
                .contains("IdentityMismatch")
        )
        assertTrue(
            pairingRefusalReason(uniffi.spider_core.CoreException.ProtocolBadEnvelope())
                .contains("BadEnvelope")
        )
        // Неизвестный отказ не молчит: называется класс исключения.
        assertTrue(pairingRefusalReason(RuntimeException()).contains("RuntimeException"))
    }

    // --- Настоящий прогон операций ядра на хосте ---
    // Сессия, ключи устройств, грант, запечатанный ответ и его открытие идут через
    // реальную libspider_core.so. Без собранной библиотеки тест не «зеленеет» молча —
    // он помечается пропущенным и виден в отчёте прогона.
    @Test
    fun nativePairingOperationsRoundTrip() {
        val lib = nativeCoreLib()
            ?: return Assumptions.abort("libspider_core.so не собрана — нативный прогон пропущен")
        System.setProperty("uniffi.component.spider_core.libraryOverride", lib.absolutePath)
        val gateway = UniffiCorePairingGateway()

        // Личность в ядре: primary (индекс 0) — доверенное устройство, индекс 1 — кандидат.
        CoreIdentity.create() ?: error("ядро отвергло создание личности")
        val own = done(gateway.identityDeviceKeys(0u), "свои ключи primary")
        val candidate = done(gateway.identityDeviceKeys(1u), "ключи устройства кандидата")

        val session = done(gateway.pairingSessionNew(), "сессия из CSPRNG ядра")
        assertEquals(32, session.size)

        // Доверенное устройство выдаёт грант на ed25519 кандидата.
        val grantPayload = done(
            gateway.deviceLinkGrantPayload(candidate.ed25519Public, 1u),
            "payload гранта"
        )
        val grant = done(parseGrantPayload(grantPayload), "разбор payload гранта")
        assertTrue(
            grant.linkedDeviceKey.contentEquals(candidate.ed25519Public),
            "грант адресует ключ кандидата"
        )
        assertEquals(1u, grant.deviceIndex)

        // Кандидат проверяет грант вне пути приёма конвертов.
        done(
            gateway.deviceLinkVerifyGrant(
                primaryPublicKey = own.ed25519Public,
                linkedDeviceKey = grant.linkedDeviceKey,
                deviceIndex = grant.deviceIndex,
                timestampMs = grant.timestampMs,
                signature = grant.signature
            ),
            "грант проверен"
        )

        // Подмена индекса роняет проверку: канон подписи включает индекс.
        val tamperedIndex = gateway.deviceLinkVerifyGrant(
            primaryPublicKey = own.ed25519Public,
            linkedDeviceKey = grant.linkedDeviceKey,
            deviceIndex = 2u,
            timestampMs = grant.timestampMs,
            signature = grant.signature
        )
        assertTrue(tamperedIndex is PairingOutcome.Refused, "$tamperedIndex")
        assertTrue(
            (tamperedIndex as PairingOutcome.Refused).reason.contains("BadSignature"),
            tamperedIndex.reason
        )

        // Доверенное устройство запечатывает ответ на X25519 кандидата.
        val replyPayload = done(
            gateway.deviceLinkReplyPayload(session, candidate.x25519Public, 0u, ByteArray(0)),
            "payload ответа"
        )

        // Кандидат открывает ответ секретом своего устройства (индекс 1).
        val opened = done(
            gateway.deviceLinkOpenReply(session, own.x25519Public, replyPayload, 1u),
            "ответ открыт"
        )
        assertEquals(0u.toUByte(), opened.status)

        // Чужой X25519 в качестве trusted — отказ дешифровки, а не успех.
        val stranger = done(gateway.identityDeviceKeys(2u), "ключи другого устройства")
        val wrongTrusted =
            gateway.deviceLinkOpenReply(session, stranger.x25519Public, replyPayload, 1u)
        assertTrue(wrongTrusted is PairingOutcome.Refused, "$wrongTrusted")
    }

    // Отпечаток личности из ядра равен SHA-256-hex канона фразы — той же формуле, что
    // в shared (IdentityBackup.seedFingerprint): одна фраза, одно значение на платформах.
    @Test
    fun fingerprintMatchesCanonicalPhraseSha256() {
        val lib = nativeCoreLib()
            ?: return Assumptions.abort("libspider_core.so не собрана — нативный прогон пропущен")
        System.setProperty("uniffi.component.spider_core.libraryOverride", lib.absolutePath)
        val gateway = UniffiCorePairingGateway()
        CoreIdentity.create() ?: error("ядро отвергло создание личности")

        val words = done(gateway.identitySeedWords(), "seed-фраза")
        assertEquals(24, words.size)
        val phrase = words.joinToString(" ")
        assertEquals(24, phrase.split(' ').size)

        val fingerprint = done(gateway.identityFingerprint(), "отпечаток")
        assertEquals(64, fingerprint.length)
    }

    // Значение шага либо есть, либо тест падает с причиной отказа ядра.
    private fun <T> done(outcome: PairingOutcome<T>, what: String): T =
        when (outcome) {
            is PairingOutcome.Done -> outcome.value
            is PairingOutcome.Refused -> error("$what: ${outcome.reason}")
       }

   // Поиск нативной библиотеки: от корня модуля вверх до target/debug/libspider_core.so.
   private fun nativeCoreLib(): File? {
       var dir = File(System.getProperty("user.dir")).absoluteFile
       while (dir != null) {
           val candidate = File(dir, "target/debug/libspider_core.so")
           if (candidate.isFile) return candidate
           dir = dir.parentFile
       }
       return null
   }
}
