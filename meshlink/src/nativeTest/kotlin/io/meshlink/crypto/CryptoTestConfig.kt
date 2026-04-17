package io.meshlink.crypto

/**
 * Native: fixed at 5 iterations. Pure-Kotlin Ed25519 on Kotlin/Native
 * takes ~2s per keygen+sign+verify on CI runners. 5 iterations is
 * sufficient to validate algebraic properties (commutativity, round-trip,
 * determinism) while keeping the test suite under CI timeout limits.
 */
actual fun cryptoTestIterations(): Int = 5
