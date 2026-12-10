package spider.chat.android.data

import spider.chat.domain.SignatureVerifier
import java.math.BigInteger
import java.security.MessageDigest

// Продакшен-верификатор подписи автора конверта (C1, остаток F-25): Ed25519 на
// чистой арифметике BigInteger плюс SHA-512 из java.security — без опоры на
// провайдер JCA «EdDSA», которого на Android младше API 33 нет (minSdk 26).
// Уравнение группы: [S]B == R + [k]A, где k = SHA512(R || A || M) little-endian.
object Ed25519Verifier : SignatureVerifier {

    override fun verify(authorKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (authorKey.size != AUTHOR_KEY_SIZE || signature.size != SIGNATURE_SIZE) return false
        return try {
            verifyEquation(authorKey, message, signature)
        } catch (e: ArithmeticException) {
            // Вырожденный знаменатель или неинвертируемый элемент — невалидная точка.
            false
        }
    }

    private fun verifyEquation(authorKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        val rBytes = signature.copyOfRange(0, POINT_BYTES)
        val rPoint = decodePoint(rBytes) ?: return false
        val aPoint = decodePoint(authorKey) ?: return false

        val s = littleEndianInt(signature.copyOfRange(POINT_BYTES, SIGNATURE_SIZE))
        if (s.signum() == 0) return false // [0]B — тождество, такому «подписанту» не верим

        val digest = MessageDigest.getInstance(SHA_512).apply {
            update(rBytes)
            update(authorKey)
            update(message)
        }.digest()
        val k = littleEndianInt(digest)

        val sb = scalarMultiply(s, BASE_POINT)
        // k == 0 даёт тождество в группе: сравнивать нечего складывать.
        val rhs =
            if (k.signum() == 0) rPoint else pointAdd(rPoint, scalarMultiply(k, aPoint))
        return pointsEqual(sb, rhs)
    }

    // Декодирование точки по 32 байтам little-endian со снятым старшим битом y;
    // x восстанавливается из уравнения кривой с выбором корня по биту знака.
    private fun decodePoint(raw: ByteArray): Array<BigInteger>? {
        val signBit = raw[POINT_BYTES - 1].toInt() and 0x80 != 0
        val cleared = raw.copyOf()
        cleared[POINT_BYTES - 1] = (cleared[POINT_BYTES - 1].toInt() and 0x7f).toByte()
        val y = littleEndianInt(cleared)
        if (y >= FIELD_PRIME) return null

        val yy = y.multiply(y).mod(FIELD_PRIME)
        val numerator = yy.subtract(ONE).mod(FIELD_PRIME)
        val denominator = CURVE_D.multiply(yy).add(ONE).mod(FIELD_PRIME)
        val x2 = numerator.multiply(denominator.modInverse(FIELD_PRIME)).mod(FIELD_PRIME)
        var x = sqrtModPrime(x2) ?: return null
        if (x.testBit(0) != signBit) x = FIELD_PRIME.subtract(x)
        return arrayOf(x.mod(FIELD_PRIME), y)
    }

    // Корень по модулю p при p ≡ 5 (mod 8): a^((p+3)/8), при неудаче — умножаем на sqrt(-1).
    private fun sqrtModPrime(value: BigInteger): BigInteger? {
        var candidate = value.modPow(SQRT_EXPONENT, FIELD_PRIME)
        if (candidate.multiply(candidate).mod(FIELD_PRIME) != value.mod(FIELD_PRIME)) {
            candidate = candidate.multiply(SQRT_MINUS_ONE).mod(FIELD_PRIME)
            if (candidate.multiply(candidate).mod(FIELD_PRIME) != value.mod(FIELD_PRIME)) {
                return null
            }
        }
        return candidate.mod(FIELD_PRIME)
    }

    // Сложение в аффинных координатах для -x²+y²=1+d·x²·y².
    private fun pointAdd(p1: Array<BigInteger>, p2: Array<BigInteger>): Array<BigInteger> {
        val u = CURVE_D.multiply(p1[0]).multiply(p2[0]).multiply(p1[1]).multiply(p2[1])
            .mod(FIELD_PRIME)
        val invPlus = ONE.add(u).modInverse(FIELD_PRIME)
        val invMinus = ONE.subtract(u).modInverse(FIELD_PRIME)
        val x3 = p1[0].multiply(p2[1]).add(p2[0].multiply(p1[1])).multiply(invPlus)
            .mod(FIELD_PRIME)
        val y3 = p1[1].multiply(p2[1]).add(p1[0].multiply(p2[0])).multiply(invMinus)
            .mod(FIELD_PRIME)
        return arrayOf(x3, y3)
    }

    // Умножение точки на скаляр слева-направо без единичного элемента группы:
    // старт с самой точки исключает сложение с тождеством.
    private fun scalarMultiply(scalar: BigInteger, point: Array<BigInteger>): Array<BigInteger> {
        var result: Array<BigInteger>? = null
        for (index in scalar.bitLength() - 1 downTo 0) {
            result?.let { current -> result = pointAdd(current, current) }
            if (scalar.testBit(index)) {
                result = result?.let { pointAdd(it, point) } ?: point
            }
        }
        return result ?: point
    }

    private fun pointsEqual(p1: Array<BigInteger>, p2: Array<BigInteger>): Boolean =
        p1[0] == p2[0] && p1[1] == p2[1]

    private fun littleEndianInt(bytes: ByteArray): BigInteger {
        val bigEndian = bytes.copyOf()
        bigEndian.reverse()
        return BigInteger(1, bigEndian)
    }

    private const val AUTHOR_KEY_SIZE = 32
    private const val SIGNATURE_SIZE = 64
    private const val POINT_BYTES = 32
    private const val SHA_512 = "SHA-512"

    private val ONE = BigInteger.ONE
    private val TWO = BigInteger.valueOf(2)

    // p = 2^255 - 19.
    private val FIELD_PRIME = TWO.pow(255).subtract(BigInteger.valueOf(19))

    // d = -121665 / 121666 mod p.
    private val CURVE_D = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(FIELD_PRIME))
        .mod(FIELD_PRIME)

    // sqrt(-1) mod p и экспонента извлечения корня (p+3)/8.
    private val SQRT_MINUS_ONE =
        TWO.modPow(FIELD_PRIME.subtract(ONE).shiftRight(2), FIELD_PRIME)
    private val SQRT_EXPONENT =
        FIELD_PRIME.add(BigInteger.valueOf(3)).shiftRight(3)

    // Базовая точка B (RFC 8032 §5), проверена эталонными векторами ядра.
    private val BASE_POINT_X =
        BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202")
    private val BASE_POINT_Y =
        BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960")
    private val BASE_POINT = arrayOf(BASE_POINT_X, BASE_POINT_Y)
}