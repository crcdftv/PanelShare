package com.panelshare

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections

/**
 * Descoberta de receptores na rede local via beacon UDP.
 *
 * Cada receptor anuncia periodicamente sua porta TCP (ex.: "PSH1;5555;SM-T870")
 * para os enderecos de broadcast da rede. O transmissor escuta na mesma porta
 * UDP e monta a lista de painéis disponíveis.
 *
 * A porta UDP de descoberta é fixa (5560) para que todos os dispositivos
 * concordem sem negociacao. Se a porta estiver ocupada, a descoberta fica
 * desabilitada e a entrada manual de IP continua funcionando.
 */
object PeerDiscovery {

    private const val TAG = "PanelShareDiscovery"
    const val DISCOVERY_PORT = 5560
    private const val PROTOCOL = "PSH1"
    private const val BEACON_INTERVAL_MS = 2000L
    private const val PEER_TIMEOUT_MS = 8000L

    data class Peer(
        val address: String,
        val port: Int,
        val model: String,
        val lastSeen: Long
    )

    fun interface Listener {
        fun onPeersChanged(peers: List<Peer>)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val peers = LinkedHashMap<String, Peer>()

    @Volatile
    private var listeners: List<Listener> = emptyList()

    @Volatile
    private var announcingPort = 0

    private var listenSocket: DatagramSocket? = null
    private var sendSocket: DatagramSocket? = null
    private var readerThread: Thread? = null
    private var beaconThread: Thread? = null

    fun addListener(listener: Listener) {
        listeners = listeners + listener
        val snapshot = snapshot()
        mainHandler.post { listener.onPeersChanged(snapshot) }
    }

    fun removeListener(listener: Listener) {
        listeners = listeners.filterNot { it === listener }
    }

    fun startListening() {
        ensureListenSocket()
    }

    fun startAnnouncing(tcpPort: Int) {
        ensureSendSocket()
        ensureListenSocket()
        announcingPort = tcpPort
        startBeacon()
    }

    fun stopAnnouncing() {
        announcingPort = 0
    }

    private fun snapshot(): List<Peer> = synchronized(lock) {
        peers.values.sortedWith(
            compareByDescending<Peer> { it.lastSeen }.thenBy { it.address }
        )
    }

    /**
     * Socket de escuta: precisa da porta 5560 para receber os beacons.
     * Se a porta estiver ocupada, a descoberta fica indisponível neste
     * dispositivo, mas o anúncio (envio) continua funcionando.
     */
    private fun ensureListenSocket() {
        synchronized(this) {
            val current = listenSocket
            if (current != null && !current.isClosed) return
            try {
                val created = DatagramSocket(null)
                created.reuseAddress = true
                created.broadcast = true
                created.bind(InetSocketAddress(DISCOVERY_PORT))
                created.soTimeout = 1000
                listenSocket = created
                readerThread = Thread({ readLoop(created) }, "PanelShare-Discovery").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Escuta de beacons indisponivel (porta ${DISCOVERY_PORT}): ${e.ignoreIo()}")
                listenSocket = null
            }
        }
    }

    /**
     * Socket de envio: efêmero, sem amarração à porta 5560. Assim o
     * receptor continua anunciando mesmo que não consiga escutar (outra
     * ocupando a porta de descoberta).
     */
    private fun ensureSendSocket() {
        synchronized(this) {
            val current = sendSocket
            if (current != null && !current.isClosed) return
            try {
                sendSocket = DatagramSocket().apply { broadcast = true }
            } catch (e: Exception) {
                Log.w(TAG, "Envio de beacons indisponivel: ${e.ignoreIo()}")
                sendSocket = null
            }
        }
    }

    private fun readLoop(socket: DatagramSocket) {
        val buffer = ByteArray(512)
        val packet = DatagramPacket(buffer, buffer.size)
        while (true) {
            try {
                socket.receive(packet)
                val host = packet.address?.hostAddress ?: continue
                if (host.startsWith("127.")) continue
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val peer = parseBeacon(text, host) ?: continue
                val changed = synchronized(lock) {
                    val existing = peers[host]
                    peers[host] = peer
                    existing == null || existing.port != peer.port || existing.model != peer.model
                }
                if (changed) notifyListeners()
            } catch (e: SocketTimeoutException) {
                if (prune()) notifyListeners()
            } catch (e: Exception) {
                Log.w(TAG, "Leitura de beacon falhou: ${e.ignoreIo()}")
                break
            }
        }
    }

    private fun parseBeacon(text: String, host: String): Peer? {
        val parts = text.trim().split(';')
        if (parts.size < 3 || parts[0] != PROTOCOL) return null
        val port = parts[1].toIntOrNull() ?: return null
        if (port < 1 || port > 65535) return null
        val model = parts[2].trim().ifEmpty { "?" }
        return Peer(host, port, model, System.currentTimeMillis())
    }

    private fun prune(): Boolean {
        val now = System.currentTimeMillis()
        return synchronized(lock) {
            val iterator = peers.values.iterator()
            var removed = false
            while (iterator.hasNext()) {
                val peer = iterator.next()
                if (now - peer.lastSeen > PEER_TIMEOUT_MS) {
                    iterator.remove()
                    removed = true
                }
            }
            removed
        }
    }

    private fun notifyListeners() {
        val snapshot = snapshot()
        val current = listeners
        mainHandler.post {
            for (listener in current) listener.onPeersChanged(snapshot)
        }
    }

    private fun startBeacon() {
        if (beaconThread != null) return
        beaconThread = Thread({
            val model = Build.MODEL ?: "Android"
            while (true) {
                val port = announcingPort
                if (port > 0) {
                    val payload = "$PROTOCOL;$port;$model".toByteArray(Charsets.UTF_8)
                    for (target in broadcastAddresses()) {
                        try {
                            sendSocket?.send(
                                DatagramPacket(payload, payload.size, target, DISCOVERY_PORT)
                            )
                        } catch (ignored: Exception) {
                            // Broadcast pode falhar em redes com isolamento de clientes.
                        }
                    }
                }
                try {
                    Thread.sleep(BEACON_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }, "PanelShare-Beacon").apply {
            isDaemon = true
            start()
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val result = ArrayList<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (ignored: Exception) {
        }
        try {
            for (networkInterface in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (address in networkInterface.interfaceAddresses) {
                    val broadcast = address.broadcast ?: continue
                    if (!result.contains(broadcast)) result.add(broadcast)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao obter broadcasts: ${e.ignoreIo()}")
        }
        return result
    }
}
