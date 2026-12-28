package com.panelshare

import android.app.Activity
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Collections

class ReceiverActivity : Activity() {

    companion object {
        private const val TAG = "PanelShareRx"
        private const val TIMEOUT_US = 10_000L
        private const val QUEUE_CAPACITY = 120
        private const val OVERLAY_HIDE_DELAY_MS = 6000L
        private const val PORT_RANGE_SIZE = 20

        /**
         * Tempo maximo sem receber nenhum byte antes de considerar a conexao
         * morta. E o piso de seguranca: sem isso o readFrame bloquearia para
         * sempre numa conexao meio-aberta (queda de Wi-Fi sem FIN/RST).
         * O transmissor manda heartbeat a cada 8s, entao 20s sem nada = morto.
         */
        private const val READ_TIMEOUT_MS = 20_000

        /** Aviso "sem sinal" quando o fluxo fica mudo por este tempo. */
        private const val SILENCE_WARNING_MS = 12_000L

        private const val WATCHDOG_TICK_MS = 1_000L
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var overlayPanel: View
    private lateinit var ipText: TextView
    private lateinit var extraIpsText: TextView
    private lateinit var statusText: TextView

    private val localAddresses = ArrayList<String>()

    @Volatile
    private var boundPort = 0

    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null
    private var serverThread: Thread? = null
    private var decoderThread: Thread? = null
    private var decoder: MediaCodec? = null

    @Volatile
    private var running = false

    @Volatile
    private var surfaceReady = false

    @Volatile
    private var surfaceGeneration = 0

    /**
     * Incrementado a cada nova conexao aceita. O decoder roda noutra thread e
     * precisa descartar CSD/dimensoes da sessao anterior antes de processar os
     * quadros da nova.
     */
    @Volatile
    private var sessionGeneration = 0

    @Volatile
    private var connected = false

    @Volatile
    private var lastActivityAt = 0L

    @Volatile
    private var silenceWarned = false

    private var watchdogThread: Thread? = null

    @Volatile
    private var currentWidth = 0

    @Volatile
    private var currentHeight = 0

    private var pendingCsd0: ByteArray? = null
    private var pendingCsd1: ByteArray? = null
    private var appliedCsd0: ByteArray? = null
    private var appliedCsd1: ByteArray? = null

    private val frameQueue = FrameQueue(QUEUE_CAPACITY)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val clientLock = Any()

    private val hideOverlayRunnable = Runnable {
        if (connected) overlayPanel.visibility = View.GONE
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceGeneration++
            surfaceReady = true
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            surfaceGeneration++
            surfaceReady = true
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            surfaceGeneration++
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_receiver)

        surfaceView = findViewById(R.id.surfaceView)
        overlayPanel = findViewById(R.id.overlayPanel)
        ipText = findViewById(R.id.ipText)
        extraIpsText = findViewById(R.id.extraIpsText)
        statusText = findViewById(R.id.statusText)

        surfaceView.holder.addCallback(surfaceCallback)
        surfaceView.setOnClickListener { toggleOverlay() }
        findViewById<Button>(R.id.btnExit).setOnClickListener { finish() }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()

        localAddresses.addAll(localIpv4Addresses())
        updateIpDisplay()

        startWorkers()
    }

    override fun onDestroy() {
        running = false
        PeerDiscovery.stopAnnouncing()
        frameQueue.clear()
        mainHandler.removeCallbacks(hideOverlayRunnable)
        closeClient()
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao fechar servidor: ${e.ignoreIo()}")
        }
        serverSocket = null
        serverThread?.interrupt()
        decoderThread?.interrupt()
        watchdogThread?.interrupt()
        watchdogThread = null
        try {
            decoderThread?.join(600)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        stopDecoder()
        super.onDestroy()
    }

