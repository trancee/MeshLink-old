package io.meshlink.crypto

/**
 * Returns an [AppleCryptoKitProvider] backed by Apple CryptoKit
 * (hardware-accelerated Curve25519, ChaChaPoly, SHA256, HKDF).
 *
 * CryptoKit is available on all supported Apple platforms
 * (iOS 14+, macOS 11+).
 */
actual fun CryptoProvider(): CryptoProvider = AppleCryptoKitProvider()
