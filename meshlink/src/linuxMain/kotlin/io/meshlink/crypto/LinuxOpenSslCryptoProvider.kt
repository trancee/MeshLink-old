@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.crypto

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import openssl.EVP_CIPHER_CTX_ctrl
import openssl.EVP_CIPHER_CTX_free
import openssl.EVP_CIPHER_CTX_new
import openssl.EVP_CTRL_AEAD_GET_TAG
import openssl.EVP_CTRL_AEAD_SET_IVLEN
import openssl.EVP_CTRL_AEAD_SET_TAG
import openssl.EVP_DecryptFinal_ex
import openssl.EVP_DecryptInit_ex
import openssl.EVP_DecryptUpdate
import openssl.EVP_Digest
import openssl.EVP_DigestSign
import openssl.EVP_DigestSignInit
import openssl.EVP_DigestVerify
import openssl.EVP_DigestVerifyInit
import openssl.EVP_EncryptFinal_ex
import openssl.EVP_EncryptInit_ex
import openssl.EVP_EncryptUpdate
import openssl.EVP_MD_CTX_free
import openssl.EVP_MD_CTX_new
import openssl.EVP_PKEY
import openssl.EVP_PKEY_CTX_free
import openssl.EVP_PKEY_CTX_new
import openssl.EVP_PKEY_CTX_new_from_name
import openssl.EVP_PKEY_ED25519
import openssl.EVP_PKEY_X25519
import openssl.EVP_PKEY_derive
import openssl.EVP_PKEY_derive_init
import openssl.EVP_PKEY_derive_set_peer
import openssl.EVP_PKEY_free
import openssl.EVP_PKEY_get_raw_private_key
import openssl.EVP_PKEY_get_raw_public_key
import openssl.EVP_PKEY_keygen
import openssl.EVP_PKEY_keygen_init
import openssl.EVP_PKEY_new_raw_private_key
import openssl.EVP_PKEY_new_raw_public_key
import openssl.EVP_chacha20_poly1305
import openssl.EVP_sha256
import platform.posix.size_tVar

/** Reinterpret ByteVar pointer to UByteVar pointer for OpenSSL APIs. */
private fun CPointer<kotlinx.cinterop.ByteVar>.ub(): CPointer<UByteVar> =
    this.reinterpret()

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
 * Linux CryptoProvider backed by OpenSSL 3.x libcrypto via cinterop.
 *
 * Delegates Ed25519, X25519, SHA-256, and ChaCha20-Poly1305 to native C
 * implementations. HKDF uses pure-Kotlin [HkdfSha256] (HMAC-SHA256 is
 * fast and not the bottleneck; the OSSL_PARAM API is complex via cinterop).
 */
internal class LinuxOpenSslCryptoProvider : CryptoProvider {

    override fun generateEd25519KeyPair(): CryptoKeyPair = generateKeyPair("ED25519")
    override fun generateX25519KeyPair(): CryptoKeyPair = generateKeyPair("X25519")

    override fun sign(privateKey: ByteArray, data: ByteArray): ByteArray {
        val pkey = privateKey.usePinned { p ->
            EVP_PKEY_new_raw_private_key(
                EVP_PKEY_ED25519, null, p.addressOf(0).ub(), privateKey.size.toULong(),
            )
        } ?: error("EVP_PKEY_new_raw_private_key(ED25519) failed")
        try {
            val mdCtx = EVP_MD_CTX_new() ?: error("EVP_MD_CTX_new failed")
            try {
                check(EVP_DigestSignInit(mdCtx, null, null, null, pkey) == 1)
                val sig = ByteArray(64)
                memScoped {
                    val sigLen = alloc<size_tVar>()
                    sigLen.value = 64u
                    data.safePinned { dp ->
                        sig.usePinned { sp ->
                            check(
                                EVP_DigestSign(
                                    mdCtx,
                                    sp.addressOf(0).ub(),
                                    sigLen.ptr,
                                    dp.ub(),
                                    data.size.toULong(),
                                ) == 1
                            )
                        }
                    }
                }
                return sig
            } finally {
                EVP_MD_CTX_free(mdCtx)
            }
        } finally {
            EVP_PKEY_free(pkey)
        }
    }