    private fun startWorkers() {
        running = true
        serverThread = Thread({ runServer() }, "PanelShare-Server").apply {
            isDaemon = true
            start()
        }
        decoderThread = Thread({ runDecoder() }, "PanelShare-Decoder").apply {
            isDaemon = true
            start()
        }
        watchdogThread = Thread({ runWatchdog() }, "PanelShare-Watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Avisa quando o fluxo fica mudo por tempo demais, mesmo que a conexao
     * TCP ainda esteja "viva" (nada chega, mas tambem nao cai).
     */
    private fun runWatchdog() {
        while (running) {
            try {
                Thread.sleep(WATCHDOG_TICK_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (!running) return
            val last = lastActivityAt
            if (last <= 0L) continue
            val silence = System.currentTimeMillis() - last
            when {
                silence > SILENCE_WARNING_MS && silence <= READ_TIMEOUT_MS && !silenceWarned -> {
                    silenceWarned = true
                    updateStatus(getString(R.string.receiver_silence))
                }

                silence <= SILENCE_WARNING_MS && silenceWarned -> {
                    silenceWarned = false
                    updateStatus(
                        getString(
                            R.string.receiver_reconnect_ok,
                            currentWidth,
                            currentHeight
                        )
                    )
                }
            }
        }
    }

    private fun runServer() {
        // Uma excecao no accept() nao pode matar o receptor para sempre: fecha,
        // espera um pouco e religa o servidor. O loop so termina com running=false.
        while (running) {
            var server: ServerSocket? = null
            try {
                server = bindServerSocket()
                serverSocket = server
                boundPort = server.localPort
                updateIpDisplay()
                PeerDiscovery.startAnnouncing(boundPort)
                if (boundPort != StreamProtocol.DEFAULT_PORT) {
                    updateStatus(
                        getString(R.string.receiver_port_fallback, StreamProtocol.DEFAULT_PORT, boundPort)
                    )
                } else {
                    updateStatus(getString(R.string.receiver_waiting, boundPort))
                }
                Log.i(TAG, "listening on port $boundPort")
                while (running) {
                    val client = server.accept()
                    Log.i(
                        TAG,
                        "accepted ${client.inetAddress?.hostAddress ?: "?"}:${client.port}"
                    )
                    try {
                        // Nova conexao assumindo o lugar da anterior: fecha a antiga
                        // (derruba o read em curso) e atende a nova numa thread propria,
                        // para o accept() nunca ficar preso esperando uma conexao morta.
                        val previous: Socket?
                        synchronized(clientLock) {
                            previous = clientSocket
                            clientSocket = client
                            connected = true
                            lastActivityAt = System.currentTimeMillis()
                            silenceWarned = false
                        }
                        if (previous != null) {
                            try {
                                previous.close()
                            } catch (e: Exception) {
                                Log.w(TAG, "Falha ao fechar conexao anterior: ${e.ignoreIo()}")
                            }
                        }
                        frameQueue.clear()
                        // O decoder roda noutra thread: avisa para descartar o estado
                        // da sessao anterior antes de enfileirar quadros da nova.
                        sessionGeneration++
                        showOverlayTemporarily()
                        // Sem este status, "aceitou mas nao veio header" ficava
                        // indistinguivel de "nao aceitou nada".
                        updateStatus(getString(R.string.receiver_connecting))
                    } catch (e: Exception) {
                        // Um erro no setup NUNCA pode derrubar o accept() nem deixar
                        // o socket aceito sem dono: sem o handleClient, o transmissor
                        // completava o handshake e mandava quadro para um socket que
                        // ninguem lia — ele via "conectado" e o receptor ficava mudo.
                        Log.e(TAG, "Falha ao preparar a conexao aceita: ${e.ignoreIo()}")
                    } finally {
                        Thread({ handleClient(client) }, "PanelShare-Client").apply {
                            isDaemon = true
                            start()
                        }
                    }
                }
                return
            } catch (e: Exception) {
                if (!running) return
                Log.e(TAG, "Servidor encerrado: ${e.ignoreIo()}")
                updateStatus(getString(R.string.receiver_server_error, e.ignoreIo()))
            } finally {
                try {
                    server?.close()
                } catch (ignored: Exception) {
                }
                serverSocket = null
            }
            // Religa o servidor depois de um breve intervalo: uma excecao
            // transitoria no accept() nao pode deixar o receptor mudo.
            try {
                Thread.sleep(1000)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun bindServerSocket(): ServerSocket {
        var lastError: Exception? = null
        for (port in StreamProtocol.DEFAULT_PORT..(StreamProtocol.DEFAULT_PORT + PORT_RANGE_SIZE)) {
            try {
                return ServerSocket(port, 4, InetAddress.getByName("0.0.0.0"))
            } catch (e: BindException) {
                lastError = e
                Log.w(TAG, "Porta $port indisponivel: ${e.ignoreIo()}")
            }
        }
        throw IOException(getString(R.string.receiver_no_port, lastError?.ignoreIo().orEmpty()))
    }

    private fun updateIpDisplay() {
        mainHandler.post {
            val ip = localAddresses.firstOrNull() ?: getString(R.string.receiver_no_ip)
            ipText.text = if (boundPort > 0) "$ip:$boundPort" else ip
            extraIpsText.text = if (localAddresses.size > 1) {
                getString(R.string.receiver_other_ips, localAddresses.drop(1).joinToString(", "))
            } else {
                ""
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            // Limite de espera por dados: numa conexao meio-aberta (queda de
            // Wi-Fi sem FIN/RST) o read bloquearia para sempre e o servidor
            // nunca voltaria ao accept(), impedindo novas conexoes.
            client.soTimeout = READ_TIMEOUT_MS
            client.receiveBufferSize = 512 * 1024
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), 256 * 1024))
            val info = StreamProtocol.readStreamHeader(input)
            if (info == null || info.width <= 0 || info.height <= 0) {
                updateStatusIfCurrent(client, getString(R.string.receiver_invalid_stream))
                return
            }
            currentWidth = info.width
            currentHeight = info.height
            Log.i(TAG, "header ${info.width}x${info.height} de ${client.inetAddress?.hostAddress}")
            updateStatusIfCurrent(
                client,
                getString(R.string.receiver_connected, info.width, info.height)
            )
            lastActivityAt = System.currentTimeMillis()
            while (running) {
                val frame = StreamProtocol.readFrame(input) ?: break
                lastActivityAt = System.currentTimeMillis()
                if (silenceWarned) {
                    silenceWarned = false
                    updateStatusIfCurrent(
                        client,
                        getString(R.string.receiver_streaming, currentWidth, currentHeight)
                    )
                }
                // Heartbeat: mantem a conexao viva sem produzir quadros.
                if (frame.type == StreamProtocol.TYPE_KEEPALIVE) continue
                frameQueue.offer(frame)
            }
            updateStatusIfCurrent(client, getString(R.string.receiver_disconnected))
        } catch (e: java.net.SocketTimeoutException) {
            if (running) {
                Log.w(TAG, "Sem dados do transmissor: ${e.ignoreIo()}")
                updateStatusIfCurrent(client, getString(R.string.receiver_disconnected))
            }
        } catch (e: Exception) {
            if (running) {
                Log.e(TAG, "Conexao encerrada: ${e.ignoreIo()}")
                updateStatusIfCurrent(client, getString(R.string.receiver_disconnected))
            }
        } finally {
            // So limpa o estado se esta conexao ainda for a corrente; uma
            // conexao nova pode ter assumido o lugar desta.
            synchronized(clientLock) {
                if (clientSocket === client) {
                    clientSocket = null
                    connected = false
                    lastActivityAt = 0L
                    silenceWarned = false
                }
            }
            try {
                client.close()
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao fechar cliente: ${e.ignoreIo()}")
            }
        }
    }

    /**
     * Publica o status so se esta conexao ainda for a corrente. Sem isso, a
     * conexao antiga (que morre ao ser substituida) sobrescreveria o status da
     * nova com "desconectado".
     */
    private fun updateStatusIfCurrent(client: Socket, text: String) {
        val current = synchronized(clientLock) { clientSocket === client }
        if (current) updateStatus(text)
    }

    /**
     * Roda no thread do decoder quando uma conexao nova assume o lugar da
     * anterior. Sem isto, o decoder, o CSD e as dimensoes da sessao 1 sobravam
     * para a sessao 2 e o primeiro quadro novo era descartado como corrompido.
     *
     * currentWidth/currentHeight nao sao zerados: o header da sessao nova os
     * sobrescreve antes de qualquer quadro chegar, e zerar aqui criaria uma
     * janela em que ensureDecoderConfigured() recusaria por dimensao invalida.
     */
    private fun resetSessionState() {
        stopDecoder()
        pendingCsd0 = null
        pendingCsd1 = null
        appliedCsd0 = null
        appliedCsd1 = null
        Log.i(TAG, "estado da sessao anterior descartado (gen=$sessionGeneration)")
    }

    private fun runDecoder() {
        var decoderGeneration = -1
        var lastSessionGeneration = 0
        try {
            while (running) {
                if (sessionGeneration != lastSessionGeneration) {
                    lastSessionGeneration = sessionGeneration
                    resetSessionState()
                }
                val frame = frameQueue.poll(100)
                if (decoderGeneration != surfaceGeneration) {
                    decoderGeneration = surfaceGeneration
                    stopDecoder()
                }
                if (decoder == null) {
                    ensureDecoderConfigured()
                }
                if (frame == null) {
                    decoder?.let { drainOutput(it) }
                    continue
                }
                try {
                    when (frame.type) {
                        StreamProtocol.TYPE_RESOLUTION -> {
                            val (width, height) = StreamProtocol.readResolution(frame.payload)
                            if (width > 0 && height > 0) {
                                currentWidth = width
                                currentHeight = height
                                appliedCsd0 = null
                                appliedCsd1 = null
                                stopDecoder()
                            }
                        }

                        StreamProtocol.TYPE_CODEC_CONFIG -> {
                            val blobs = StreamProtocol.readCodecConfig(frame.payload)
                            if (blobs.isNotEmpty()) {
                                pendingCsd0 = blobs.getOrNull(0)
                                pendingCsd1 = blobs.getOrNull(1)
                                if (!sameParameterSets(pendingCsd0, pendingCsd1)) {
                                    configureDecoder()
                                }
                            }
                        }

                        else -> feedDecoder(frame)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Quadro ignorado: ${e.ignoreIo()}")
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.e(TAG, "Erro no decoder: ${e.ignoreIo()}")
            updateStatus(getString(R.string.receiver_decoder_error, e.ignoreIo()))
        }
    }

    private fun sameParameterSets(csd0: ByteArray?, csd1: ByteArray?): Boolean {
        val applied0 = appliedCsd0
        val applied1 = appliedCsd1
        if (applied0 == null || csd0 == null) return false
        if (!applied0.contentEquals(csd0)) return false
        if (applied1 == null || csd1 == null) return applied1 == csd1
        return applied1.contentEquals(csd1)
    }

    private fun ensureDecoderConfigured() {
        if (decoder != null) return
        if (!surfaceReady) return
        if (!connected) return
        if (pendingCsd0 == null) return
        if (currentWidth <= 0 || currentHeight <= 0) return
        configureDecoder()
    }

    private fun configureDecoder() {
        stopDecoder()
        frameQueue.clear()
        val width = currentWidth
        val height = currentHeight
        val csd0 = pendingCsd0
        val csd1 = pendingCsd1
        if (!surfaceReady || width <= 0 || height <= 0 || csd0 == null) return
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 4 * 1024 * 1024))
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
            if (csd1 != null) {
                format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
            }
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, surfaceView.holder.surface, null, 0)
            codec.start()
            decoder = codec
            appliedCsd0 = csd0
            appliedCsd1 = csd1
            Log.i(TAG, "decoder configured ${width}x${height}")
            updateStatus(getString(R.string.receiver_streaming, width, height))
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao configurar decoder: ${e.ignoreIo()}")
            updateStatus(getString(R.string.receiver_decoder_error, e.ignoreIo()))
        }
    }

    private fun feedDecoder(frame: StreamProtocol.Frame) {
        val codec = decoder ?: return
        try {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)
                if (buffer != null) {
                    if (frame.payload.size > buffer.capacity()) {
                        // Quadro maior que o buffer de entrada do decoder (tipicamente
                        // um keyframe de movimento rapido). Alimentar um NAL truncado
                        // corromperia a imagem; descartamos e o proximo keyframe
                        // resincroniza o fluxo.
                        codec.queueInputBuffer(index, 0, 0, 0, 0)
                        Log.w(TAG, "Quadro descartado: ${frame.payload.size} > ${buffer.capacity()}")
                        drainOutput(codec)
                        return
                    }
                    buffer.clear()
                    buffer.put(frame.payload)
                    codec.queueInputBuffer(index, 0, frame.payload.size, frame.ptsMs * 1000L, 0)
                }
            }
            drainOutput(codec)
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao decodificar quadro: ${e.ignoreIo()}")
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index < 0) break
            try {
                codec.releaseOutputBuffer(index, true)
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao renderizar quadro: ${e.ignoreIo()}")
            }
        }
    }

    private fun stopDecoder() {
        val codec = decoder ?: return
        decoder = null
        try {
            codec.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao parar decoder: ${e.ignoreIo()}")
        }
        try {
            codec.release()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao liberar decoder: ${e.ignoreIo()}")
        }
    }

    private fun closeClient() {
        try {
            clientSocket?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao fechar cliente: ${e.ignoreIo()}")
        }
        clientSocket = null
    }

    private fun updateStatus(text: String) {
        mainHandler.post { statusText.text = text }
    }

    private fun toggleOverlay() {
        if (overlayPanel.visibility == View.VISIBLE) {
            overlayPanel.visibility = View.GONE
            mainHandler.removeCallbacks(hideOverlayRunnable)
        } else {
            overlayPanel.visibility = View.VISIBLE
            showOverlayTemporarily()
        }
    }

    private fun showOverlayTemporarily() {
        // Precisa rodar na UI thread: setVisibility(GONE -> VISIBLE) dispara
        // requestLayout(), que lanca CalledFromWrongThreadException chamado de
        // thread de rede. Isso derrubava o servidor na reconexao (o overlay ja
        // teria sumido aos 6s) e deixava o socket aceito sem dono.
        mainHandler.post {
            mainHandler.removeCallbacks(hideOverlayRunnable)
            overlayPanel.visibility = View.VISIBLE
            mainHandler.postDelayed(hideOverlayRunnable, OVERLAY_HIDE_DELAY_MS)
        }
    }

    private fun applyFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    private fun localIpv4Addresses(): List<String> {
        val entries = ArrayList<Pair<Int, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces == null) return entries.map { it.second }
            for (networkInterface in Collections.list(interfaces)) {
                if (!networkInterface.isUp) continue
                if (networkInterface.isLoopback) continue
                val priority = interfacePriority(networkInterface.name.orEmpty())
                for (address in Collections.list(networkInterface.inetAddresses)) {
                    if (address is java.net.Inet4Address && !address.isLoopbackAddress) {
                        val host = address.hostAddress
                        if (!host.isNullOrBlank()) entries.add(priority to host)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao obter IP local: ${e.ignoreIo()}")
        }
        val result = ArrayList<String>()
        for ((_, host) in entries.sortedBy { it.first }) {
            if (!result.contains(host)) result.add(host)
        }
        return result
    }

    private fun interfacePriority(name: String): Int {
        val lower = name.lowercase()
        return when {
            lower.startsWith("eth") || lower.startsWith("en") -> 0
            lower.startsWith("wlan") || lower.startsWith("wifi") || lower.startsWith("wl") -> 1
            lower.startsWith("rmnet") || lower.startsWith("ccmni") || lower.startsWith("pdp") -> 3
            else -> 2
        }
    }
}
