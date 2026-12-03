package app.drop.local

import org.json.JSONObject
import android.net.Network
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap

internal class Discovery(
    private val local: LocalNetwork,
    private val name: () -> String,
    private val found: (Peer) -> Unit,
) : Closeable {
    @Volatile private var socket: DatagramSocket? = null
    private var boundNetwork: Network? = null
    private val limited = ConcurrentHashMap<InetAddress, Long>()

    fun run() {
        DatagramSocket(null).use { connection ->
            socket = connection
            connection.reuseAddress = true
            connection.broadcast = true
            connection.bind(InetSocketAddress("0.0.0.0", UDP_PORT))
            refresh()
            val buffer = ByteArray(513)
            while (!connection.isClosed) {
                val packet = DatagramPacket(buffer, buffer.size)
                try { connection.receive(packet) }
                catch (error: SocketException) { if (connection.isClosed) return else throw error }
                if (packet.length !in 1..512 || !local.eligible(packet.address)) continue
                val payload = runCatching {
                    JSONObject(String(packet.data, packet.offset, packet.length, Charsets.UTF_8))
                }.getOrNull() ?: continue
                if (payload.opt("version") != 1) continue
                when (payload.opt("type")) {
                    "drop-query" -> {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (limited.size > 256) limited.entries.removeAll { now - it.value > 20_000 }
                        if (limited.size > 512) continue
                        val previous = limited[packet.address]
                        if (previous != null && now - previous < 500) continue
                        limited[packet.address] = now
                        val reply = JSONObject().put("type", "drop-here").put("version", 1)
                            .put("port", TCP_PORT).put("name", safeDeviceName(name()))
                        runCatching { send(connection, reply, packet.address, packet.port) }
                    }
                    "drop-here" -> {
                        if (payload.opt("port") != TCP_PORT) continue
                        val peerName = payload.opt("name") as? String ?: continue
                        val actualIp = packet.address.hostAddress ?: continue
                        found(Peer(safeDeviceName(peerName), actualIp))
                    }
                }
            }
        }
    }

    @Synchronized
    fun refresh() {
        val connection = socket ?: return
        if (connection.isClosed || !connection.isBound) return
        val network = local.preferredNetwork() ?: return
        if (boundNetwork != network) {
            if (runCatching { network.bindSocket(connection) }.isFailure) return
            boundNetwork = network
        }
        val query = JSONObject().put("type", "drop-query").put("version", 1)
        (local.broadcasts(network) + InetAddress.getByName("255.255.255.255")).forEach {
            runCatching { send(connection, query, it, UDP_PORT) }
        }
    }

    override fun close() { socket?.close() }

    private fun send(connection: DatagramSocket, data: JSONObject, ip: InetAddress, port: Int) {
        val bytes = data.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size <= 512) connection.send(DatagramPacket(bytes, bytes.size, ip, port))
    }
}
