package spider.chat.domain

// Таксономия ошибок ядра (C7). Единый sealed interface для обеих платформ.
// Числовой код — канонический идентификатор на границе uniffi (C5).
sealed interface CoreError {
    val code: Int
    val message: String

    object Transport {
        data class NoRoute(override val message: String) : CoreError {
            override val code: Int = 0x0101
        }
        data class HolePunchFailed(override val message: String) : CoreError {
            override val code: Int = 0x0102
        }
        data class RelayFallback(override val message: String) : CoreError {
            override val code: Int = 0x0103
        }
        data class Timeout(override val message: String) : CoreError {
            override val code: Int = 0x0104
        }
    }

    object Protocol {
        data class BadEnvelope(override val message: String) : CoreError {
            override val code: Int = 0x0201
        }
        data class BadSignature(override val message: String) : CoreError {
            override val code: Int = 0x0202
        }
        data class ReplayDetected(override val message: String) : CoreError {
            override val code: Int = 0x0203
        }
        data class UnknownVersion(override val message: String) : CoreError {
            override val code: Int = 0x0204
        }
        data class UnknownType(override val message: String) : CoreError {
            override val code: Int = 0x0205
        }
    }

    object Crypto {
        data class HandshakeFailed(override val message: String) : CoreError {
            override val code: Int = 0x0301
        }
        data class DecryptFailed(override val message: String) : CoreError {
            override val code: Int = 0x0302
        }
        data class IdentityMismatch(override val message: String) : CoreError {
            override val code: Int = 0x0303
        }
    }

    object Storage {
        data class MigrationFailed(override val message: String) : CoreError {
            override val code: Int = 0x0401
        }
        data class CorruptionDetected(override val message: String) : CoreError {
            override val code: Int = 0x0402
        }
    }

    companion object {
        // Декодирует числовой код из uniffi в enum-вариант (паритет с Rust).
        fun fromCode(code: Int): CoreError? = when {
            code in 0x0101..0x0104 -> when (code) {
                0x0101 -> CoreError.Transport.NoRoute("")
                0x0102 -> CoreError.Transport.HolePunchFailed("")
                0x0103 -> CoreError.Transport.RelayFallback("")
                0x0104 -> CoreError.Transport.Timeout("")
                else -> null
            }
            code in 0x0201..0x0205 -> when (code) {
                0x0201 -> CoreError.Protocol.BadEnvelope("")
                0x0202 -> CoreError.Protocol.BadSignature("")
                0x0203 -> CoreError.Protocol.ReplayDetected("")
                0x0204 -> CoreError.Protocol.UnknownVersion("")
                0x0205 -> CoreError.Protocol.UnknownType("")
                else -> null
            }
            code in 0x0301..0x0303 -> when (code) {
                0x0301 -> CoreError.Crypto.HandshakeFailed("")
                0x0302 -> CoreError.Crypto.DecryptFailed("")
                0x0303 -> CoreError.Crypto.IdentityMismatch("")
                else -> null
            }
            code in 0x0401..0x0402 -> when (code) {
                0x0401 -> CoreError.Storage.MigrationFailed("")
                0x0402 -> CoreError.Storage.CorruptionDetected("")
                else -> null
            }
            else -> null
        }
    }
}
