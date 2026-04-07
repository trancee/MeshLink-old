@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.crypto

import apple_crypto.meshlink_chacha20_open
import apple_crypto.meshlink_chacha20_seal
import apple_crypto.meshlink_ed25519_generate
import apple_crypto.meshlink_ed25519_sign
import apple_crypto.meshlink_ed25519_verify
import apple_crypto.meshlink_hkdf_sha256
import apple_crypto.meshlink_sha256
import apple_crypto.meshlink_x25519_generate
import apple_crypto.meshlink_x25519_shared_secret
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned

// Sentinel byte used when pinning empty arrays — prevents addressOf(0)
// on a zero-length array (which throws ArrayIndexOutOfBoundsException
// on Kotlin/Native). The C function receives length=0 so the pointer
// is never dereferenced.
private val SENTINEL = ByteArray(1)

/**
 * Pin [this] byte array and provide a C-compatible pointer.
 * Empty arrays use a 1-byte [SENTINEL] so that [addressOf] is valid;
 * the caller passes the real length (0) to the C function.
 */
private inline fun <R> ByteArray.safePinned(
    block: (CPointer<kotlinx.cinterop.ByteVar>) -> R,
): R {
    val arr = if (isEmpty()) SENTINEL else this
    return arr.usePinned { pinned -> block(pinned.addressOf(0)) }
}

/**
 * Apple CryptoKit-backed [CryptoProvider] via a Swift static library bridge.
 *
 * Provides hardware-accelerated implementations of:
 * - Ed25519 signing/verification (Curve25519.Signing)
 * - X25519 key agreement (Curve25519.KeyAgreement)
 * - ChaCha20-Poly1305 AEAD (ChaChaPoly)
 * - SHA-256 hashing (SHA256)
 * - HKDF-SHA256 key derivation (HKDF<SHA256>)
 *
 * All operations delegate to CryptoKit through C-callable `@_cdecl` functions
 * defined in `MeshLinkCrypto.swift`, linked as a static library.
 */
internal class AppleCryptoKitProvider : CryptoProvider {

    override fun generateEd25519KeyPair(): CryptoKeyPair {
        val pub = ByteArray(ED25519_KEY_SIZE)
        val priv = ByteArray(ED25519_KEY_SIZE)
        val result = pub.safePinned { pubPtr ->
            priv.safePinned { privPtr ->
                meshlink_ed25519_generate(
                    pubPtr.reinterpret(),
                    privPtr.reinterpret(),
                )
            }
        }
        check(result == 0) { "CryptoKit Ed25519 key generation failed" }
        return CryptoKeyPair(pub, priv)
    }

    override fun sign(privateKey: ByteArray, data: ByteArray): ByteArray {
        require(privateKey.size == ED25519_KEY_SIZE) {
            "Ed25519 private key must be $ED25519_KEY_SIZE bytes, got ${privateKey.size}"
        }
        val signature = ByteArray(ED25519_SIGNATURE_SIZE)
        val result = privateKey.safePinned { privPtr ->
            data.safePinned { dataPtr ->
                signature.safePinned { sigPtr ->
                    meshlink_ed25519_sign(
                        privPtr.reinterpret(),
                        dataPtr.reinterpret(),
                        data.size,
                        sigPtr.reinterpret(),
                    )
                }
            }
        }
        check(result == 0) { "CryptoKit Ed25519 signing failed" }
        return signature
    }

