package spider.chat.domain

// Проверка подписи автора над каноническими байтами конверта (C1, wire-spec §4).
// Реализация — на границе ядра: uniffi-бинарь spider-crypto (A2) верифицирует
// Ed25519. Доменный слой зависит только от этого интерфейса, поэтому кодек и
// дедуп тестируются на jvmTest без нативной сборки.
fun interface SignatureVerifier {
    // authorKey — 32 байта, message — канонические байты полей 1–9,
    // signature — 64 байта из конверта.
    fun verify(authorKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}