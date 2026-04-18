package io.meshlink.util

import kotlin.test.*

/**
 * Coverage tests for JVM-specific compressor implementation.
 * Targets uncovered branches in empty input handling.
 */
class JvmCompressorCoverageTest {

    @Test fun testCompressorEmptyInput() {
        val compressor = Compressor()
        
        // Test compression of empty array
        val compressed = compressor.compress(byteArrayOf())
        assertNotNull(compressed)
        
        // Test decompression to empty array
        val decompressed = compressor.decompress(compressed, 0)
        assertContentEquals(byteArrayOf(), decompressed)
    }

    @Test fun testCompressorSingleByte() {
        val compressor = Compressor()
        val input = byteArrayOf(42)
        
        val compressed = compressor.compress(input)
        val decompressed = compressor.decompress(compressed, 1)
        
        assertContentEquals(input, decompressed)
    }

    @Test fun testCompressorDecompressWrongSize() {
        val compressor = Compressor()
        val input = byteArrayOf(1, 2, 3, 4, 5)
        
        val compressed = compressor.compress(input)
        
        // JVM Deflater/Inflater behavior might handle this differently
        // Let's test what actually happens
        try {
            val result = compressor.decompress(compressed, 3) // Expected 3 but will get 5
            // If it succeeds, the behavior is different than expected
            assertTrue(result.size <= 3, "Decompression should respect the originalSize parameter")
        } catch (e: Exception) {
            // If it throws, verify it's the expected exception
            assertTrue(e is IllegalArgumentException || e is java.util.zip.DataFormatException,
                "Should throw IllegalArgumentException or DataFormatException but got: ${e.javaClass.name}")
        }
    }
}