    override fun verify(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != ED25519_KEY_SIZE || signature.size != ED25519_SIGNATURE_SIZE) {
            return false
        }
        val result = publicKey.safePinned { pubPtr ->
            data.safePinned { dataPtr ->
                signature.safePinned { sigPtr ->
                    meshlink_ed25519_verify(
                        pubPtr.reinterpret(),
                        dataPtr.reinterpret(),
                        data.size,
                        sigPtr.reinterpret(),
                    )
                }
            }
        }
        // 1 = valid, 0 = invalid, -1 = error (treat as invalid)
        return result == 1
    }

    override fun generateX25519KeyPair(): CryptoKeyPair {
        val pub = ByteArray(X25519_KEY_SIZE)
        val priv = ByteArray(X25519_KEY_SIZE)
        val result = pub.safePinned { pubPtr ->
            priv.safePinned { privPtr ->
                meshlink_x25519_generate(
                    pubPtr.reinterpret(),
                    privPtr.reinterpret(),
                )
            }
        }
        check(result == 0) { "CryptoKit X25519 key generation failed" }
        return CryptoKeyPair(pub, priv)
    }

    override fun x25519SharedSecret(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        require(privateKey.size == X25519_KEY_SIZE) {
            "X25519 private key must be $X25519_KEY_SIZE bytes, got ${privateKey.size}"
        }
        require(publicKey.size == X25519_KEY_SIZE) {
            "X25519 public key must be $X25519_KEY_SIZE bytes, got ${publicKey.size}"
        }
        val secret = ByteArray(X25519_KEY_SIZE)
        val result = privateKey.safePinned { privPtr ->
            publicKey.safePinned { pubPtr ->
                secret.safePinned { secretPtr ->
                    meshlink_x25519_shared_secret(
                        privPtr.reinterpret(),
                        pubPtr.reinterpret(),
                        secretPtr.reinterpret(),
                    )
                }
            }
        }
        // Security: reject all-zero shared secret (RFC 7748 §6.1, design.md R1)
        require(result != -2) {
            "X25519 shared secret is the all-zero value (low-order public key)"
        }
        check(result == 0) { "CryptoKit X25519 shared secret computation failed" }
        return secret
    }

    override fun aeadEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        require(key.size == AEAD_KEY_SIZE) { "Key must be $AEAD_KEY_SIZE bytes" }
        require(nonce.size == AEAD_NONCE_SIZE) { "Nonce must be $AEAD_NONCE_SIZE bytes" }
        // Output: ciphertext (same length as plaintext) + 16-byte tag
        val out = ByteArray(plaintext.size + AEAD_TAG_SIZE)
        val result = key.safePinned { keyPtr ->
            nonce.safePinned { noncePtr ->
                plaintext.safePinned { ptPtr ->
                    aad.safePinned { aadPtr ->
                        out.safePinned { outPtr ->
                            meshlink_chacha20_seal(
                                keyPtr.reinterpret(),
                                noncePtr.reinterpret(),
                                ptPtr.reinterpret(),
                                plaintext.size,
                                aadPtr.reinterpret(),
                                aad.size,
                                outPtr.reinterpret(),
                            )
                        }
                    }
                }
            }
        }
        check(result == plaintext.size + AEAD_TAG_SIZE) {
            "CryptoKit ChaCha20-Poly1305 seal failed (result=$result)"
        }
        return out
    }

    override fun aeadDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        require(key.size == AEAD_KEY_SIZE) { "Key must be $AEAD_KEY_SIZE bytes" }
        require(nonce.size == AEAD_NONCE_SIZE) { "Nonce must be $AEAD_NONCE_SIZE bytes" }
        require(ciphertext.size >= AEAD_TAG_SIZE) { "Ciphertext too short for auth tag" }
        val plaintextLen = ciphertext.size - AEAD_TAG_SIZE
        val out = ByteArray(plaintextLen)
        val result = key.safePinned { keyPtr ->
            nonce.safePinned { noncePtr ->
                ciphertext.safePinned { ctPtr ->
                    aad.safePinned { aadPtr ->
                        out.safePinned { outPtr ->
                            meshlink_chacha20_open(
                                keyPtr.reinterpret(),
                                noncePtr.reinterpret(),
                                ctPtr.reinterpret(),
                                ciphertext.size,
                                aadPtr.reinterpret(),
                                aad.size,
                                outPtr.reinterpret(),
                            )
                        }
                    }
                }
            }
        }
        if (result < 0) {
            throw IllegalArgumentException("CryptoKit ChaCha20-Poly1305 open failed: authentication error")
        }
        return out
    }

    override fun sha256(data: ByteArray): ByteArray {
        val hash = ByteArray(SHA256_HASH_SIZE)
        data.safePinned { dataPtr ->
            hash.safePinned { hashPtr ->
                meshlink_sha256(
                    dataPtr.reinterpret(),
                    data.size,
                    hashPtr.reinterpret(),
                )
            }
        }
        return hash
    }

    override fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length > 0) { "HKDF output length must be positive" }
        val out = ByteArray(length)
        val result = ikm.safePinned { ikmPtr ->
            salt.safePinned { saltPtr ->
                info.safePinned { infoPtr ->
                    out.safePinned { outPtr ->
                        meshlink_hkdf_sha256(
                            ikmPtr.reinterpret(),
                            ikm.size,
                            saltPtr.reinterpret(),
                            salt.size,
                            infoPtr.reinterpret(),
                            info.size,
                            length,
                            outPtr.reinterpret(),
                        )
                    }
                }
            }
        }
        check(result == 0) { "CryptoKit HKDF-SHA256 derivation failed" }
        return out
    }

    private companion object {
        const val ED25519_KEY_SIZE = 32
        const val ED25519_SIGNATURE_SIZE = 64
        const val X25519_KEY_SIZE = 32
        const val AEAD_KEY_SIZE = 32
        const val AEAD_NONCE_SIZE = 12
        const val AEAD_TAG_SIZE = 16
        const val SHA256_HASH_SIZE = 32
    }
}
