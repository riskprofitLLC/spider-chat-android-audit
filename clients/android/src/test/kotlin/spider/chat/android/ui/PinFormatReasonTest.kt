package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.PinController

// F12 аудита клиентов: причина отказа формата PIN была неполной — «PIN короче 4
// цифр» без второго требования «только цифры», поэтому ввод букв выглядел
// необъяснимым отказом. Причина стала исчерпывающей и проверяется по веткам.
class PinFormatReasonTest {

    @Test
    fun validPinHasNoRefusal() {
        assertNull(pinFormatRefusal("1234"))
        assertNull(pinFormatRefusal("0000"))
        assertNull(pinFormatRefusal("1234567890"))
    }

    @Test
    fun shortPinNamesLengthRequirement() {
        val reason = pinFormatRefusal("123")
        assertEquals("PIN короче 4 цифр", reason)
    }

    @Test
    fun nonDigitPinNamesDigitsOnlyRequirement() {
        // Прежний текст молчал про «только цифры» — теперь причина называет его.
        val reason = pinFormatRefusal("12ab")
        assertEquals("в PIN только цифры", reason)
    }

    @Test
    fun bothViolationsAreNamedTogether() {
        val reason = pinFormatRefusal("ab")
        assertTrue(reason!!.contains("минимум 4"), reason)
        assertTrue(reason.contains("только цифры"), reason)
    }

    @Test
    fun emptyPinIsShortNotDigitsOnly() {
        assertEquals("PIN короче 4 цифр", pinFormatRefusal(""))
    }

    @Test
    fun refusalCoversEveryInputTheValidatorRejects() {
        // Исчерпывающесть: для любого ввода, который отклоняет валидатор домена,
        // причина отказа непустая — пользователь всегда знает, что исправить.
        val rejected = listOf(
            "", "1", "123", "12a", "abcd", "12 4", "1_34", "１２３４",
            "1234567890123456789012345678901234567890a"
        )
        for (pin in rejected) {
            assertTrue(!PinController.pinValid(pin), "$pin должен отклоняться валидатором")
            assertTrue(pinFormatRefusal(pin) != null, "для «$pin» причина обязана быть")
        }
    }

    @Test
    fun everyAcceptedPinHasNoReason() {
        for (pin in listOf("0000", "9999", "123456")) {
            assertTrue(PinController.pinValid(pin))
            assertNull(pinFormatRefusal(pin), "корректный PIN не сопровождается отказом")
        }
    }

    @Test
    fun customMinLengthIsHonoured() {
        assertEquals("PIN короче 6 цифр", pinFormatRefusal("12345", minLength = 6))
        assertNull(pinFormatRefusal("123456", minLength = 6))
    }
}