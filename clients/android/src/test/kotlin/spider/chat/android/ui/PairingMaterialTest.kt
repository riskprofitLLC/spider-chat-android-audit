package spider.chat.android.ui

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import spider.chat.android.data.PairingOutcome
import spider.chat.domain.RoomOpsCodec
import java.io.File

// Формат материала сопряжения (C2): round-trip блоков, строгие отказы разбора и
// сверка раскладки payload гранта с векторами ядра tests/vectors/crypto.
class PairingMaterialTest {

    private val session = ByteArray(32) { 0x5a }
    private val deviceKey = ByteArray(32) { 0x22 }
    private val x25519 = ByteArray(32) { 0x33 }
    private val primaryKey = ByteArray(32) { 0x44 }
    private val trustedX25519 = ByteArray(32) { 0x55 }
    private val signature = ByteArray(64) { 0x66 }

    private fun offer() = PairingOffer(session, deviceKey, x25519, 1u)

    private fun response() = PairingResponse(
        primaryKeyBytes32 = primaryKey,
        trustedX25519Bytes32 = trustedX25519,
        linkedKeyBytes32 = deviceKey,
        deviceIndex = 1u,
        timestampMs = 1760000000000L,
        signatureBytes64 = signature,
        sessionBytes32 = session,
        replyPayload = byteArrayOf(0x02, 0x00, 0x15, 0x00, 0x00, 0x00, 0x11)
    )

    @Test
    fun offerBlockRoundTrips() {
        val text = encodePairingOffer(offer())
        assertTrue(text.startsWith(PAIRING_OFFER_MAGIC), text)
        val decoded = decodePairingOffer(text)
        assertTrue(decoded is PairingOutcome.Done, "$decoded")
        assertEquals(offer(), (decoded as PairingOutcome.Done).value)
    }

    @Test
    fun responseBlockRoundTrips() {
        val text = encodePairingResponse(response())
        assertTrue(text.startsWith(PAIRING_RESPONSE_MAGIC), text)
        val decoded = decodePairingResponse(text)
        assertTrue(decoded is PairingOutcome.Done, "$decoded")
        assertEquals(response(), (decoded as PairingOutcome.Done).value)
    }

    // Блок выдерживает перенос строк CRLF и пустые строки: пользователь копирует из
    // мессенджера, а не из идеального буфера.
    @Test
    fun blockToleratesCrLfAndBlankLines() {
        val text = encodePairingOffer(offer()).replace("\n", "\r\n\r\n")
        val decoded = decodePairingOffer(text)
        assertTrue(decoded is PairingOutcome.Done, "$decoded")
        assertEquals(offer(), (decoded as PairingOutcome.Done).value)
    }

    @Test
    fun wrongMagicIsRefusedWithReason() {
        val text = encodePairingResponse(response())
        val decoded = decodePairingOffer(text)
        assertTrue(decoded is PairingOutcome.Refused, "$decoded")
        assertTrue(
            (decoded as PairingOutcome.Refused).reason.contains(PAIRING_OFFER_MAGIC),
            decoded.reason
        )
    }

    @Test
    fun emptyMaterialIsRefused() {
        val decoded = decodePairingOffer("   \n  ")
        assertTrue(decoded is PairingOutcome.Refused, "$decoded")
        assertTrue((decoded as PairingOutcome.Refused).reason.contains("пуст"), decoded.reason)
    }

    @Test
    fun missingFieldIsRefusedByName() {
        val text = encodePairingOffer(offer())
            .split("\n").filterNot { it.startsWith("x25519=") }.joinToString("\n")
        val decoded = decodePairingOffer(text)
        assertTrue(decoded is PairingOutcome.Refused, "$decoded")
        assertTrue(
            (decoded as PairingOutcome.Refused).reason.contains("x25519"),
            decoded.reason
        )
    }

    @Test
    fun unknownAndDuplicateFieldsAreRefused() {
        val withUnknown = encodePairingOffer(offer()) + "\nextra=1"
        val unknown = decodePairingOffer(withUnknown)
        assertTrue(unknown is PairingOutcome.Refused, "$unknown")
        assertTrue(
            (unknown as PairingOutcome.Refused).reason.contains("неизвестные поля"),
            unknown.reason
        )

        val duplicated = encodePairingOffer(offer()) + "\nindex=2"
        val duplicate = decodePairingOffer(duplicated)
        assertTrue(duplicate is PairingOutcome.Refused, "$duplicate")
        assertTrue(
            (duplicate as PairingOutcome.Refused).reason.contains("повторяется"),
            duplicate.reason
        )
    }

