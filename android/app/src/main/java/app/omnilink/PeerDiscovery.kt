package app.omnilink

import android.util.Base64
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import android.content.Context
import android.net.wifi.WifiManager

data class DiscoveredPeer(val name: String, val ip: String, val deviceId: String)
data class SavedPeer(val name: String, val ip: String, val pin: String, val deviceId: String = "")

object PeerDiscovery {
    fun scan(context: Context, timeoutMs: Long = 2500): List<DiscoveredPeer> {
        val found = linkedMapOf<String, DiscoveredPeer>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val multicastLock = wifi.createMulticastLock("OmniLinkDiscovery").apply { setReferenceCounted(false); acquire() }
        try { DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 250
            val request = "OMNILINK_DISCOVER".toByteArray(Charsets.UTF_8)
            socket.send(DatagramPacket(request, request.size, InetAddress.getByName("255.255.255.255"), 43822))
            val deadline = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(512)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val parts = String(packet.data, 0, packet.length, Charsets.UTF_8).split("|")
                    if (parts.size != 5 || parts[0] != "OMNILINK" || parts[1] != "1") continue
                    val name = try {
                        String(Base64.decode(parts[4], Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
                    } catch (_: Exception) { "OmniLink device" }
                    val peer = DiscoveredPeer(name, packet.address.hostAddress ?: continue, parts[3])
                    found[peer.deviceId] = peer
                } catch (_: java.net.SocketTimeoutException) { }
            }
        } } finally {
            try { multicastLock.release() } catch (_: Exception) { }
        }
        return found.values.toList()
    }
}
