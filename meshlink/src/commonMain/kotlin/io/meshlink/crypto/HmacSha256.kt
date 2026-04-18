package io.meshlink.crypto

/**
 * HMAC-SHA-256 (RFC 2104).
 * Optimized to use streaming SHA-256 and eliminate large concatenation arrays.
 */
internal object HmacSha256 {

    private const val BLOCK_SIZE = 64

    fun mac(key: ByteArray, data: ByteArray): ByteArray {
        // If key is longer than block size, hash it first
        val k = if (key.size > BLOCK_SIZE) Sha256.hash(key) else key

        // Pad key to block size
        val paddedKey = ByteArray(BLOCK_SIZE)
        k.copyInto(paddedKey)

        val ipad = ByteArray(BLOCK_SIZE) { (paddedKey[it].toInt() xor 0x36).toByte() }
        val opad = ByteArray(BLOCK_SIZE) { (paddedKey[it].toInt() xor 0x5c).toByte() }

        // inner = SHA-256(ipad || data) using streaming API
        val innerDigest = Sha256.Digest()
        innerDigest.update(ipad)
        innerDigest.update(data)
        val inner = innerDigest.finish()

        // HMAC = SHA-256(opad || inner) using streaming API
        val outerDigest = Sha256.Digest()
        outerDigest.update(opad)
        outerDigest.update(inner)
        return outerDigest.finish()
    }
}
