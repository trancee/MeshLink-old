package io.meshlink.storage

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * File-based [SecureStorage] for JVM/Desktop that encrypts values with
 * AES-256-GCM before writing them to disk.
 *
 * Each key-value pair is stored as a separate file under [storageDir]:
 *   `<hex-encoded-key>.dat` = `[12-byte IV][ciphertext+tag]`
 *
 * A 256-bit master key is generated on first use and stored in
 * `master.key` within [storageDir]. The master key file itself is NOT
 * encrypted (the OS filesystem permissions are the trust boundary).
 * For production deployments requiring hardware-backed key protection,
 * consumers should provide a custom [SecureStorage] implementation
 * using Java KeyStore or a platform HSM.
 *
 * @param storageDir Directory for encrypted files. Created if absent.
 */
class JvmFileSecureStorage(
    private val storageDir: File = File(System.getProperty("user.home"), ".meshlink"),
) : SecureStorage {

    private val masterKey: SecretKey

    init {
        storageDir.mkdirs()
        masterKey = loadOrCreateMasterKey()
    }

    override fun put(key: String, value: ByteArray) {
        val iv = ByteArray(GCM_IV_SIZE).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(value)
        fileForKey(key).writeBytes(iv + ciphertext)
    }

    override fun get(key: String): ByteArray? {
        val file = fileForKey(key)
        if (!file.exists()) return null
        val data = file.readBytes()
        if (data.size < GCM_IV_SIZE) return null
        val iv = data.copyOfRange(0, GCM_IV_SIZE)
        val ciphertext = data.copyOfRange(GCM_IV_SIZE, data.size)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    override fun delete(key: String) {
        fileForKey(key).delete()
    }

    override fun clear() {
        storageDir.listFiles()
            ?.filter { it.name.endsWith(".dat") }
            ?.forEach { it.delete() }
    }

    override fun size(): Int =
        storageDir.listFiles()?.count { it.name.endsWith(".dat") } ?: 0

    // ── Private helpers ─────────────────────────────────────────

    private fun fileForKey(key: String): File =
        File(storageDir, key.encodeToByteArray().toHexString() + ".dat")

    private fun loadOrCreateMasterKey(): SecretKey {
        val keyFile = File(storageDir, MASTER_KEY_FILE)
        return if (keyFile.exists()) {
            SecretKeySpec(keyFile.readBytes(), AES)
        } else {
            val keyBytes = ByteArray(AES_KEY_SIZE).also { SecureRandom().nextBytes(it) }
            // FIND-03: Create the file with owner-only permissions BEFORE writing
            // the key bytes. The old pattern (writeBytes then setPosixFilePermissions)
            // had a TOCTOU window where the key file was world-readable.
            try {
                Files.createFile(
                    keyFile.toPath(),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                )
                Files.write(keyFile.toPath(), keyBytes)
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystem (e.g. Windows) — write then best-effort permission restriction
                keyFile.writeBytes(keyBytes)
                keyFile.setReadable(false, false) // remove read for everyone
                keyFile.setWritable(false, false) // remove write for everyone
                keyFile.setReadable(true, true) // owner read
                keyFile.setWritable(true, true) // owner write
            }
            // Security: zeroize raw key material after wrapping (R3)
            val key = SecretKeySpec(keyBytes.copyOf(), AES)
            keyBytes.fill(0)
            key
        }
    }

    private fun ByteArray.toHexString(): String =
        joinToString("") { "%02x".format(it) }

    companion object {
        private const val AES = "AES"
        private const val AES_GCM = "AES/GCM/NoPadding"
        private const val AES_KEY_SIZE = 32
        private const val GCM_IV_SIZE = 12
        private const val GCM_TAG_BITS = 128
        private const val MASTER_KEY_FILE = "master.key"
    }
}
