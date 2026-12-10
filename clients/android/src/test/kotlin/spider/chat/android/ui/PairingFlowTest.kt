package spider.chat.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spider.chat.android.data.CorePairingGateway
import spider.chat.android.data.DevicePairingKeysRecord
import spider.chat.android.data.PairingOutcome
import spider.chat.android.data.PairingReplyRecord
import spider.chat.domain.RoomOpsCodec

// Сценарий blind-pairing C2 целиком: сессия -> материал кандидата -> грант и ответ
// доверенного устройства -> проверка и открытие. Фейк ядра повторяет раскладку спеки
// (payload гранта §3, префикс+bлоб ответа §2), поэтому проверяется и оркестрация,
// и согласованность клиента с форматами ядра.
class PairingFlowTest {

    // Фейк крипто-API: детерминированные ключи по индексу устройства, подпись гранта —
    // функция от канона операции 1, ответ — префикс сессии + блоб с тем же каноном.
    private class FakeCore : CorePairingGateway {
        val verifiedGrants = mutableListOf<List<Any>>()
        val openedReplies = mutableListOf<List<Any>>()
        var nextSession = ByteArray(32) { 0x5a }
        var refuseVerify = false

        override fun pairingSessionNew(): PairingOutcome<ByteArray> =
            PairingOutcome.Done(nextSession)

        override fun identityDeviceKeys(deviceIndex: UInt): PairingOutcome<DevicePairingKeysRecord> =
            PairingOutcome.Done(
                DevicePairingKeysRecord(
                    deviceIndex = deviceIndex,
                    ed25519Public = ByteArray(32) { (0x10 + deviceIndex.toInt()).toByte() },
                    x25519Public = ByteArray(32) { (0x40 + deviceIndex.toInt()).toByte() }
                )
            )

        override fun identitySeedWords(): PairingOutcome<List<String>> =
            PairingOutcome.Done(List(24) { "word$it" })

        override fun identityFingerprint(): PairingOutcome<String> =
            PairingOutcome.Done("f0".repeat(32))

        // Подпись гранта: детерминированная функция канона полей (в ядре — Ed25519).
        private fun grantSignature(
            linked: ByteArray,
            index: UInt,
            timestampMs: Long
        ): ByteArray = ByteArray(64) { i ->
            (linked[i % linked.size].toInt() + index.toInt() + timestampMs.toInt() + i).toByte()
        }

        override fun deviceLinkGrantPayload(
            linkedDeviceKey: ByteArray,
            deviceIndex: UInt
        ): PairingOutcome<ByteArray> {
            val timestampMs = 1760000000000L
            val signature = grantSignature(linkedDeviceKey, deviceIndex, timestampMs)
            return PairingOutcome.Done(
                byteArrayOf(0x01, 0x01) +
                    u32Le(deviceIndex) +
                    i64Le(timestampMs) +
                    linkedDeviceKey +
                    signature
            )
        }

        override fun deviceLinkReplyPayload(
            sessionBytes32: ByteArray,
            candidateX25519Key: ByteArray,
            status: UByte,
            payload: ByteArray
        ): PairingOutcome<ByteArray> {
            // Блоб ответа: версия, код исхода, длина и «AEAD» от канона пары ключей.
            val body = sessionBytes32 + candidateX25519Key + byteArrayOf(status.toByte()) + payload
            val blob = byteArrayOf(0x02, status.toByte()) +
                u32Le(payload.size.toUInt()) +
                ByteArray(16) { i -> (body[i % body.size].toInt() + i).toByte() }
            // Префикс payload операции 2: version(0x01) || op(0x02) || session(32).
            return PairingOutcome.Done(byteArrayOf(0x01, 0x02) + sessionBytes32 + blob)
        }

        override fun deviceLinkOpenReply(
            sessionBytes32: ByteArray,
            trustedX25519Key: ByteArray,
            replyPayload: ByteArray,
            deviceIndex: UInt
        ): PairingOutcome<PairingReplyRecord> {
            openedReplies.add(listOf(sessionBytes32, trustedX25519Key, replyPayload, deviceIndex))
            // Префикс сессии сверяется до AEAD (правило экспорта ядра).
            if (replyPayload.size < 34 ||
                !replyPayload.copyOfRange(2, 34).contentEquals(sessionBytes32)
            ) {
                return PairingOutcome.Refused("ProtocolBadEnvelope")
            }
            val blob = replyPayload.copyOfRange(34, replyPayload.size)
            val status = blob[1]
            val payloadLen = u32LeValue(blob.copyOfRange(2, 6))
            if (blob.size != 6 + 16 + payloadLen.toInt()) {
                return PairingOutcome.Refused("CryptoDecryptFailed")
            }
            return PairingOutcome.Done(
                PairingReplyRecord(
                    status = status.toUByte(),
                    payload = blob.copyOfRange(6 + 16, blob.size)
                )
            )
        }

