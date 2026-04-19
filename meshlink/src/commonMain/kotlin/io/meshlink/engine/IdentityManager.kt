package io.meshlink.engine

import io.meshlink.crypto.CryptoProvider
import io.meshlink.crypto.PersistedTrustStore
import io.meshlink.crypto.SecurityEngine
import io.meshlink.crypto.TrustMode
import io.meshlink.crypto.TrustStore
import io.meshlink.crypto.VerifyResult
import io.meshlink.storage.SecureStorage
import io.meshlink.util.zeroize
import io.meshlink.wire.AdvertisementCodec
import io.meshlink.wire.RotationAnnouncement

/**
 * Owns identity and trust operations: key accessors, fingerprint
 * computation, identity rotation, key re-pinning, trust verification,
 * and advertisement payload encoding.
 *
 * Does NOT own [SecurityEngine] — it is shared with [MeshEngine]
 * for E2E encryption. IdentityManager calls SecurityEngine methods
 * but does not create or manage its lifecycle.
 */
internal class IdentityManager(
    private val securityEngine: SecurityEngine?,
    private val crypto: CryptoProvider?,
    trustMode: TrustMode,
    secureStorage: SecureStorage?,
    externalTrustStore: io.meshlink.crypto.TrustStore? = null,
    private val peerPublicKey: (peerIdHex: String) -> ByteArray?,
) {
    private val effectiveTrustStore: Any? = when {
        externalTrustStore != null -> externalTrustStore
        crypto != null && secureStorage != null -> PersistedTrustStore(trustMode, secureStorage)
        crypto != null -> io.meshlink.crypto.TrustStore(trustMode)
        else -> null
    }

    // ── Key accessors ───────────────────────────────────────────

    val localPublicKey: ByteArray? get() = securityEngine?.localPublicKey
    val broadcastPublicKey: ByteArray? get() = securityEngine?.localBroadcastPublicKey

    // ── Fingerprint ─────────────────────────────────────────────

    fun peerFingerprint(peerIdHex: String): String? {
        val localKey = localPublicKey ?: return null
        val peerKey = peerPublicKey(peerIdHex) ?: return null
        val c = crypto ?: return null

        val cmp = localKey.zip(peerKey).map { (a, b) -> (a.toInt() and 0xFF) - (b.toInt() and 0xFF) }
            .firstOrNull { it != 0 } ?: 0
        val (first, second) = if (cmp <= 0) localKey to peerKey else peerKey to localKey
        val hash = c.sha256(first + second)
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            val value = hash[i].toInt() and 0xFF
            sb.append((value % 100).toString().padStart(2, '0'))
        }
        return sb.toString()
    }

    // ── Trust verification ──────────────────────────────────────

    fun verifyTrust(peerId: String, publicKey: ByteArray): VerifyResult = when (val ts = effectiveTrustStore) {
        is PersistedTrustStore -> ts.verify(peerId, publicKey)
        is TrustStore -> ts.verify(peerId, publicKey)
        else -> VerifyResult.FirstSeen
    }

    // ── Key re-pinning ──────────────────────────────────────────

    fun repinKey(peerIdHex: String): Result<Unit> {
        val ts = effectiveTrustStore
            ?: return Result.failure(IllegalStateException("Crypto not enabled — no trust store"))
        val publicKey = peerPublicKey(peerIdHex)
            ?: return Result.failure(IllegalStateException("Unknown peer: $peerIdHex"))
        when (ts) {
            is PersistedTrustStore -> ts.repin(peerIdHex, publicKey)
            is TrustStore -> ts.repin(peerIdHex, publicKey)
            else -> return Result.failure(IllegalStateException("No trust store"))
        }
        return Result.success(Unit)
    }

    // ── Identity rotation ───────────────────────────────────────

    /**
     * Rotate the local identity and return the signed announcement frame.
     * The caller is responsible for broadcasting the announcement to peers.
     */
    fun rotateIdentity(clock: () -> Long): Result<ByteArray> {
        val se = securityEngine ?: return Result.failure(IllegalStateException("Crypto not enabled"))
        val c = crypto ?: return Result.failure(IllegalStateException("Crypto not enabled"))

        val rotation = se.rotateIdentity()

        val timestampMillis = clock().toULong()
        val signable = RotationAnnouncement.buildSignablePayload(
            oldX25519Key = rotation.oldX25519PublicKey,
            newX25519Key = rotation.newX25519PublicKey,
            oldEd25519Key = rotation.oldEd25519PublicKey,
            newEd25519Key = rotation.newEd25519PublicKey,
            timestampMillis = timestampMillis,
        )
        val signature = c.sign(rotation.oldEd25519PrivateKey, signable)
        rotation.oldEd25519PrivateKey.zeroize()

        val announcement = RotationAnnouncement.encode(
            oldX25519Key = rotation.oldX25519PublicKey,
            newX25519Key = rotation.newX25519PublicKey,
            oldEd25519Key = rotation.oldEd25519PublicKey,
            newEd25519Key = rotation.newEd25519PublicKey,
            timestampMillis = timestampMillis,
            signature = signature,
        )

        return Result.success(announcement)
    }

    // ── Advertisement payload ───────────────────────────────────

    fun localPublicKeyHash(): ByteArray =
        securityEngine?.let { se -> crypto?.sha256(se.localPublicKey) } ?: ByteArray(AdvertisementCodec.KEY_HASH_SIZE)

    fun encodeAdvertisementPayload(
        versionMajor: Int,
        versionMinor: Int,
        powerModeOrdinal: Int,
        appId: String?,
        l2capEnabled: Boolean,
        l2capPsm: Int,
    ): ByteArray {
        val keyHash = localPublicKeyHash()
        return AdvertisementCodec.encode(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            powerMode = powerModeOrdinal,
            publicKeyHash = keyHash,
            meshHash = AdvertisementCodec.meshHash(appId),
            l2capPsm = if (l2capEnabled) l2capPsm else 0,
        )
    }
}
