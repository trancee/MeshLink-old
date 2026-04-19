package io.meshlink.crypto

/**
 * Trust model for peer identity verification.
 *
 * - [STRICT] — reject messages from peers whose key has changed
 *   until the new key is explicitly re-pinned via [MeshLinkApi.repinKey].
 * - [SOFT_REPIN] — automatically accept key changes (Trust-On-First-Discover).
 */
enum class TrustMode { STRICT, SOFT_REPIN }