        override fun deviceLinkVerifyGrant(
            primaryPublicKey: ByteArray,
            linkedDeviceKey: ByteArray,
            deviceIndex: UInt,
            timestampMs: Long,
            signature: ByteArray
        ): PairingOutcome<Unit> {
            verifiedGrants.add(
                listOf(primaryPublicKey, linkedDeviceKey, deviceIndex, timestampMs, signature)
            )
            if (refuseVerify) return PairingOutcome.Refused("ProtocolBadSignature")
            val expected = grantSignature(linkedDeviceKey, deviceIndex, timestampMs)
            return if (expected.contentEquals(signature)) {
                PairingOutcome.Done(Unit)
            } else {
                PairingOutcome.Refused("ProtocolBadSignature")
            }
        }
    }

    // Полный сценарий C2: кандидат получает авторизацию от primary той же личности.
    @Test
    fun fullPairingScenarioSucceeds() {
        val core = FakeCore()
        val candidate = PairingFlow(core)
        val trusted = PairingFlow(core)

        val session = done(candidate.newSession(), "сессия")
        val offerText = done(candidate.buildOffer(session, 1u), "материал кандидата")
        val responseText = done(trusted.buildResponse(offerText, true), "материал доверенного устройства")
        val offer = done(decodePairingOffer(offerText), "разбор материала кандидата")
        val accepted = done(candidate.acceptResponse(offer, responseText), "принятое сопряжение")

        // Ключ контакта — primary доверенного устройства (индекс 0).
        assertEquals("1010101010101010101010101010101010101010101010101010101010101010", accepted.contactKeyHex)
        assertEquals("4040404040404040404040404040404040404040404040404040404040404040", accepted.trustedX25519Hex)
        assertEquals(1u, accepted.deviceIndex)
        // Грант проверен и ответ открыт — по одному вызову каждого.
        assertEquals(1, core.verifiedGrants.size)
        assertEquals(1, core.openedReplies.size)
    }

    // Ответ от другой сессии: отказ ДО крипты, с точной причиной.
    @Test
    fun responseFromAnotherSessionIsRefusedBeforeCrypto() {
        val core = FakeCore()
        val candidate = PairingFlow(core)
        val trusted = PairingFlow(core)
        val offerText =
            done(candidate.buildOffer(ByteArray(32) { 0x5a }, 1u), "материал кандидата")
        val responseText =
            done(trusted.buildResponse(offerText, true), "материал доверенного устройства")

        // Тот же ответ, но с другой сессией: доверенное устройство ответило не тому.
        val parsed =
            done(decodePairingResponse(responseText), "разбор материала доверенного устройства")
        val otherResponse =
            encodePairingResponse(parsed.copy(sessionBytes32 = ByteArray(32) { 0x77 }))

        val offer =
            done(decodePairingOffer(offerText), "разбор материала кандидата")
        val accepted = candidate.acceptResponse(offer, otherResponse)
        assertTrue(accepted is PairingOutcome.Refused, "$accepted")
        assertTrue(
            (accepted as PairingOutcome.Refused).reason.contains("сессия ответа не совпадает"),
            accepted.reason
        )
       // Ни проверки гранта, ни открытия ответа не было: материал чужой сессии.
       assertTrue(core.verifiedGrants.isEmpty())
       assertTrue(core.openedReplies.isEmpty())
   }

