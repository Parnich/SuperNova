package dev.supernova.mobile

import org.json.JSONObject
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val DISCOVERY_UDP_PORT = 9098
private const val DISCOVERY_MAGIC = "SuperNova-LAN"
private const val DISCOVERY_VERSION = 1

internal data class DiscoveredRoom(
    val nickname: String,
    val address: String,
)

/**
 * Responds to LAN discovery requests while the HOST screen is active.
 * Discovery packets contain no secrets and are never used to authenticate a peer.
 */
internal class LanDiscoveryHost(
    private val nickname: String,
    private val tcpPort: Int = 9099,
    private val onError: (String) -> Unit = {},
) : Closeable {
    private val stopped = AtomicBoolean(false)
    private val socketRef = AtomicReference<DatagramSocket?>(null)
    private val worker = Thread({ runServer() }, "SuperNova-LAN-discovery").apply {
        isDaemon = true
        start()
    }

    private fun runServer() {
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.soTimeout = 500
                socket.bind(InetSocketAddress("0.0.0.0", DISCOVERY_UDP_PORT))
                socketRef.set(socket)
                if (stopped.get()) return

                val receiveBuffer = ByteArray(1024)
                while (!stopped.get()) {
                    val request = DatagramPacket(receiveBuffer, receiveBuffer.size)
                    try {
                        socket.receive(request)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }

                    val sourceIp = (request.address as? Inet4Address)?.hostAddress ?: continue
                    if (!isPrivateIpv4Address(sourceIp)) continue

                    val requestJson = runCatching {
                        JSONObject(String(request.data, request.offset, request.length, Charsets.UTF_8))
                    }.getOrNull() ?: continue

                    if (requestJson.optString("magic") != DISCOVERY_MAGIC ||
                        requestJson.optInt("version") != DISCOVERY_VERSION ||
                        requestJson.optString("type") != "discover"
                    ) continue

                    val nonce = requestJson.optString("nonce")
                    if (nonce.length !in 16..64) continue

                    val response = JSONObject()
                        .put("magic", DISCOVERY_MAGIC)
                        .put("version", DISCOVERY_VERSION)
                        .put("type", "room")
                        .put("nonce", nonce)
                        .put("nickname", nickname.take(32))
                        .put("port", tcpPort)
                        .toString()
                        .toByteArray(Charsets.UTF_8)

                    runCatching {
                        socket.send(DatagramPacket(response, response.size, request.address, request.port))
                    }
                }
            }
        } catch (error: SocketException) {
            if (!stopped.get()) onError(error.localizedMessage ?: "Не удалось запустить поиск в локальной сети.")
        } catch (error: Exception) {
            if (!stopped.get()) onError(error.localizedMessage ?: "Ошибка локального обнаружения.")
        } finally {
            socketRef.set(null)
        }
    }

    override fun close() {
        if (stopped.compareAndSet(false, true)) {
            socketRef.getAndSet(null)?.close()
            worker.interrupt()
        }
    }
}

/**
 * Sends a nonce-bound UDP broadcast and collects matching room announcements.
 * The result address comes from the UDP packet source, not from untrusted JSON.
 */
internal object LanRoomDiscovery {
    fun findRooms(timeoutMs: Long = 2_500L): List<DiscoveredRoom> {
        val nonce = UUID.randomUUID().toString()
        val requestBytes = JSONObject()
            .put("magic", DISCOVERY_MAGIC)
            .put("version", DISCOVERY_VERSION)
            .put("type", "discover")
            .put("nonce", nonce)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val found = linkedMapOf<String, DiscoveredRoom>()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 250

            val destinations = (getLocalBroadcastAddresses() + listOf(InetAddress.getByName("255.255.255.255")))
                .distinctBy { it.hostAddress }

            destinations.forEach { destination ->
                runCatching {
                    socket.send(
                        DatagramPacket(
                            requestBytes,
                            requestBytes.size,
                            destination,
                            DISCOVERY_UDP_PORT,
                        ),
                    )
                }
            }

            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500L, 8_000L)
            val receiveBuffer = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                val response = DatagramPacket(receiveBuffer, receiveBuffer.size)
                try {
                    socket.receive(response)
                } catch (_: SocketTimeoutException) {
                    continue
                }

                val sourceIp = (response.address as? Inet4Address)?.hostAddress ?: continue
                if (!isPrivateIpv4Address(sourceIp)) continue

                val json = runCatching {
                    JSONObject(String(response.data, response.offset, response.length, Charsets.UTF_8))
                }.getOrNull() ?: continue

                if (json.optString("magic") != DISCOVERY_MAGIC ||
                    json.optInt("version") != DISCOVERY_VERSION ||
                    json.optString("type") != "room" ||
                    json.optString("nonce") != nonce
                ) continue

                val name = json.optString("nickname").trim()
                val port = json.optInt("port", -1)
                if (name.isBlank() || name.length > 32 || name.any { it.isISOControl() } || port !in 1..65535) {
                    continue
                }

                val address = "$sourceIp:$port"
                found[address] = DiscoveredRoom(name, address)
            }
        }
        return found.values.toList()
    }

    private fun getLocalBroadcastAddresses(): List<InetAddress> {
        return try {
            val enumeration = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            val interfaces = Collections.list(enumeration)
            interfaces.asSequence()
                .filter { network -> runCatching { network.isUp && !network.isLoopback }.getOrDefault(false) }
                .flatMap { network -> network.interfaceAddresses.asSequence() }
                .mapNotNull { it.broadcast }
                .filterIsInstance<Inet4Address>()
                .filter { isPrivateIpv4Address(it.hostAddress ?: "") }
                .distinctBy { it.hostAddress }
                .toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

}

private fun isPrivateIpv4Address(value: String): Boolean {
    val octets = value.split(".")
    if (octets.size != 4) return false
    val numbers = octets.map { part ->
        if (part.isEmpty() || !part.all(Char::isDigit)) return false
        part.toIntOrNull()?.takeIf { it in 0..255 } ?: return false
    }
    val first = numbers[0]
    val second = numbers[1]
    return first == 10 ||
        (first == 172 && second in 16..31) ||
        (first == 192 && second == 168)
}