    @Test
    fun malformedHexAndNumbersAreRefused() {
        val shortKey = encodePairingOffer(offer())
            .replace("device-key=" + RoomOpsCodec.bytesToHex(deviceKey), "device-key=abcd")
        val hexRefusal = decodePairingOffer(shortKey)
        assertTrue(hexRefusal is PairingOutcome.Refused, "$hexRefusal")
        assertTrue(
            (hexRefusal as PairingOutcome.Refused).reason.contains("32 байт hex"),
            hexRefusal.reason
        )

        val badIndex = encodePairingOffer(offer()).replace("index=1", "index=-1")
        val indexRefusal = decodePairingOffer(badIndex)
        assertTrue(indexRefusal is PairingOutcome.Refused, "$indexRefusal")
        assertTrue(
            (indexRefusal as PairingOutcome.Refused).reason.contains("index"),
            indexRefusal.reason
        )

        val notHex = encodePairingOffer(offer())
            .replace("x25519=" + RoomOpsCodec.bytesToHex(x25519), "x25519=" + "zz".repeat(32))
        val notHexRefusal = decodePairingOffer(notHex)
        assertTrue(notHexRefusal is PairingOutcome.Refused, "$notHexRefusal")
    }

    // Раскладка payload гранта сверена с векторами ядра: значения полей берутся из
    // тех же байт, что проверил крипто-крейт (спека pairing-scheme.md §3).
    @Test
    fun grantPayloadLayoutMatchesCoreVectors() {
        val vectors = vectorDir()
            ?: return Assumptions.abort("tests/vectors/crypto недоступен — сверка пропущена")
        val cases = vectors.listFiles { f -> f.name.startsWith("crypto-device-link-grant-payload-") }
            ?.sortedBy { it.name }
            ?: emptyList()
        assertTrue(cases.isNotEmpty(), "векторы grant payload не найдены")
        for (file in cases) {
            val json = JSONObject(file.readText())
            assertEquals("device_link_grant_payload", json.getString("kind"), file.name)
            val expectedHex = json.getJSONObject("expect").getString("result_hex")
            val input = json.getJSONObject("input")
            val fields = parseGrantPayload(RoomOpsCodec.hexToBytes(expectedHex))
            assertTrue(fields is PairingOutcome.Done, "${file.name}: $fields")
            val grant = (fields as PairingOutcome.Done).value
            assertEquals(
                input.getLong("device_index").toUInt(),
                grant.deviceIndex,
                "${file.name}: индекс"
            )
            assertEquals(input.getLong("timestamp"), grant.timestampMs, "${file.name}: время")
            assertTrue(
                grant.linkedDeviceKey.contentEquals(
                    RoomOpsCodec.hexToBytes(input.getString("linked_device_key_hex"))
                ),
                "${file.name}: ключ устройства"
            )
            assertTrue(
                grant.signature.contentEquals(RoomOpsCodec.hexToBytes(input.getString("signature_hex"))),
                "${file.name}: подпись"
            )
        }
    }

    // Негативные разборы payload гранта: длина, версия и операция — по таксономии C7.
    @Test
    fun grantPayloadNegativesAreRefused() {
        val good = parseGrantPayload(RoomOpsCodec.hexToBytes(vectorGrantHex()))
        assertTrue(good is PairingOutcome.Done, "$good")

        val short = parseGrantPayload(ByteArray(109))
        assertTrue(short is PairingOutcome.Refused, "$short")
        assertTrue(
            (short as PairingOutcome.Refused).reason.contains("110"),
            short.reason
        )

        val bytes = RoomOpsCodec.hexToBytes(vectorGrantHex())
        bytes[0] = 0x02
        val version = parseGrantPayload(bytes)
        assertTrue(version is PairingOutcome.Refused, "$version")
        assertTrue(
            (version as PairingOutcome.Refused).reason.contains("версия"),
            version.reason
        )

        bytes[0] = 0x01
        bytes[1] = 0x02
        val op = parseGrantPayload(bytes)
        assertTrue(op is PairingOutcome.Refused, "$op")
        assertTrue((op as PairingOutcome.Refused).reason.contains("grant"), op.reason)
    }

    // Один вектор как эталон байт для негативных случаев.
    private fun vectorGrantHex(): String {
        val vectors = vectorDir() ?: error("tests/vectors/crypto недоступен")
        val file = File(vectors, "crypto-device-link-grant-payload-01.json")
        return JSONObject(file.readText()).getJSONObject("expect").getString("result_hex")
    }

    private fun vectorDir(): File? {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "tests/vectors/crypto")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        return null
    }
}
