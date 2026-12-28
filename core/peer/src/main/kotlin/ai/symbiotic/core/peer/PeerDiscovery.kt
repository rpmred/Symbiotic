package ai.symbiotic.core.peer

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

data class MacEndpoint(val hostname: String, val ip: String, val port: Int) {
  companion object {
    const val DEFAULT_PORT = 8790

    fun manual(address: String, port: String): MacEndpoint? {
      val ip = address.trim()
      val octets = ip.split('.')
      if (octets.size != 4 || octets.any { it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return null
      if (octets.first().toInt() !in 1..223 || port.toIntOrNull() !in 1..65535) return null
      return MacEndpoint(ip, ip, port.toInt())
    }
  }
}

/** Haptics Studio style LAN discovery. The service marker keeps unrelated hosts out of the list. */
object PeerDiscovery {
  const val PORT = 9998
  private const val SERVICE = "symbiotic-peer-1"

  @Serializable
  private data class Beacon(val service: String, val hostname: String, val port: Int)

  fun advertise(socket: DatagramSocket, hostname: String, port: Int, address: InetAddress) {
    val bytes = Json.encodeToString(Beacon.serializer(), Beacon(SERVICE, hostname, port)).encodeToByteArray()
    socket.send(DatagramPacket(bytes, bytes.size, address, PORT))
  }

  private fun parse(packet: DatagramPacket): MacEndpoint? {
    if (packet.address !is Inet4Address || packet.length > 1024) return null
    val beacon = try {
      Json.decodeFromString(Beacon.serializer(), packet.data.decodeToString(0, packet.length))
    } catch (_: IllegalArgumentException) {
      return null
    }
    if (beacon.service != SERVICE || beacon.port !in 1..65535 || beacon.hostname.isBlank() ||
      beacon.hostname.length > 255 || beacon.hostname.any { it.isISOControl() }) return null
    return MacEndpoint(beacon.hostname, packet.address.hostAddress ?: return null, beacon.port)
  }

  fun hosts(): Flow<List<MacEndpoint>> = flow {
    DatagramSocket(null).use { socket ->
      socket.reuseAddress = true
      socket.bind(InetSocketAddress(PORT))
      socket.soTimeout = 500
      val seen = mutableMapOf<Pair<String, Int>, Pair<MacEndpoint, Long>>()
      val packet = DatagramPacket(ByteArray(1025), 1025)
      var previous = emptyList<MacEndpoint>()
      emit(previous)
      while (currentCoroutineContext().isActive) {
        val host = try {
          packet.length = packet.data.size
          socket.receive(packet)
          parse(packet)
        } catch (_: SocketTimeoutException) {
          null
        }
        val now = System.nanoTime()
        seen.entries.removeAll { now - it.value.second > 5_000_000_000L }
        if (host != null) {
          val key = host.ip to host.port
          if (seen.size < 64 || key in seen) seen[key] = host to now
        }
        val current = seen.values.map { it.first }.sortedBy { it.hostname }
        if (current != previous) {
          emit(current)
          previous = current
        }
      }
    }
  }.flowOn(Dispatchers.IO)
}
