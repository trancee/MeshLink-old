package io.meshlink.util

import kotlin.test.*
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Coverage tests for JVM-specific util implementations.
 * Targets uncovered branches in JVM Compressor.
 */
class JvmUtilCoverageTest {

    @Test
    fun testCompressorDecompressInflaterError() {
        // Test decompress with corrupted data to trigger Inflater exception
        val compressor = Compressor()
        val corruptedData = byteArrayOf(0x01, 0x02, 0x03, 0x04) // Not valid DEFLATE
        
        assertFailsWith<IllegalArgumentException>("decompressed") {
            compressor.decompress(corruptedData, 10)
        }
    }

    @Test
    fun testCompressorDecompressWrongSize() {
        // Test decompress where inflater returns different size than expected
        val compressor = Compressor()
        
        // Create some valid compressed data
        val originalData = "Hello, World!".encodeToByteArray()
        val compressed = compressor.compress(originalData)
        
        // Try to decompress with wrong expected size
        assertFailsWith<IllegalArgumentException>("decompressed ${originalData.size} bytes, expected 999") {
            compressor.decompress(compressed, 999) // Wrong expected size
        }
    }

    @Test
    fun testCompressorValidRoundTrip() {
        // Test valid compression/decompression to ensure normal path works
        val compressor = Compressor()
        val originalData = "This is some test data that should compress well with repeated patterns. ".repeat(10)
        
        val compressed = compressor.compress(originalData.encodeToByteArray())
        val decompressed = compressor.decompress(compressed, originalData.length)
        
        assertEquals(originalData, decompressed.decodeToString())
        assertTrue(compressed.size < originalData.length) // Should have compressed
    }
}