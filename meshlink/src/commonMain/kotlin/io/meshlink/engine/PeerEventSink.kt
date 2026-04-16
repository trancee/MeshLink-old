package io.meshlink.engine

import io.meshlink.model.KeyChangeEvent
import io.meshlink.model.PeerEvent
import kotlinx.coroutines.CoroutineScope

/**
 * Sink for peer lifecycle events emitted by [io.meshlink.peer.PeerLifecycleManager].
 *
 * MeshLink provides the production implementation; tests provide a fake
 * that captures emitted events.
 */
internal interface PeerEventSink {
    suspend fun emitPeerEvent(event: PeerEvent)
    fun emitKeyChange(event: KeyChangeEvent)
    fun emitHealthUpdate()
    suspend fun onNewPeer(peerId: ByteArray, scope: CoroutineScope)
}
