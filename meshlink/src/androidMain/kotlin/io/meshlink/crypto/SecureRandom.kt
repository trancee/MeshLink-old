@file:JvmName("MeshLinkSecureRandom")

package io.meshlink.crypto

private val rng = java.security.SecureRandom()

actual fun secureRandomBytes(size: Int): ByteArray {
    val bytes = ByteArray(size)
    rng.nextBytes(bytes)
    return bytes
}
