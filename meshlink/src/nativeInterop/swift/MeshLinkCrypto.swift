// MeshLinkCrypto.swift
// Swift bridge exposing CryptoKit operations as C-callable functions
// for Kotlin/Native cinterop.
//
// All functions use @_cdecl to export with C calling convention.
// Memory is managed by the caller (Kotlin) — Swift only reads/writes
// to provided buffers.

import CryptoKit
import Foundation

// MARK: - Ed25519

@_cdecl("meshlink_ed25519_generate")
func meshlink_ed25519_generate(
    _ pubOut: UnsafeMutablePointer<UInt8>,
    _ privOut: UnsafeMutablePointer<UInt8>
) -> Int32 {
    let privateKey = Curve25519.Signing.PrivateKey()
    let pubBytes = privateKey.publicKey.rawRepresentation
    let privBytes = privateKey.rawRepresentation
    guard pubBytes.count == 32, privBytes.count == 32 else { return -1 }
    pubBytes.copyBytes(to: pubOut, count: 32)
    privBytes.copyBytes(to: privOut, count: 32)
    return 0
}

@_cdecl("meshlink_ed25519_sign")
func meshlink_ed25519_sign(
    _ privKey: UnsafePointer<UInt8>,
    _ message: UnsafePointer<UInt8>,
    _ messageLen: Int32,
    _ sigOut: UnsafeMutablePointer<UInt8>
) -> Int32 {
    do {
        let privData = Data(bytes: privKey, count: 32)
        let privateKey = try Curve25519.Signing.PrivateKey(rawRepresentation: privData)
        let msgData = Data(bytes: message, count: Int(messageLen))
        let signature = try privateKey.signature(for: msgData)
        guard signature.count == 64 else { return -1 }
        signature.copyBytes(to: sigOut, count: 64)
        return 0
    } catch {
        return -1
    }
}

@_cdecl("meshlink_ed25519_verify")
func meshlink_ed25519_verify(
    _ pubKey: UnsafePointer<UInt8>,
    _ message: UnsafePointer<UInt8>,
    _ messageLen: Int32,
    _ signature: UnsafePointer<UInt8>
) -> Int32 {
    do {
        let pubData = Data(bytes: pubKey, count: 32)
        let publicKey = try Curve25519.Signing.PublicKey(rawRepresentation: pubData)
        let msgData = Data(bytes: message, count: Int(messageLen))
        let sigData = Data(bytes: signature, count: 64)
        return publicKey.isValidSignature(sigData, for: msgData) ? 1 : 0
    } catch {
        return -1
    }
}

// MARK: - X25519

@_cdecl("meshlink_x25519_generate")
func meshlink_x25519_generate(
    _ pubOut: UnsafeMutablePointer<UInt8>,
    _ privOut: UnsafeMutablePointer<UInt8>
) -> Int32 {
    let privateKey = Curve25519.KeyAgreement.PrivateKey()
    let pubBytes = privateKey.publicKey.rawRepresentation
    let privBytes = privateKey.rawRepresentation
    guard pubBytes.count == 32, privBytes.count == 32 else { return -1 }
    pubBytes.copyBytes(to: pubOut, count: 32)
    privBytes.copyBytes(to: privOut, count: 32)
    return 0
}

/// Compute X25519 shared secret (raw Diffie-Hellman output).
/// Returns 0 on success, -1 on failure, -2 on all-zero result (RFC 7748 §6.1).
@_cdecl("meshlink_x25519_shared_secret")
func meshlink_x25519_shared_secret(
    _ privKey: UnsafePointer<UInt8>,
    _ pubKey: UnsafePointer<UInt8>,
    _ secretOut: UnsafeMutablePointer<UInt8>
) -> Int32 {
    do {
        let privData = Data(bytes: privKey, count: 32)
        let pubData = Data(bytes: pubKey, count: 32)
        let privateKey = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: privData)
        let publicKey = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: pubData)
        let sharedSecret = try privateKey.sharedSecretFromKeyAgreement(with: publicKey)

        // Extract raw bytes from SharedSecret via withUnsafeBytes
        // (SharedSecret conforms to ContiguousBytes).
        var isZero = true
        sharedSecret.withUnsafeBytes { buffer in
            guard buffer.count == 32 else { return }
            buffer.copyBytes(to: UnsafeMutableRawBufferPointer(
                start: secretOut, count: 32
            ))
            // Security: check for all-zero shared secret (RFC 7748 §6.1)
            for byte in buffer {
                if byte != 0 { isZero = false; break }
            }
        }
        return isZero ? -2 : 0
    } catch {
        return -1
    }
}

// MARK: - ChaCha20-Poly1305

