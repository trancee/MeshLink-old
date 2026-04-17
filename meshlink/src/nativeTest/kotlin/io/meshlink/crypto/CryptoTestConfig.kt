package io.meshlink.crypto

/**
 * Native: fixed at 10 iterations. The pure-Kotlin Ed25519 implementation
 * takes ~2 seconds per keygen+sign+verify cycle on CI runners, so 200
 * iterations would take 7+ minutes per test method (19 methods total =
 * 130+ minutes, far exceeding CI timeout). 10 iterations still validates
 * algebraic properties (commutativity, round-trip, determinism).
 */
actual fun cryptoTestIterations(): Int = 10
