package dev.drivesync.app.discovery

import dev.drivesync.app.protocol.ProtocolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

@Serializable
private data class UdpProbeMessage(
    val magic: String,
    val ver: Int,
)

@Serializable
private data class UdpHereReply(
    val magic: String = "DRIVESYNC_HERE",
    val ver: Int = 1,
    val id: String,
    val name: String,
    val port: Int,
)

class UdpProbeResponder {
    private var socket: DatagramSocket? = null
    private var job: Job? = null

    fun start(
        scope: CoroutineScope,
        deviceUuidProvider: () -> String,
        deviceNameProvider: () -> String,
        tcpPortProvider: () -> Int,
    ) {
        stop()
        val ds = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(UDP_PROBE_PORT))
            }
        }.getOrNull() ?: return
        socket = ds

        job = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(1024)
            while (isActive && !ds.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    ds.receive(packet)
                } catch (_: Exception) {
                    break
                }
                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val probe = runCatching { ProtocolJson.decodeFromString<UdpProbeMessage>(text) }.getOrNull()
                if (probe?.magic == "DRIVESYNC_PROBE" && probe.ver == 1) {
                    val replyBytes = ProtocolJson.encodeToString(
                        UdpHereReply(
                            id = deviceUuidProvider(),
                            name = deviceNameProvider(),
                            port = tcpPortProvider(),
                        ),
                    ).toByteArray(Charsets.UTF_8)
                    val replyPacket = DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port)
                    runCatching { ds.send(replyPacket) }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        const val UDP_PROBE_PORT = 47833
    }
}