   // Грант выдан не на это устройство: отказ до крипты.
   @Test
   fun grantForAnotherDeviceIsRefused() {
       val core = FakeCore()
       val candidate = PairingFlow(core)
       val trusted = PairingFlow(core)
       val offerText = done(candidate.buildOffer(ByteArray(32) { 0x5a }, 1u), "материал кандидата")
       val responseText = done(trusted.buildResponse(offerText, true), "материал доверенного устройства")

       // Offer ДРУГОГО устройства с той же сессией: другой ed25519-ключ кандидата.
       val ownOffer = done(decodePairingOffer(offerText), "разбор материала кандидата")
       val otherOfferText =
           encodePairingOffer(ownOffer.copy(deviceKeyBytes32 = ByteArray(32) { 0x99.toByte() }))
       val otherOffer =
           done(decodePairingOffer(otherOfferText), "разбор чужого материала")

       val accepted = candidate.acceptResponse(otherOffer, responseText)
       assertTrue(accepted is PairingOutcome.Refused, "$accepted")
       assertTrue(
           (accepted as PairingOutcome.Refused).reason.contains("не на ключ этого устройства"),
           accepted.reason
       )
   }

   // Подпись гранта не провернулась: причина называется, контакт не сохраняется.
   @Test
   fun badGrantSignatureIsRefusedWithReason() {
       val core = FakeCore()
       val candidate = PairingFlow(core)
       val trusted = PairingFlow(core)
       val offerText =
           done(candidate.buildOffer(ByteArray(32) { 0x5a }, 1u), "материал кандидата")
       val responseText =
           done(trusted.buildResponse(offerText, true), "материал доверенного устройства")

       // Порча подписи: пересборка того же блока с другой подписью.
       val parsed =
           done(decodePairingResponse(responseText), "разбор материала доверенного устройства")
       val tampered =
           encodePairingResponse(parsed.copy(signatureBytes64 = ByteArray(64) { 0x67 }))
       assertFalse(tampered == responseText, "подпись в блоке заменена")

       val offer =
           done(decodePairingOffer(offerText), "разбор материала кандидата")
       val accepted = candidate.acceptResponse(offer, tampered)
       assertTrue(accepted is PairingOutcome.Refused, "$accepted")
       assertTrue(
           (accepted as PairingOutcome.Refused).reason.contains("грант не принят"),
           accepted.reason
      )
      // Ответ не открывался: грант не прошёл.
      assertTrue(core.openedReplies.isEmpty())
  }

  // Доверенное устройство отклонило сопряжение (ненулевой код исхода).
  @Test
  fun rejectedReplyStatusIsRefusedWithCode() {
      val core = FakeCore()
      val candidate = PairingFlow(core)
      val trusted = PairingFlow(core)
      val offerText =
          done(candidate.buildOffer(ByteArray(32) { 0x5a }, 1u), "материал кандидата")
      // Отказ приглашающей стороны: грант выдаётся и подписывается, но код исхода
      // ответа — ненулевой, поэтому кандидат получает честный отказ с номером кода.
      val responseText =
          done(
              trusted.buildResponse(offerText, accepted = false),
              "материал с отказом приглашающей стороны"
          )
      val offer =
          done(decodePairingOffer(offerText), "разбор материала кандидата")

      val accepted = candidate.acceptResponse(offer, responseText)
      assertTrue(
          accepted is PairingOutcome.Refused,
          "$accepted"
      )
      assertTrue(
          (accepted as PairingOutcome.Refused).reason.contains("код исхода"),
          accepted.reason
      )
  }


    // Значение шага либо есть, либо тест падает с причиной отказа.
    private fun <T> done(outcome: PairingOutcome<T>, what: String): T =
        when (outcome) {
            is PairingOutcome.Done -> outcome.value
            is PairingOutcome.Refused -> error("$what: ${outcome.reason}")
        }
}

// little-endian упаковка целых для фейка ядра (раскладка спеки §3 и §2).
internal fun u32Le(value: UInt): ByteArray = byteArrayOf(
    (value and 0xFFu).toByte(),
    ((value shr 8) and 0xFFu).toByte(),
    ((value shr 16) and 0xFFu).toByte(),
    ((value shr 24) and 0xFFu).toByte()
)

internal fun i64Le(value: Long): ByteArray =
    ByteArray(8) { i -> ((value shr (8 * i)) and 0xFF).toByte() }

internal fun u32LeValue(bytes: ByteArray): UInt =
    (((bytes[0].toInt() and 0xFF)) or
        ((bytes[1].toInt() and 0xFF) shl 8) or
        ((bytes[2].toInt() and 0xFF) shl 16) or
        ((bytes[3].toInt() and 0xFF) shl 24)).toUInt()
