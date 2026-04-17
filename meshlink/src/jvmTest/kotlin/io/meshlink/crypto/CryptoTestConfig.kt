package io.meshlink.crypto

/**
 * JVM: reads iteration count from the `meshlink.test.iterations` system
 * property (set by CI via `-Pmeshlink.test.iterations=100`), defaulting
 * to 200 for local development. JCA hardware-accelerated crypto handles
 * 200 iterations in seconds.
 */
actual fun cryptoTestIterations(): Int =
    System.getProperty("meshlink.test.iterations")?.toIntOrNull() ?: 200
