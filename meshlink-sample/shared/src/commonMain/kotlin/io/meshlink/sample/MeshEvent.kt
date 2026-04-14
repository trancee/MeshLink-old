package io.meshlink.sample

/** Async events from the mesh that the UI should react to. */
sealed interface MeshEvent {
    data class PeerFound(val peerIdHex: String) : MeshEvent
    data class PeerLost(val peerIdHex: String) : MeshEvent
    data class MessageReceived(val senderHex: String, val text: String) : MeshEvent
    data class FileReceived(val senderHex: String, val fileName: String, val size: Int) : MeshEvent
    data class Delivered(val messageIdHex: String) : MeshEvent
    data class TransferProgress(val messageIdHex: String, val fraction: Float) : MeshEvent
    data class TransferFailed(val messageIdHex: String, val reason: String) : MeshEvent
    data class KeyChanged(val peerIdHex: String) : MeshEvent
    data class BluetoothStateChanged(val available: Boolean) : MeshEvent
    data class HealthUpdate(val snapshot: HealthSnapshot) : MeshEvent
    data class DiagnosticAlert(val severity: String, val code: String, val detail: String) : MeshEvent
}
