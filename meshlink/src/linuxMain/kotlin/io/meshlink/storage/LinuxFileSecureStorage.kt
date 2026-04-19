@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.meshlink.storage

import io.meshlink.crypto.ChaCha20Poly1305
import io.meshlink.crypto.secureRandomBytes
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.F_OK
import platform.posix.SEEK_END
import platform.posix.access
import platform.posix.chmod
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.mkdir
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.rewind

/**
 * File-based [SecureStorage] for Linux that encrypts values with
 * ChaCha20-Poly1305 before writing them to disk.
 *
 * Each key-value pair is stored as a separate file under [storagePath]:
 *   `<hex-encoded-key>.dat` = `[12-byte nonce][ciphertext+16-byte tag]`
 *
 * A 256-bit master key is generated on first use and stored in
 * `master.key` within [storagePath].
 *
 * @param storagePath Directory for encrypted files. Created if absent.
 */
class LinuxFileSecureStorage(
    private val storagePath: String =
        "${platform.posix.getenv("HOME")?.toKString() ?: "/tmp"}/.meshlink",
) : SecureStorage {

    private val masterKey: ByteArray

    init {
        if (access(storagePath, F_OK) != 0) {
            @Suppress("MagicNumber")
            mkdir(storagePath, 448u) // 0700 octal = 448 decimal
        }
        masterKey = loadOrCreateMasterKey()
    }

    override fun put(key: String, value: ByteArray) {
        val nonce = secureRandomBytes(NONCE_SIZE)
        val ciphertext = ChaCha20Poly1305.encrypt(masterKey, nonce, value, byteArrayOf())
        writeFile(fileForKey(key), nonce + ciphertext)
    }

    override fun get(key: String): ByteArray? {
        val data = readFile(fileForKey(key)) ?: return null
        if (data.size < NONCE_SIZE + TAG_SIZE) return null
        val nonce = data.copyOfRange(0, NONCE_SIZE)
        val ciphertext = data.copyOfRange(NONCE_SIZE, data.size)
        return try {
            ChaCha20Poly1305.decrypt(masterKey, nonce, ciphertext, byteArrayOf())
        } catch (_: Exception) {
            null
        }
    }

    override fun delete(key: String) {
        remove(fileForKey(key))
    }

    override fun clear() {
        for (path in listDatFiles()) {
            remove(path)
        }
    }

    override fun size(): Int = listDatFiles().size

    // ── Private helpers ─────────────────────────────────────────

    private fun fileForKey(key: String): String =
        "$storagePath/${key.encodeToByteArray().toHexString()}.dat"

    private fun loadOrCreateMasterKey(): ByteArray {
        val keyPath = "$storagePath/master.key"
        val existing = readFile(keyPath)
        if (existing != null && existing.size == KEY_SIZE) return existing
        val newKey = secureRandomBytes(KEY_SIZE)
        // Atomic secure creation: write to temp file with 0600 permissions,
        // then rename into place. This avoids the TOCTOU window where the
        // key file is briefly world-readable.
        val tmpPath = "$storagePath/master.key.tmp"
        writeFile(tmpPath, newKey)
        @Suppress("MagicNumber")
        chmod(tmpPath, 384u) // 0600 octal = 384 decimal
        rename(tmpPath, keyPath)
        // Security: return a copy and zeroize the original (R3)
        val copy = newKey.copyOf()
        newKey.fill(0)
        return copy
    }

    private fun writeFile(path: String, data: ByteArray) {
        val fp = fopen(path, "wb") ?: return
        data.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1u, data.size.toULong(), fp)
        }
        fclose(fp)
    }

    private fun readFile(path: String): ByteArray? {
        val fp = fopen(path, "rb") ?: return null
        fseek(fp, 0, SEEK_END)
        val size = ftell(fp).toInt()
        rewind(fp)
        if (size <= 0) {
            fclose(fp)
            return null
        }
        val buf = ByteArray(size)
        buf.usePinned { pinned ->
            fread(pinned.addressOf(0), 1u, size.toULong(), fp)
        }
        fclose(fp)
        return buf
    }

    @Suppress("UNCHECKED_CAST")
    private fun listDatFiles(): List<String> {
        val dir = opendir(storagePath) ?: return emptyList()
        val result = mutableListOf<String>()
        while (true) {
            val entry = readdir(dir) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name.endsWith(".dat")) {
                result.add("$storagePath/$name")
            }
        }
        closedir(dir)
        return result
    }

    private fun ByteArray.toHexString(): String =
        joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }

    companion object {
        private const val KEY_SIZE = 32
        private const val NONCE_SIZE = 12
        private const val TAG_SIZE = 16
    }
}
