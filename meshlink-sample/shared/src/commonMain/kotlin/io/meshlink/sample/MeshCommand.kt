package io.meshlink.sample

/** Command sealed interface for all mesh operations. */
sealed interface MeshCommand {
    data object Start : MeshCommand
    data object Stop : MeshCommand
    data object Pause : MeshCommand
    data object Resume : MeshCommand
    data class Send(val peerIdHex: String, val message: String, val priority: Byte = 0) : MeshCommand
    data class Broadcast(val message: String, val priority: Byte = 0) : MeshCommand
    data class SendFile(
        val peerIdHex: String,
        val fileName: String,
        val data: ByteArray,
        val priority: Byte = 0
    ) : MeshCommand
    data class BroadcastFile(val fileName: String, val data: ByteArray, val priority: Byte = 0) : MeshCommand
    data object ListPeers : MeshCommand
    data class PeerDetail(val idPrefix: String) : MeshCommand
    data object Health : MeshCommand
    data object Diagnostics : MeshCommand
    data class ShowLog(val count: Int = 20) : MeshCommand
    data object Config : MeshCommand
    data object RotateIdentity : MeshCommand
    data class RepinKey(val peerIdHex: String) : MeshCommand
    data object Sweep : MeshCommand
    data object ShedMemory : MeshCommand
    data class ApplyPreset(val preset: String) : MeshCommand
    data class UpdateBattery(val percent: Int, val charging: Boolean) : MeshCommand
    data class SetPowerMode(val mode: String?) : MeshCommand
}