/// Encrypt with ChaCha20-Poly1305 AEAD.
/// Output format: ciphertext || 16-byte tag (matching MeshLink wire convention).
/// Returns output length (plaintext_len + 16) on success, -1 on failure.
@_cdecl("meshlink_chacha20_seal")
func meshlink_chacha20_seal(
    _ key: UnsafePointer<UInt8>,
    _ nonce: UnsafePointer<UInt8>,
    _ plaintext: UnsafePointer<UInt8>,
    _ plaintextLen: Int32,
    _ aad: UnsafePointer<UInt8>,
    _ aadLen: Int32,
    _ out: UnsafeMutablePointer<UInt8>
) -> Int32 {
    do {
        let symmetricKey = SymmetricKey(data: Data(bytes: key, count: 32))
        let nonceValue = try ChaChaPoly.Nonce(data: Data(bytes: nonce, count: 12))
        let ptData = Data(bytes: plaintext, count: Int(plaintextLen))
        let aadData = Data(bytes: aad, count: Int(aadLen))

        let sealedBox = try ChaChaPoly.seal(ptData, using: symmetricKey,
                                            nonce: nonceValue,
                                            authenticating: aadData)

        // Copy ciphertext then tag (matches PureKotlin layout)
        let ct = sealedBox.ciphertext
        let tag = sealedBox.tag
        ct.copyBytes(to: out, count: ct.count)
        tag.copyBytes(to: out.advanced(by: ct.count), count: tag.count)
        return Int32(ct.count + tag.count)
    } catch {
        return -1
    }
}

/// Decrypt ChaCha20-Poly1305 AEAD.
/// Input format: ciphertext || 16-byte tag.
/// Returns plaintext length on success, -1 on failure.
@_cdecl("meshlink_chacha20_open")
func meshlink_chacha20_open(
    _ key: UnsafePointer<UInt8>,
    _ nonce: UnsafePointer<UInt8>,
    _ ciphertextAndTag: UnsafePointer<UInt8>,
    _ ctLen: Int32,
    _ aad: UnsafePointer<UInt8>,
    _ aadLen: Int32,
    _ out: UnsafeMutablePointer<UInt8>
) -> Int32 {
    do {
        let totalLen = Int(ctLen)
        guard totalLen >= 16 else { return -1 }
        let payloadLen = totalLen - 16

        let symmetricKey = SymmetricKey(data: Data(bytes: key, count: 32))
        let nonceValue = try ChaChaPoly.Nonce(data: Data(bytes: nonce, count: 12))
        let ctData = Data(bytes: ciphertextAndTag, count: payloadLen)
        let tagData = Data(bytes: ciphertextAndTag.advanced(by: payloadLen), count: 16)
        let aadData = Data(bytes: aad, count: Int(aadLen))

        let sealedBox = try ChaChaPoly.SealedBox(
            nonce: nonceValue, ciphertext: ctData, tag: tagData
        )
        let plaintext = try ChaChaPoly.open(sealedBox, using: symmetricKey,
                                            authenticating: aadData)
        plaintext.copyBytes(to: out, count: plaintext.count)
        return Int32(plaintext.count)
    } catch {
        return -1
    }
}

// MARK: - SHA-256

@_cdecl("meshlink_sha256")
func meshlink_sha256(
    _ data: UnsafePointer<UInt8>,
    _ dataLen: Int32,
    _ hashOut: UnsafeMutablePointer<UInt8>
) {
    let input = Data(bytes: data, count: Int(dataLen))
    let digest = SHA256.hash(data: input)
    _ = digest.withUnsafeBytes { buffer in
        buffer.copyBytes(to: UnsafeMutableRawBufferPointer(
            start: hashOut, count: 32
        ))
    }
}

// MARK: - HKDF-SHA256

/// Derive key material using HKDF-SHA256.
/// Returns 0 on success, -1 on failure.
@_cdecl("meshlink_hkdf_sha256")
func meshlink_hkdf_sha256(
    _ ikm: UnsafePointer<UInt8>,
    _ ikmLen: Int32,
    _ salt: UnsafePointer<UInt8>,
    _ saltLen: Int32,
    _ info: UnsafePointer<UInt8>,
    _ infoLen: Int32,
    _ outputLen: Int32,
    _ out: UnsafeMutablePointer<UInt8>
) -> Int32 {
    let ikmData = SymmetricKey(data: Data(bytes: ikm, count: Int(ikmLen)))
    let saltData = Data(bytes: salt, count: Int(saltLen))
    let infoData = Data(bytes: info, count: Int(infoLen))
    let outLen = Int(outputLen)

    let derivedKey = HKDF<SHA256>.deriveKey(
        inputKeyMaterial: ikmData,
        salt: saltData,
        info: infoData,
        outputByteCount: outLen
    )
    _ = derivedKey.withUnsafeBytes { buffer in
        buffer.copyBytes(to: UnsafeMutableRawBufferPointer(
            start: out, count: outLen
        ))
    }
    return 0
}
