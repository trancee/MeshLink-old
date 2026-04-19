package io.meshlink.util

/**
 * Constant-time byte array comparison to prevent timing side-channel attacks.
 *
 * Unlike [ByteArray.contentEquals], this function always examines every byte,
 * preventing an attacker from learning how many leading bytes match.
 * Use for all security-sensitive comparisons (AEAD tags, signatures, keys).
 *
 * Note: The length comparison on the first line is NOT constant-time — it
 * reveals whether two values have the same length. This is acceptable because
 * all callers in MeshLink compare fixed-size cryptographic values (32-byte
 * keys, 64-byte signatures, 16-byte AEAD tags). If variable-length
 * constant-time comparison is ever needed, this function must be revised
 * to pad and compare in fixed time regardless of input lengths.
 */
internal fun ByteArray.constantTimeEquals(other: ByteArray): Boolean {
    if (size != other.size) return false
    var acc = 0
    for (i in indices) acc = acc or (this[i].toInt() xor other[i].toInt())
    return acc == 0
}
