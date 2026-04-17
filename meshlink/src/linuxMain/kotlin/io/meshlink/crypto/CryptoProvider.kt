package io.meshlink.crypto

// Linux uses OpenSSL libcrypto via cinterop for hardware-accelerated
// Ed25519, X25519, SHA-256, and ChaCha20-Poly1305. HKDF uses the
// pure-Kotlin implementation (HMAC-SHA256 is fast, not a bottleneck).
actual fun CryptoProvider(): CryptoProvider = LinuxOpenSslCryptoProvider()
