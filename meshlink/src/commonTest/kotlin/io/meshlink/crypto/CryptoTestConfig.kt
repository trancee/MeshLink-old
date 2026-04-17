package io.meshlink.crypto

/**
 * Number of iterations for crypto property/fuzz tests.
 *
 * JVM uses hardware-accelerated JCA crypto (Ed25519/X25519 via native C),
 * so 200 iterations complete in seconds. Kotlin/Native uses the pure-Kotlin
 * implementation ([PureKotlinCryptoProvider]) which is ~100x slower for
 * Ed25519 operations — 200 iterations would take 7+ minutes per test method,
 * exceeding CI timeout limits.
 *
 * JVM default: 200 (overridable via `-Pmeshlink.test.iterations=N`).
 * Native default: 10 (sufficient to validate algebraic properties).
 */
expect fun cryptoTestIterations(): Int
