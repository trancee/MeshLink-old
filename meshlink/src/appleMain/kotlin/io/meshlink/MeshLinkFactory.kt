package io.meshlink

import io.meshlink.config.MeshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.transport.AppleBleTransport
import io.meshlink.transport.L2capChannel
import io.meshlink.util.currentTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Swift-friendly factory for creating [MeshLink] instances.
 *
 * Kotlin/Native does not export default parameter values to Objective-C/Swift,
 * so this object provides convenience methods that supply sensible defaults for
 * platform-specific parameters like [CoroutineScope] and clock functions.
 */
object MeshLinkFactory {

    /**
     * Create a [MeshLink] instance wired with [AppleBleTransport].
     *
     * Suspends briefly (up to 5s) to obtain the L2CAP PSM from CoreBluetooth.
     *
     * Usage from Swift:
     * ```swift
     * let config = MeshLinkConfig.companion.smallPayloadLowLatency { _ in }
     * let meshLink = try await MeshLinkFactory.shared.createAsync(config: config)
     * ```
     */
    @Throws(Exception::class)
    suspend fun createAsync(config: MeshLinkConfig = MeshLinkConfig.smallPayloadLowLatency()): MeshLink {
        val scope = CoroutineScope(Dispatchers.Main)
        val transport = AppleBleTransport(scope)
        transport.awaitL2capPsm()
        return MeshLink(
            transport = transport,
            config = config,
            crypto = CryptoProvider(),
            coroutineContext = EmptyCoroutineContext,
            clock = { currentTimeMillis() },
            l2capChannelFactory = createL2capFactory(transport),
            localL2capPsm = { transport.localL2capPsm }
        )
    }

    /**
     * Create a [MeshLink] instance wired with [AppleBleTransport].
     *
     * Non-suspend version. The L2CAP PSM is read lazily from the transport
     * when the advertisement payload is encoded (on [MeshLink.start]).
     * CoreBluetooth publishes the PSM asynchronously — it is typically
     * available within 100ms of creating the transport.
     */
    fun create(config: MeshLinkConfig = MeshLinkConfig.smallPayloadLowLatency()): MeshLink {
        val scope = CoroutineScope(Dispatchers.Main)
        val transport = AppleBleTransport(scope)
        return MeshLink(
            transport = transport,
            config = config,
            crypto = CryptoProvider(),
            coroutineContext = EmptyCoroutineContext,
            clock = { currentTimeMillis() },
            l2capChannelFactory = createL2capFactory(transport),
            localL2capPsm = { transport.localL2capPsm }
        )
    }

    /**
     * Create a [MeshLink] instance with a custom [AppleBleTransport].
     */
    fun create(
        transport: AppleBleTransport,
        config: MeshLinkConfig = MeshLinkConfig.smallPayloadLowLatency()
    ): MeshLink {
        return MeshLink(
            transport = transport,
            config = config,
            crypto = CryptoProvider(),
            coroutineContext = EmptyCoroutineContext,
            clock = { currentTimeMillis() },
            l2capChannelFactory = createL2capFactory(transport),
            localL2capPsm = { transport.localL2capPsm }
        )
    }

    private fun createL2capFactory(
        transport: AppleBleTransport
    ): suspend (ByteArray, Int) -> L2capChannel? = { peerId, psm ->
        transport.openL2capChannel(peerId, psm)
    }
}
