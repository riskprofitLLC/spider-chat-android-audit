package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// Диагностика отказов приёма конвертов (C7): строка состояния канала ядра
// «e2ee-rejected:<код>(<причина>)» разбирается и подписывается словами.
// Хост-тесты, без устройства.
class EnvelopeRejectionTest {

    // Обычные состояния канала отказом приёма не считаются.
    @Test
    fun ordinaryChannelStatesAreNotRejections() {
        for (state in listOf("open", "closed", "connecting", "dm-established", "device-link-grant")) {
            assertNull(envelopeRejectionOf(state), state)
        }
    }

    // Отказ без причины в скобках: код называется, причина null.
    @Test
    fun rejectionWithoutReasonKeepsCodeOnly() {
        val rejection = envelopeRejectionOf("e2ee-rejected:BadSignature")
        assertEquals("BadSignature", rejection!!.code)
        assertNull(rejection.reason)
    }

    // Причина по коду типа из реестра ядра доходит до клиента целиком.
    @Test
    fun typedRejectionCarriesCoreReason() {
        val rejection = envelopeRejectionOf(
            "e2ee-rejected:UnknownType(тип 0x16 (epoch_keys) не ратифицирован контрактом C3: " +
                "приём закрыт до инкремента C3 v2.2 и решения владельца)"
        )
        assertEquals("UnknownType", rejection!!.code)
        assertTrue(rejection.reason!!.contains("epoch_keys"), rejection.reason)
        assertTrue(rejection.reason.contains("C3"), rejection.reason)
    }

    // Код pin на ратификации — та же диагностика, что у ядра.
    @Test
    fun pendingPinCodeReasonIsVisible() {
        val rejection = envelopeRejectionOf(
            "e2ee-rejected:UnknownType(тип 0x15 (pin) не ратифицирован контрактом C3)"
        )
        assertEquals("UnknownType", rejection!!.code)
        assertTrue(rejection.reason!!.contains("0x15"), rejection.reason)
        assertTrue(rejection.reason.contains("pin"), rejection.reason)
    }

    // Подпись отказа словами: код переводится, причина ядра дополняет.
    @Test
    fun captionNamesCodeAndReason() {
        val caption = envelopeRejectionCaption(
            EnvelopeRejection("UnknownType", "тип 0x16 (epoch_keys) не ратифицирован контрактом C3")
        )
        assertTrue(caption.contains("неизвестный код типа операции"), caption)
        assertTrue(caption.contains("epoch_keys"), caption)
        // Отказ без причины подписывается без пустых скобок.
        val plain = envelopeRejectionCaption(EnvelopeRejection("BadEnvelope", null))
        assertTrue(plain.contains("структура конверта не по спеке"), plain)
        assertTrue(!plain.contains("()"), plain)
    }

    // Неизвестный код отказа не роняет подпись: фолбэк словами, а не падение.
    @Test
    fun unknownC7CodeFallsBackToGenericLabel() {
        assertEquals(
            "отказ приёма",
            c7CodeLabel("SomethingNew")
        )
    }
}