package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// Экран blind-pairing (C2): подпись своего ключа, валидация ввода и тексты шагов
// настоящего сценария. Имитации сопряжения в текстах экрана нет.
class PairingScreenTest {

    @Test
    fun realCoreKeyIsNotLabelledAsStub() {
        // F-z52: над настоящим ключом ядра висел текст «Демо-ключ заглушки», хотя
        // идентичность подключена (F-07) — подпись обязана называть ключ честно.
        val caption = ownKeyCaption("ab".repeat(32))
        assertFalse(caption.contains("заглушки", ignoreCase = true), caption)
        assertTrue(caption.contains("primary"), caption)
        assertTrue(caption.contains("ядра"), caption)
    }

    @Test
    fun demoFallbackKeyIsLabelledAsDemo() {
        // Демо-ключ остаётся только в среде без нативной библиотеки (хостовые тесты).
        val caption = ownKeyCaption(RoomController.DEMO_AUTHOR_KEY_HEX)
        assertTrue(caption.contains("Демо-ключ"), caption)
        assertTrue(caption.contains("не подключена"), caption)
    }

    @Test
    fun deviceKeyHexAccepts32ByteHexBothCases() {
        assertTrue(isDeviceKeyHex("ab".repeat(32)))
        assertTrue(isDeviceKeyHex("AB".repeat(32)))
        assertTrue(isDeviceKeyHex("0123456789abcdef".repeat(4)))
    }

    @Test
    fun deviceKeyHexRejectsWrongLengthAndNonHex() {
        assertFalse(isDeviceKeyHex("ab".repeat(31)), "31 байт не ключ устройства")
        assertFalse(isDeviceKeyHex("ab".repeat(33)), "33 байта не ключ устройства")
        assertFalse(isDeviceKeyHex("zz".repeat(32)), "не hex")
        assertFalse(isDeviceKeyHex(""), "пусто")
        assertFalse(isDeviceKeyHex("ab".repeat(31) + "g"), "не hex в последнем символе")
    }

    @Test
    fun demoAuthorKeyIsItselfValidDeviceKeyShape() {
        // Демо-автор — та же 32-байтная форма, иначе экран принял бы его за мусор.
        assertEquals(64, RoomController.DEMO_AUTHOR_KEY_HEX.length)
        assertTrue(isDeviceKeyHex(RoomController.DEMO_AUTHOR_KEY_HEX))
    }

    // Обмен материалом идёт вручную: экран называет способ честно и не имитирует
    // превью камеры, которого в сборке нет (F14 аудита клиентов).
    @Test
    fun exchangeNoticeNamesManualTransferAndMissingScanner() {
        val notice = pairingExchangeNotice()
        assertTrue(notice.contains("вручную", ignoreCase = true), notice)
        assertTrue(notice.contains("Сканер QR", ignoreCase = true), notice)
        assertTrue(notice.contains("не реализован", ignoreCase = true), notice)
        assertFalse(notice.contains("заглушка", ignoreCase = true), notice)
        assertFalse(notice.contains("превью", ignoreCase = true), notice)
    }

    // Подтверждение выдачи гранта показывает, КОМУ выдаётся авторизация.
    @Test
    fun issueConfirmTextShowsCandidateKeyIndexAndSession() {
        val offer = PairingOffer(
            sessionBytes32 = ByteArray(32) { 0x5a },
            deviceKeyBytes32 = ByteArray(32) { 0x22 },
            x25519Bytes32 = ByteArray(32) { 0x33 },
            deviceIndex = 7u
        )
        val text = pairingIssueConfirmText(offer)
        assertTrue(text.contains("2222222222222222"), text)
        assertTrue(text.contains("индекс в личности: 7"), text)
        assertTrue(text.contains("5a5a5a5a5a5a5a5a"), text)
    }

    // Итог сопряжения называет, что именно проверено.
    @Test
    fun acceptedSummaryNamesVerifiedGrantAndOpenedReply() {
        val summary = acceptedPairingSummary(
            AcceptedPairing(
                contactKeyHex = "ab".repeat(32),
                trustedX25519Hex = "cd".repeat(32),
                deviceIndex = 1u,
                sessionHex = "ef".repeat(32),
                replyPayload = ByteArray(0)
            )
        )
        assertTrue(summary.contains("сопряжение выполнено"), summary)
        assertTrue(summary.contains("abababababababab"), summary)
        assertTrue(summary.contains("индекс устройства: 1"), summary)
    }

    // Сохранение контакта происходит только после настоящей проверки.
    @Test
    fun savedContactStatusAdmitsPairingWasVerified() {
        val status = contactSavedStatus("ab".repeat(32))
        assertTrue(status.contains("проверки гранта"), status)
        assertTrue(status.contains("открытия ответа"), status)
        // Полный ключ в статус не течёт — только префикс.
        assertFalse(status.contains("ab".repeat(32)), status)
    }

    @Test
    fun statusPairCarriesErrorFlag() {
        assertEquals("текст" to true, statusPair("текст", true))
        assertEquals("текст" to false, statusPair("текст", false))
    }
}
