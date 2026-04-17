package io.meshlink.util

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConstantTimeEqualsTest {

    @Test
    fun identicalArraysAreEqual() {
        val a = byteArrayOf(1, 2, 3, 4)
        val b = byteArrayOf(1, 2, 3, 4)
        assertTrue(constantTimeEquals(a, b))
    }

    @Test
    fun differentArraysAreNotEqual() {
        val a = byteArrayOf(1, 2, 3, 4)
        val b = byteArrayOf(1, 2, 3, 5)
        assertFalse(constantTimeEquals(a, b))
    }

    @Test
    fun differentLengthsAreNotEqual() {
        val a = byteArrayOf(1, 2, 3)
        val b = byteArrayOf(1, 2, 3, 4)
        assertFalse(constantTimeEquals(a, b))
    }

    @Test
    fun emptyArraysAreEqual() {
        assertTrue(constantTimeEquals(byteArrayOf(), byteArrayOf()))
    }

    @Test
    fun singleByteDifference() {
        val a = byteArrayOf(0x00)
        val b = byteArrayOf(0x01)
        assertFalse(constantTimeEquals(a, b))
    }

    @Test
    fun differenceInLastByteOnly() {
        val a = ByteArray(32) { 0xAA.toByte() }
        val b = ByteArray(32) { 0xAA.toByte() }
        b[31] = 0xBB.toByte()
        assertFalse(constantTimeEquals(a, b))
    }

    @Test
    fun differenceInFirstByteOnly() {
        val a = ByteArray(32) { 0xAA.toByte() }
        val b = ByteArray(32) { 0xAA.toByte() }
        b[0] = 0xBB.toByte()
        assertFalse(constantTimeEquals(a, b))
    }

    @Test
    fun allZerosAreEqual() {
        assertTrue(constantTimeEquals(ByteArray(64), ByteArray(64)))
    }
}