    override fun verify(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean {
        val pkey = publicKey.usePinned { p ->
            EVP_PKEY_new_raw_public_key(
                EVP_PKEY_ED25519, null, p.addressOf(0).ub(), publicKey.size.toULong(),
            )
        } ?: return false
        try {
            val mdCtx = EVP_MD_CTX_new() ?: return false
            try {
                if (EVP_DigestVerifyInit(mdCtx, null, null, null, pkey) != 1) return false
                return signature.usePinned { sp ->
                    data.safePinned { dp ->
                        EVP_DigestVerify(
                            mdCtx,
                            sp.addressOf(0).ub(),
                            signature.size.toULong(),
                            dp.ub(),
                            data.size.toULong(),
                        ) == 1
                    }
                }
            } finally {
                EVP_MD_CTX_free(mdCtx)
            }
        } finally {
            EVP_PKEY_free(pkey)
        }
    }

    override fun x25519SharedSecret(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        val privPkey = privateKey.usePinned { p ->
            EVP_PKEY_new_raw_private_key(EVP_PKEY_X25519, null, p.addressOf(0).ub(), 32u)
        } ?: error("EVP_PKEY_new_raw_private_key(X25519) failed")
        val pubPkey = publicKey.usePinned { p ->
            EVP_PKEY_new_raw_public_key(EVP_PKEY_X25519, null, p.addressOf(0).ub(), 32u)
        } ?: run {
            EVP_PKEY_free(privPkey)
            error("EVP_PKEY_new_raw_public_key(X25519) failed")
        }
        try {
            val ctx = EVP_PKEY_CTX_new(privPkey, null)
                ?: error("EVP_PKEY_CTX_new failed")
            try {
                check(EVP_PKEY_derive_init(ctx) == 1)
                check(EVP_PKEY_derive_set_peer(ctx, pubPkey) == 1)
                val secret = ByteArray(32)
                memScoped {
                    val len = alloc<size_tVar>()
                    len.value = 32u
                    secret.usePinned { sp ->
                        check(EVP_PKEY_derive(ctx, sp.addressOf(0).ub(), len.ptr) == 1)
                    }
                }
                var acc = 0
                for (b in secret) acc = acc or b.toInt()
                require(acc != 0) {
                    "X25519 shared secret is the all-zero value (low-order public key)"
                }
                return secret
            } finally {
                EVP_PKEY_CTX_free(ctx)
            }
        } finally {
            EVP_PKEY_free(privPkey)
            EVP_PKEY_free(pubPkey)
        }
    }

    override fun sha256(data: ByteArray): ByteArray {
        val hash = ByteArray(32)
        memScoped {
            val mdLen = alloc<UIntVar>()
            data.safePinned { dp ->
                hash.usePinned { hp ->
                    check(
                        EVP_Digest(
                            dp,
                            data.size.toULong(),
                            hp.addressOf(0).ub(),
                            mdLen.ptr,
                            EVP_sha256(),
                            null,
                        ) == 1
                    )
                }
            }
        }
        return hash
    }

    override fun aeadEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val ctx = EVP_CIPHER_CTX_new() ?: error("EVP_CIPHER_CTX_new failed")
        try {
            check(EVP_EncryptInit_ex(ctx, EVP_chacha20_poly1305(), null, null, null) == 1)
            check(EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_AEAD_SET_IVLEN, nonce.size, null) == 1)
            key.usePinned { kp ->
                nonce.usePinned { np ->
                    check(
                        EVP_EncryptInit_ex(
                            ctx, null, null, kp.addressOf(0).ub(), np.addressOf(0).ub(),
                        ) == 1
                    )
                }
            }
            if (aad.isNotEmpty()) {
                aad.usePinned { ap ->
                    memScoped {
                        val outl = alloc<IntVar>()
                        check(
                            EVP_EncryptUpdate(ctx, null, outl.ptr, ap.addressOf(0).ub(), aad.size) == 1
                        )
                    }
                }
            }
            val ciphertext = ByteArray(plaintext.size)
            memScoped {
                val outl = alloc<IntVar>()
                if (plaintext.isNotEmpty()) {
                    plaintext.usePinned { pp ->
                        ciphertext.usePinned { cp ->
                            check(
                                EVP_EncryptUpdate(
                                    ctx,
                                    cp.addressOf(0).ub(),
                                    outl.ptr,
                                    pp.addressOf(0).ub(),
                                    plaintext.size,
                                ) == 1
                            )
                        }
                    }
                }
                val finalBuf = ByteArray(16)
                finalBuf.usePinned { fp ->
                    check(EVP_EncryptFinal_ex(ctx, fp.addressOf(0).ub(), outl.ptr) == 1)
                }
            }
            val tag = ByteArray(16)
            tag.usePinned { tp ->
                check(EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_AEAD_GET_TAG, 16, tp.addressOf(0)) == 1)
            }
            return ciphertext + tag
        } finally {
            EVP_CIPHER_CTX_free(ctx)
        }
    }

    override fun aeadDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(ciphertext.size >= 16) { "Ciphertext too short for Poly1305 tag" }
        val ct = ciphertext.copyOfRange(0, ciphertext.size - 16)
        val tag = ciphertext.copyOfRange(ciphertext.size - 16, ciphertext.size)
        val ctx = EVP_CIPHER_CTX_new() ?: error("EVP_CIPHER_CTX_new failed")
        try {
            check(EVP_DecryptInit_ex(ctx, EVP_chacha20_poly1305(), null, null, null) == 1)
            check(EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_AEAD_SET_IVLEN, nonce.size, null) == 1)
            key.usePinned { kp ->
                nonce.usePinned { np ->
                    check(
                        EVP_DecryptInit_ex(
                            ctx, null, null, kp.addressOf(0).ub(), np.addressOf(0).ub(),
                        ) == 1
                    )
                }
            }
            if (aad.isNotEmpty()) {
                aad.usePinned { ap ->
                    memScoped {
                        val outl = alloc<IntVar>()
                        check(
                            EVP_DecryptUpdate(ctx, null, outl.ptr, ap.addressOf(0).ub(), aad.size) == 1
                        )
                    }
                }
            }
            val plaintext = ByteArray(ct.size)
            memScoped {
                val outl = alloc<IntVar>()
                if (ct.isNotEmpty()) {
                    ct.usePinned { ctp ->
                        plaintext.usePinned { pp ->
                            check(
                                EVP_DecryptUpdate(
                                    ctx,
                                    pp.addressOf(0).ub(),
                                    outl.ptr,
                                    ctp.addressOf(0).ub(),
                                    ct.size,
                                ) == 1
                            )
                        }
                    }
                }
                tag.usePinned { tp ->
                    check(
                        EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_AEAD_SET_TAG, 16, tp.addressOf(0)) == 1
                    )
                }
                val finalBuf = ByteArray(16)
                finalBuf.usePinned { fp ->
                    require(EVP_DecryptFinal_ex(ctx, fp.addressOf(0).ub(), outl.ptr) == 1) {
                        "AEAD authentication failed"
                    }
                }
            }
            return plaintext
        } finally {
            EVP_CIPHER_CTX_free(ctx)
        }
    }

    override fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray = HkdfSha256.derive(ikm, salt, info, length)

    private fun generateKeyPair(algorithm: String): CryptoKeyPair = memScoped {
        val ctx = EVP_PKEY_CTX_new_from_name(null, algorithm, null)
            ?: error("EVP_PKEY_CTX_new_from_name($algorithm) failed")
        try {
            check(EVP_PKEY_keygen_init(ctx) == 1)
            val pkeyPtr = alloc<CPointerVar<EVP_PKEY>>()
            check(EVP_PKEY_keygen(ctx, pkeyPtr.ptr) == 1)
            val pkey = pkeyPtr.value ?: error("EVP_PKEY_keygen returned null")
            try {
                val pub = ByteArray(32)
                val priv = ByteArray(32)
                val pubLen = alloc<size_tVar>()
                pubLen.value = 32u
                val privLen = alloc<size_tVar>()
                privLen.value = 32u
                pub.usePinned { pp ->
                    check(
                        EVP_PKEY_get_raw_public_key(pkey, pp.addressOf(0).ub(), pubLen.ptr) == 1
                    )
                }
                priv.usePinned { pp ->
                    check(
                        EVP_PKEY_get_raw_private_key(pkey, pp.addressOf(0).ub(), privLen.ptr) == 1
                    )
                }
                CryptoKeyPair(publicKey = pub, privateKey = priv)
            } finally {
                EVP_PKEY_free(pkey)
            }
        } finally {
            EVP_PKEY_CTX_free(ctx)
        }
    }
}
