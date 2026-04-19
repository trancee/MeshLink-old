package io.meshlink.storage

import java.io.File
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmFileSecureStorageTest {

    private fun withTempStorage(block: (JvmFileSecureStorage, File) -> Unit) {
        val dir = File(System.getProperty("java.io.tmpdir"), "meshlink-test-${System.nanoTime()}")
        try {
            val storage = JvmFileSecureStorage(dir)
            block(storage, dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun putAndGetRoundTrip() = withTempStorage { storage, _ ->
        val data = "hello-meshlink".encodeToByteArray()
        storage.put("key1", data)
        val result = storage.get("key1")
        assertNotNull(result)
        assertTrue(data.contentEquals(result), "Round-trip data should match")
    }

    @Test
    fun getMissingKeyReturnsNull() = withTempStorage { storage, _ ->
        assertNull(storage.get("nonexistent"))
    }

    @Test
    fun deleteRemovesEntry() = withTempStorage { storage, _ ->
        storage.put("key1", byteArrayOf(1, 2, 3))
        assertEquals(1, storage.size())
        storage.delete("key1")
        assertNull(storage.get("key1"))
        assertEquals(0, storage.size())
    }

    @Test
    fun clearRemovesAllEntries() = withTempStorage { storage, _ ->
        storage.put("a", byteArrayOf(1))
        storage.put("b", byteArrayOf(2))
        assertEquals(2, storage.size())
        storage.clear()
        assertEquals(0, storage.size())
    }

    @Test
    fun masterKeyFileExistsAfterCreation() = withTempStorage { _, dir ->
        val masterKey = File(dir, "master.key")
        assertTrue(masterKey.exists(), "master.key should be created")
        assertEquals(32, masterKey.readBytes().size, "master.key should be 32 bytes")
    }

    @Test
    fun masterKeyHasRestrictedPermissions() = withTempStorage { _, dir ->
        val masterKey = File(dir, "master.key")
        try {
            val perms = java.nio.file.Files.getPosixFilePermissions(masterKey.toPath())
            // Should be owner-only read/write (rw-------)
            assertTrue(perms.contains(PosixFilePermission.OWNER_READ), "Owner should have read")
            assertTrue(perms.contains(PosixFilePermission.OWNER_WRITE), "Owner should have write")
            val groupOrOther = setOf(
                PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE,
            )
            for (p in groupOrOther) {
                assertTrue(p !in perms, "Permission $p should not be set on master.key")
            }
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem — skip permission check
        }
    }

    @Test
    fun existingMasterKeyIsReusedAcrossInstances() = withTempStorage { storage1, dir ->
        storage1.put("key1", "data".encodeToByteArray())
        // Create a second instance pointing at the same dir — should reuse master.key
        val storage2 = JvmFileSecureStorage(dir)
        val result = storage2.get("key1")
        assertNotNull(result, "Second instance should decrypt data from first")
        assertEquals("data", result.decodeToString())
    }

    @Test
    fun overwriteReplacesValue() = withTempStorage { storage, _ ->
        storage.put("key1", "first".encodeToByteArray())
        storage.put("key1", "second".encodeToByteArray())
        val result = storage.get("key1")
        assertNotNull(result)
        assertEquals("second", result.decodeToString())
    }
}
