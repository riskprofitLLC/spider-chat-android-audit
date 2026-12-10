package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Test
import spider.chat.android.data.CoreIdentity
import spider.chat.android.data.CorePairingGateway
import spider.chat.android.data.PairingOutcome
import spider.chat.android.data.UniffiCorePairingGateway
import spider.chat.domain.ContactRecord
import spider.chat.domain.FakeTransportRepository
import spider.chat.domain.InMemoryStorageRepository
import java.io.File

// Сценарий blind-pairing C2 целиком на НАСТОЯЩЕМ ядре (коммит 73e7d848): сессия,
// материал кандидата, грант и запечатанный ответ доверенного устройства, проверка
// гранта, открытие ответа и сохранение контакта. Ни один шаг не имитируется —
// фейковых шлюзов здесь нет; без собранной библиотеки тест пропущен явно.
class PairingFlowNativeScenarioTest {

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

    private fun <T> done(outcome: PairingOutcome<T>, what: String): T =
        when (outcome) {
            is PairingOutcome.Done -> outcome.value
            is PairingOutcome.Refused -> error("$what: ${outcome.reason}")
        }

    // Полный сценарий экрана сопряжения на реальном ядре: обмен материалом,
    // подтверждение гранта доверенным устройством и сохранение контакта кандидатом.
    @Test
    fun fullCandidateTrustedScenarioOnRealCore() {
        val lib = nativeCoreLib()
            ?: abort("libspider_core.so не собрана — нативный прогон пропущен")
        System.setProperty("uniffi.component.spider_core.libraryOverride", lib.absolutePath)
        val gateway: CorePairingGateway = UniffiCorePairingGateway()

        // Личность процесса ядра: primary (0) — доверенное устройство, 1 — кандидат.
        CoreIdentity.create() ?: error("ядро отвергло создание личности")

        // Кандидат, шаги 1–2: сессия из CSPRNG ядра и материал из своих ключей ядра.
        val flow = PairingFlow(gateway)
        val session = done(flow.newSession(), "сессия сопряжения")
        assertEquals(32, session.size)
        val offerText = done(flow.buildOffer(session, 1u), "материал кандидата")

        // Доверенное устройство подтверждает выдачу и запечатывает ответ ядром.
        val responseText = done(flow.buildResponse(offerText, accepted = true), "ответ доверенного")

        // Кандидат, шаги 3–4: грант проверен подписью primary, ответ открыт на его ключе.
        val offer = done(decodePairingOffer(offerText), "разбор своего материала")
        val accepted = done(flow.acceptResponse(offer, responseText), "принятое сопряжение")
        assertEquals(
            spider.chat.domain.RoomOpsCodec.bytesToHex(
                done(gateway.identityDeviceKeys(0u), "ключи primary").ed25519Public
            ),
            accepted.contactKeyHex,
            "контакт — ed25519 primary доверенного устройства"
        )

        // Шаг 5 экрана: контакт сохраняется в хранилище и читается обратно.
        val repo = InMemoryStorageRepository().also { it.open() }
        val controller = RoomController(repo, FakeTransportRepository(), null, { _, _ -> })
        controller.saveContact(
            ContactRecord(
                contactKeyHex = accepted.contactKeyHex,
                displayName = "доверенное устройство",
                addedAtMs = 1_000L
            )
        )
        val saved = controller.contacts().single()
        assertEquals(accepted.contactKeyHex, saved.contactKeyHex)
        assertNotNull(saved.displayName)

        // Отказ приглашающей стороны — такой же настоящий шаг: кандидат получает
        // ненулевой код исхода и причину словами, а не молчание.
        val refusedResponse =
            done(flow.buildResponse(offerText, accepted = false), "отказ доверенного")
        val refusal =
            flow.acceptResponse(done(decodePairingOffer(offerText), "разбор материала"), refusedResponse)
        assertTrue(refusal is PairingOutcome.Refused, "$refusal")
    }
}