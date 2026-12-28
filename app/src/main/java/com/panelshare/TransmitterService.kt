package com.panelshare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.ComponentCallbacks
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs

class TransmitterService : Service() {

    companion object {
        const val ACTION_START = "com.panelshare.action.START_TRANSMISSION"
        const val ACTION_STOP = "com.panelshare.action.STOP_TRANSMISSION"
        const val EXTRA_HOST = "com.panelshare.extra.HOST"
        const val EXTRA_PORT = "com.panelshare.extra.PORT"
        const val EXTRA_RESULT_CODE = "com.panelshare.extra.RESULT_CODE"
        const val EXTRA_RESULT_DATA = "com.panelshare.extra.RESULT_DATA"
        const val EXTRA_QUALITY = "com.panelshare.extra.QUALITY"

        private const val TAG = "PanelShareTx"
        private const val CHANNEL_ID = "panelshare_transmission"
        private const val NOTIFICATION_ID = 18940
        private const val TIMEOUT_US = 10_000L
        private const val MAX_ATTEMPTS = 30
        private const val RETRY_DELAY_MS = 1000L
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val FRAME_RATE = 30
        private const val I_FRAME_INTERVAL = 1
        private const val MIN_WIDTH = 320
        private const val MIN_HEIGHT = 240
        private const val STABLE_START_DELAY_MS = 1500L
        private const val MIN_BITRATE = 4_000_000
        private const val SENDER_QUEUE_CAPACITY = 60
        private const val ADAPT_INTERVAL_MS = 500L
        private const val ADAPT_MIN_SCALE = 0.3

        /** Heartbeat: mantem o socket vivo quando nao ha quadros a enviar. */
        private const val HEARTBEAT_TICK_MS = 1_000L
        private const val HEARTBEAT_TICKS = 8

        /**
         * Se uma escrita ficar bloqueada por mais que isso, o link esta morto
         * (conexao meio-aberta nao gera excecao — so trava). Fechar o socket
         * derruba o write com excecao e ativa a reconexao.
         */
        private const val WRITE_STALL_MS = 10_000L
        private const val WRITE_WATCHDOG_TICK_MS = 1_000L

        /** Aviso quando o encoder para de produzir quadros. */
        private const val ENCODER_STALL_MS = 10_000L

        private const val MAX_RECONNECT_ATTEMPTS = 12
        private const val RECONNECT_DELAY_MS = 1_500L
        private const val RECONNECT_CONNECT_ATTEMPTS = 5

        /**
         * Se a conexao ficou estavel por esse tempo, uma nova queda recomeca a
         * contar as tentativas (o limite e para falhas seguidas, nao para o dia
         * inteiro).
         */
        private const val RECONNECT_RESET_MS = 60_000L
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var clientSocket: Socket? = null
    private var sender: FrameSender? = null
    private var teardownThread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var reconfigureRequested = false

    @Volatile
    private var shutdownRequested = false

    private var workerThread: Thread? = null
    private var writeWatchdogThread: Thread? = null
    private var pipelineStartedAt = 0L
    private var lastCodecConfig: ByteArray? = null
    private var configurationCallbackRegistered = false

    @Volatile
    private var foregroundActive = false

    @Volatile
    private var sessionId = 0

    @Volatile
    private var quality: StreamQuality = StreamQuality.HIGH

    private val stateLock = Any()
    private val notificationLock = Any()
    private var encoderTargetBitrate = 0
    private var bitrateScale = 1.0
    private var bitrateAdaptive = true

    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            shutdown()
        }
    }

    private val configurationCallback = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (System.currentTimeMillis() - pipelineStartedAt < STABLE_START_DELAY_MS) return
            reconfigureRequested = true
        }

        override fun onLowMemory() {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (action == ACTION_START) {
            val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
            val port = intent.getIntExtra(EXTRA_PORT, StreamProtocol.DEFAULT_PORT)
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val resultData = readResultData(intent)
            quality = StreamQuality.fromOrdinal(intent.getIntExtra(EXTRA_QUALITY, 0))
            if (host.isBlank() || resultData == null) {
                publishStatus(StreamStatus.State.ERROR, getString(R.string.status_invalid_start))
                shutdown()
                return START_NOT_STICKY
            }
            if (!startForegroundCompat()) {
                shutdown()
                return START_NOT_STICKY
            }
            startWorker(host, port, resultCode, resultData)
            return START_NOT_STICKY
        }
        shutdown()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun readResultData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    private fun startWorker(host: String, port: Int, resultCode: Int, resultData: Intent) {
        val session = ++sessionId
        shutdownRequested = false
        running = true
        reconfigureRequested = false
        lastCodecConfig = null
        val previous = workerThread
        previous?.interrupt()
        try {
            previous?.join(800)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        stopWriteWatchdog()
        closeSocket()
        sender?.stop()
        sender = null
        releasePipeline()
        registerConfigurationCallback()
        workerThread = Thread(
            { runTransmission(host, port, resultCode, resultData, session) },
            "PanelShare-Tx"
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun registerConfigurationCallback() {
        if (configurationCallbackRegistered) return
        application.registerComponentCallbacks(configurationCallback)
        configurationCallbackRegistered = true
    }

    private fun unregisterConfigurationCallback() {
        if (!configurationCallbackRegistered) return
        application.unregisterComponentCallbacks(configurationCallback)
        configurationCallbackRegistered = false
    }

    private fun runTransmission(
        host: String,
        port: Int,
        resultCode: Int,
        resultData: Intent,
        session: Int
    ) {
        val targetLabel = "$host:$port"
        try {
            Log.i(TAG, "session $session start -> $targetLabel")
            publishStatus(StreamStatus.State.CONNECTING, getString(R.string.status_connecting, targetLabel))
            val projectionInstance = createProjection(resultCode, resultData)
            projection = projectionInstance
            pipelineStartedAt = System.currentTimeMillis()

            var headerSent = false
            var reconnectAttempt = 0
            var connectedAt = 0L
            var stream: DataOutputStream? = null
            var frameSender: FrameSender? = null

            while (isSessionActive(session)) {
                try {
                    if (clientSocket == null) {
                        val socket = connectWithRetry(
                            host,
                            port,
                            session,
                            if (reconnectAttempt == 0) MAX_ATTEMPTS else RECONNECT_CONNECT_ATTEMPTS
                        )
                        clientSocket = socket
                        val newStream = DataOutputStream(
                            BufferedOutputStream(socket.getOutputStream(), 256 * 1024)
                        )
                        val newSender = FrameSender(newStream)
                        stream = newStream
                        frameSender = newSender
                        sender = newSender
                        // Socket novo, header novo: o receptor so aceita a stream
                        // se o cabecalho for o primeiro byte de cada conexao.
                        headerSent = false
                        newSender.start()
                        startWriteWatchdog(session)
                        if (reconnectAttempt == 0) {
                            publishStatus(
                                StreamStatus.State.CONNECTED,
                                getString(R.string.status_connected)
                            )
                        } else {
                            publishStatus(
                                StreamStatus.State.CONNECTED,
                                getString(R.string.status_reconnected)
                            )
                        }
                        connectedAt = System.currentTimeMillis()
                        Log.i(TAG, "connected $host:$port (session $session)")
                    }

                    val activeStream = stream
                        ?: throw IOException(getString(R.string.status_stopped))
                    val activeSender = frameSender
                        ?: throw IOException(getString(R.string.status_stopped))

                    while (isSessionActive(session)) {
                        val size = computeCaptureSize()
                        val handle = createEncoder(size.width, size.height)
                        encoder = handle.codec
                        encoderSurface = handle.surface
                        createVirtualDisplay(
                            projectionInstance,
                            handle.width,
                            handle.height,
                            size.densityDpi
                        )
                        pipelineStartedAt = System.currentTimeMillis()
                        lastCodecConfig = null
                        bitrateScale = 1.0
                        // O header precisa ser o primeiro byte do socket. Gravar aqui,
                        // antes do FrameSender poder enfileirar qualquer quadro, garante
                        // a ordem mesmo que o encoder nunca emita
                        // INFO_OUTPUT_FORMAT_CHANGED (foi isso que deixou o receptor
                        // preso em "Aguardando conexao"). Profile/level vao zerados:
                        // o receptor le apenas width/height.
                        if (!headerSent) {
                            synchronized(activeStream) {
                                StreamProtocol.writeStreamHeader(
                                    activeStream,
                                    handle.width,
                                    handle.height,
                                    0,
                                    0
                                )
                            }
                            headerSent = true
                            activeSender.markHeaderSent()
                            Log.i(TAG, "header written ${handle.width}x${handle.height}")
                        }
                        encodeLoop(activeStream, activeSender, headerSent, session)
                        headerSent = true
                        releasePipeline()
                        reconfigureRequested = false
                    }
                    break
                } catch (e: Exception) {
                    releasePipeline()
                    // Fecha o socket primeiro: um write bloqueado so desbloqueia
                    // quando o socket cai.
                    closeSocket()
                    frameSender?.stop()
                    sender = null
                    frameSender = null
                    stream = null
                    stopWriteWatchdog()

                    if (!isSessionActive(session)) throw e
                    if (!isRecoverable(e)) throw e

                    // Sessao que ficou estavel reinicia a contagem de tentativas.
                    if (System.currentTimeMillis() - connectedAt >= RECONNECT_RESET_MS) {
                        reconnectAttempt = 0
                    }
                    reconnectAttempt++
                    if (reconnectAttempt > MAX_RECONNECT_ATTEMPTS) throw e
                    Log.w(
                        TAG,
                        "Transmissao interrompida (${e.ignoreIo()}) — reconectando " +
                            "($reconnectAttempt/$MAX_RECONNECT_ATTEMPTS)"
                    )
                    publishStatus(
                        StreamStatus.State.CONNECTING,
                        getString(
                            R.string.status_reconnecting,
                            reconnectAttempt,
                            MAX_RECONNECT_ATTEMPTS
                        )
                    )
                    // A nova conexao precisa receber o header da stream de novo.
                    headerSent = false
                    try {
                        Thread.sleep(RECONNECT_DELAY_MS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException(getString(R.string.status_stopped))
                    }
                }
            }
        } catch (e: Exception) {
            if (!shutdownRequested && sessionId == session) {
                Log.e(TAG, "Falha na transmissao: ${e.ignoreIo()}")
                publishStatus(StreamStatus.State.ERROR, e.ignoreIo())
            }
        } finally {
            stopWriteWatchdog()
            releasePipeline()
            sender?.stop()
            sender = null
            closeSocket()
            try {
                projection?.unregisterCallback(projectionCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao remover callback: ${e.ignoreIo()}")
            }
            try {
                projection?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao encerrar projecao: ${e.ignoreIo()}")
            }
            projection = null
            if (sessionId == session) {
                running = false
                if (!shutdownRequested) {
                    removeNotificationNow()
                    stopSelf()
                }
            }
        }
    }

    private fun isSessionActive(session: Int): Boolean {
        return running && !shutdownRequested && sessionId == session
    }

    /**
     * Falhas de rede sao recuperaveis por reconexao; falhas de pipeline
     * (encoder, projecao) nao — nessas reconectar nao resolve nada.
     */
    private fun isRecoverable(e: Exception): Boolean = e is IOException

    /**
     * Se o write() do sender ficar bloqueado por WRITE_STALL_MS, o link esta
     * morto (uma conexao meio-aberta nao gera excecao: apenas trava). Fechar
     * o socket derruba o write com excecao e ativa o caminho de reconexao.
     */
    private fun startWriteWatchdog(session: Int) {
        stopWriteWatchdog()
        writeWatchdogThread = Thread({
            while (isSessionActive(session)) {
                try {
                    Thread.sleep(WRITE_WATCHDOG_TICK_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
                val current = sender ?: continue
                val stall = current.writeStallMs
                if (stall > WRITE_STALL_MS) {
                    Log.w(TAG, "Escrita bloqueada ha ${stall}ms — fechando socket")
                    closeSocket()
                }
            }
        }, "PanelShare-WriteWatchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopWriteWatchdog() {
        val current = writeWatchdogThread
        writeWatchdogThread = null
        current?.interrupt()
        try {
            current?.join(500)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun createProjection(resultCode: Int, resultData: Intent): MediaProjection {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val instance = manager.getMediaProjection(resultCode, resultData)
        instance.registerCallback(projectionCallback, mainHandler)
        return instance
    }

    private fun connectWithRetry(
        host: String,
        port: Int,
        session: Int,
        maxAttempts: Int = MAX_ATTEMPTS
    ): Socket {
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            if (!isSessionActive(session)) throw IOException(getString(R.string.status_stopped))
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                socket.tcpNoDelay = true
                // Evita que o roteador derrube a conexao por ociosidade.
                socket.keepAlive = true
                socket.sendBufferSize = 256 * 1024
                socket.receiveBufferSize = 64 * 1024
                return socket
            } catch (e: Exception) {
                lastError = e
                try {
                    socket?.close()
                } catch (ignored: Exception) {
                }
                if (!isSessionActive(session)) throw IOException(getString(R.string.status_stopped))
                publishStatus(
                    StreamStatus.State.CONNECTING,
                    getString(R.string.status_retry, attempt, maxAttempts)
                )
                try {
                    Thread.sleep(RETRY_DELAY_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException(getString(R.string.status_stopped))
                }
            }
        }
        throw IOException(getString(R.string.status_connect_failed, host, port, lastError?.ignoreIo().orEmpty()))
    }

    private fun encodeLoop(
        stream: DataOutputStream,
        frameSender: FrameSender,
        headerSent: Boolean,
        session: Int
    ) {
        val codec = encoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var localHeaderSent = headerSent
        var framesSent = 0L
        var lastAdaptAt = 0L
        var lastOutputAt = System.currentTimeMillis()
        var stallReported = false

        while (isSessionActive(session) && !reconfigureRequested) {
            frameSender.throwIfFailed()
            val index = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    val idleFor = System.currentTimeMillis() - lastOutputAt
                    if (framesSent > 0 && idleFor > ENCODER_STALL_MS && !stallReported) {
                        stallReported = true
                        Log.w(TAG, "Encoder sem saida ha ${idleFor}ms")
                        publishStatus(
                            StreamStatus.State.STREAMING,
                            getString(R.string.status_encoder_stall)
                        )
                    }
                }

                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    lastOutputAt = System.currentTimeMillis()
                    if (stallReported) {
                        stallReported = false
                        publishStatus(StreamStatus.State.STREAMING, getString(R.string.status_streaming))
                    }
                    val format = codec.outputFormat
                    val outWidth = format.optInteger(MediaFormat.KEY_WIDTH, 0)
                    val outHeight = format.optInteger(MediaFormat.KEY_HEIGHT, 0)
                    if (!localHeaderSent) {
                        // O header e gravado direto no stream, enquanto o
                        // FrameSender grava quadros por outra thread: sincronizar
                        // no stream evita intercalar os dois escritores.
                        synchronized(stream) {
                            StreamProtocol.writeStreamHeader(
                                stream,
                                outWidth,
                                outHeight,
                                format.optInteger(MediaFormat.KEY_PROFILE, 0),
                                format.optInteger(MediaFormat.KEY_LEVEL, 0)
                            )
                        }
                        localHeaderSent = true
                        frameSender.markHeaderSent()
                    } else {
                        frameSender.enqueue(
                            StreamProtocol.Frame(
                                StreamProtocol.TYPE_RESOLUTION,
                                0L,
                                StreamProtocol.buildResolutionPayload(outWidth, outHeight)
                            )
                        )
                    }
                    sendCodecConfigFromFormat(frameSender, format)
                }

                index >= 0 -> {
                    lastOutputAt = System.currentTimeMillis()
                    if (stallReported) {
                        stallReported = false
                        publishStatus(
                            StreamStatus.State.STREAMING,
                            getString(R.string.status_streaming)
                        )
                    }
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && bufferInfo.size > 0) {
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        val data = ByteArray(bufferInfo.size)
                        buffer.get(data)
                        val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val isKeyFrame = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (isConfig) {
                            sendCodecConfig(frameSender, data)
                        } else {
                            val type = if (isKeyFrame) {
                                StreamProtocol.TYPE_KEYFRAME
                            } else {
                                StreamProtocol.TYPE_DELTA
                            }
                            frameSender.enqueue(
                                StreamProtocol.Frame(
                                    type,
                                    bufferInfo.presentationTimeUs / 1000L,
                                    data
                                )
                            )
                        }
                        framesSent++
                        if (framesSent == 1L) {
                            Log.i(TAG, "first frame sent (${data.size} bytes)")
                            publishStatus(StreamStatus.State.STREAMING, getString(R.string.status_streaming))
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastAdaptAt >= ADAPT_INTERVAL_MS) {
                            lastAdaptAt = now
                            adaptBitrate(codec, frameSender)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    /**
     * Ajusta a taxa de bits conforme a ocupacao da fila de envio.
     * Sem isso, um movimento rapido dispara picos de bitrate que lotam a
     * rede, bloqueiam a gravacao no socket e fazem o encoder estourar a
     * fila de saida — derrubando a conexao.
     */
    private fun adaptBitrate(codec: MediaCodec, frameSender: FrameSender) {
        if (!bitrateAdaptive || encoderTargetBitrate <= 0) return
        val depth = frameSender.depth
        val highWater = SENDER_QUEUE_CAPACITY * 2 / 3
        val lowWater = SENDER_QUEUE_CAPACITY / 10
        val newScale = when {
            depth >= highWater -> (bitrateScale * 0.7).coerceAtLeast(ADAPT_MIN_SCALE)
            depth <= lowWater && bitrateScale < 1.0 -> (bitrateScale / 0.7).coerceAtMost(1.0)
            else -> return
        }
        if (abs(newScale - bitrateScale) < 0.01) return
        bitrateScale = newScale
        val target = (encoderTargetBitrate * newScale).toInt().coerceAtLeast(500_000)
        try {
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target)
            codec.setParameters(params)
            Log.d(TAG, "Bitrate adaptado para $target (fila=$depth)")
        } catch (e: Exception) {
            bitrateAdaptive = false
            Log.w(TAG, "Encoder sem suporte a bitrate adaptativo: ${e.ignoreIo()}")
        }
    }

    private fun sendCodecConfigFromFormat(frameSender: FrameSender, format: MediaFormat) {
        val csd0 = format.byteBufferValue("csd-0")
        val csd1 = format.byteBufferValue("csd-1")
        val combined = ByteArray((csd0?.size ?: 0) + (csd1?.size ?: 0))
        var offset = 0
        csd0?.let {
            System.arraycopy(it, 0, combined, offset, it.size)
            offset += it.size
        }
        csd1?.let {
            System.arraycopy(it, 0, combined, offset, it.size)
        }
        if (combined.isEmpty()) return
        val (sps, pps) = StreamProtocol.extractParameterSets(combined)
        enqueueCodecConfig(frameSender, sps ?: csd0, pps ?: csd1)
    }

    private fun sendCodecConfig(frameSender: FrameSender, raw: ByteArray) {
        if (raw.isEmpty()) return
        val (sps, pps) = StreamProtocol.extractParameterSets(raw)
        val fallback = if (sps == null && pps == null && !StreamProtocol.hasStartCode(raw)) raw else null
        enqueueCodecConfig(frameSender, sps ?: fallback, pps)
    }

    private fun enqueueCodecConfig(frameSender: FrameSender, sps: ByteArray?, pps: ByteArray?) {
        val payload = StreamProtocol.buildCodecConfig(sps, pps)
        if (payload.isEmpty()) return
        val previous = lastCodecConfig
        if (previous != null && previous.contentEquals(payload)) return
        lastCodecConfig = payload
        frameSender.enqueue(
            StreamProtocol.Frame(StreamProtocol.TYPE_CODEC_CONFIG, 0L, payload)
        )
    }

    private fun createEncoder(width: Int, height: Int): EncoderHandle {
        var lastError: Exception? = null
        for (scale in SCALE_FACTORS) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val (widthAlign, heightAlign) = codecAlignment(codec)
                val candidateWidth = alignTo((width * scale).toInt(), widthAlign).coerceAtLeast(MIN_WIDTH)
                val candidateHeight = alignTo((height * scale).toInt(), heightAlign).coerceAtLeast(MIN_HEIGHT)
                if (!isSizeSupported(codec, candidateWidth, candidateHeight)) {
                    codec.release()
                    continue
                }
                val surface = configureEncoder(codec, candidateWidth, candidateHeight)
                return EncoderHandle(codec, surface, candidateWidth, candidateHeight)
            } catch (e: Exception) {
                lastError = e
                try {
                    codec?.release()
                } catch (ignored: Exception) {
                }
            }
        }
        // IllegalStateException (e nao IOException) para que uma falha de
        // encoder nao seja confundida com falha de rede e dispare reconexao.
        throw IllegalStateException(getString(R.string.status_encoder_error, lastError?.ignoreIo().orEmpty()))
    }

    private fun configureEncoder(codec: MediaCodec, width: Int, height: Int): Surface {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        encoderTargetBitrate = calculateBitrate(width, height)
        bitrateScale = 1.0
        bitrateAdaptive = true
        format.setInteger(MediaFormat.KEY_BIT_RATE, encoderTargetBitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        return surface
    }

    private fun isSizeSupported(codec: MediaCodec, width: Int, height: Int): Boolean {
        return try {
            val capabilities = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val video = capabilities?.videoCapabilities
            video == null || video.isSizeSupported(width, height)
        } catch (e: Exception) {
            true
        }
    }

    private fun calculateBitrate(width: Int, height: Int): Int {
        val raw = width.toLong() * height * FRAME_RATE * quality.bitsPerPixel
        return raw.toLong().coerceIn(MIN_BITRATE.toLong(), quality.maxBitrate.toLong()).toInt()
    }

    private fun align(value: Int): Int {
        val aligned = (value / 16) * 16
        return if (aligned <= 0) 16 else aligned
    }

    private fun codecAlignment(codec: MediaCodec): Pair<Int, Int> {
        return try {
            val capabilities = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val video = capabilities?.videoCapabilities
            if (video != null) video.widthAlignment to video.heightAlignment else 16 to 16
        } catch (e: Exception) {
            16 to 16
        }
    }

    private fun alignTo(value: Int, alignment: Int): Int {
        if (alignment <= 1) return value
        val aligned = (value / alignment) * alignment
        return if (aligned <= 0) alignment else aligned
    }

    private fun createVirtualDisplay(
        projectionInstance: MediaProjection,
        width: Int,
        height: Int,
        densityDpi: Int
    ) {
        virtualDisplay = projectionInstance.createVirtualDisplay(
            "PanelShare",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            encoderSurface,
            null,
            null
        )
    }

    private fun computeCaptureSize(): CaptureSize {
        val display = defaultDisplay()
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        val rotation = display.rotation
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val swap = width
            width = height
            height = swap
        }
        val scale = minOf(
            1f,
            minOf(quality.maxWidth / width.toFloat(), quality.maxHeight / height.toFloat())
        )
        return CaptureSize(
            align((width * scale).toInt()).coerceAtLeast(MIN_WIDTH),
            align((height * scale).toInt()).coerceAtLeast(MIN_HEIGHT),
            metrics.densityDpi
        )
    }

    private fun defaultDisplay(): Display {
        val manager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        return manager.getDisplay(Display.DEFAULT_DISPLAY)
    }

    private fun releasePipeline() {
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao liberar display virtual: ${e.ignoreIo()}")
        }
        virtualDisplay = null
        try {
            encoder?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao parar encoder: ${e.ignoreIo()}")
        }
        try {
            encoder?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao liberar encoder: ${e.ignoreIo()}")
        }
        encoder = null
        try {
            encoderSurface?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao liberar surface: ${e.ignoreIo()}")
        }
        encoderSurface = null
    }

    private fun closeSocket() {
        try {
            clientSocket?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao fechar socket: ${e.ignoreIo()}")
        }
        clientSocket = null
    }

    private fun publishStatus(state: StreamStatus.State, message: String) {
        StreamStatus.update(state, message)
        updateNotification()
    }

    private fun publishStopped() {
        if (StreamStatus.state != StreamStatus.State.ERROR) {
            StreamStatus.update(StreamStatus.State.STOPPED, "")
        }
    }

    private fun updateNotification() {
        synchronized(notificationLock) {
            if (!foregroundActive) return
            try {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(NOTIFICATION_ID, buildNotification())
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao atualizar notificacao: ${e.ignoreIo()}")
            }
        }
    }

    /**
     * Remove a notificacao de forma idempotente e sem corrida.
     *
     * Antes, o stopForeground rodava por ultimo (depois de juntar a thread de
     * trabalho e liberar o encoder, operacoes que podem travar); se isso
     * acontecia, a notificacao ficava para sempre. E, como o segundo shutdown
     * (ex.: botao da propria notificacao) retornava cedo, nao havia mais
     * quem a removesse. Agora a notificacao morre primeiro, sempre.
     */
    private fun removeNotificationNow() {
        synchronized(notificationLock) {
            foregroundActive = false
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao remover foreground: ${e.ignoreIo()}")
            }
            try {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.cancel(NOTIFICATION_ID)
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao cancelar notificacao: ${e.ignoreIo()}")
            }
        }
    }

    private fun shutdown() {
        val firstTime: Boolean
        synchronized(stateLock) {
            firstTime = !shutdownRequested
            shutdownRequested = true
            running = false
            removeNotificationNow()
        }
        unregisterConfigurationCallback()
        if (!firstTime) return
        val sessionAtShutdown = sessionId
        val previousWorker = workerThread
        val teardown = Thread({
            if (sessionId != sessionAtShutdown) return@Thread
            stopWriteWatchdog()
            closeSocket()
            previousWorker?.interrupt()
            try {
                previousWorker?.join(2500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            sender?.stop()
            sender = null
            releasePipeline()
            try {
                projection?.unregisterCallback(projectionCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao remover callback: ${e.ignoreIo()}")
            }
            try {
                projection?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao encerrar projecao: ${e.ignoreIo()}")
            }
            projection = null
            publishStopped()
            if (sessionId == sessionAtShutdown) {
                stopSelf()
            }
        }, "PanelShare-Teardown").apply {
            isDaemon = true
            start()
        }
        teardownThread = teardown
    }

    private fun startForegroundCompat(): Boolean {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            synchronized(notificationLock) {
                foregroundActive = true
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao iniciar foreground: ${e.ignoreIo()}")
            publishStatus(StreamStatus.State.ERROR, e.ignoreIo())
            false
        }
    }

    private fun buildNotification(): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(notificationText())
            .setSmallIcon(R.drawable.ic_stat_share)
            .setOngoing(true)
            .setContentIntent(contentPendingIntent())
        builder.addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat_share),
                getString(R.string.btn_stop),
                stopPendingIntent()
            ).build()
        )
        return builder.build()
    }

    private fun notificationText(): String {
        return when (StreamStatus.state) {
            StreamStatus.State.CONNECTING -> getString(R.string.notification_connecting)
            StreamStatus.State.CONNECTED -> getString(R.string.notification_connected)
            StreamStatus.State.STREAMING -> getString(R.string.notification_text)
            StreamStatus.State.ERROR -> getString(R.string.notification_error, StreamStatus.message)
            else -> getString(R.string.notification_text)
        }
    }

    private fun contentPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopPendingIntent(): PendingIntent {
        val intent = Intent(this, TransmitterService::class.java).apply {
            action = ACTION_STOP
        }
        return PendingIntent.getService(
            this,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun MediaFormat.optInteger(key: String, fallback: Int): Int {
        return try {
            if (containsKey(key)) getInteger(key) else fallback
        } catch (e: Exception) {
            fallback
        }
    }

    private fun MediaFormat.byteBufferValue(key: String): ByteArray? {
        return try {
            if (!containsKey(key)) return null
            val source = getByteBuffer(key) ?: return null
            val copy = source.duplicate()
            val bytes = ByteArray(copy.remaining())
            copy.get(bytes)
            bytes
        } catch (e: Exception) {
            null
        }
    }

    private data class EncoderHandle(
        val codec: MediaCodec,
        val surface: Surface,
        val width: Int,
        val height: Int
    )

    private data class CaptureSize(val width: Int, val height: Int, val densityDpi: Int)

    /**
     * Thread dedicada a escrita no socket.
     *
     * O encoder nunca escreve na rede diretamente: ele apenas enfileira.
     * Assim, uma rede lenta (movimento rapido = quadros grandes) enche a
     * fila e passa a descartar quadros antigos em vez de bloquear a
     * gravacao — que, bloqueada, esgotaria os buffers de saida do encoder e
     * derrubaria a conexao.
     */
    private inner class FrameSender(private val out: DataOutputStream) {

        private val queue = FrameQueue(SENDER_QUEUE_CAPACITY)

        @Volatile
        var failure: Exception? = null
            private set

        @Volatile
        private var active = true

        /** So comeca a mandar heartbeat depois que o header da stream saiu. */
        @Volatile
        private var headerWritten = false

        /** Momento em que a escrita em curso comecou (0 = nenhuma). */
        @Volatile
        private var writeStartedAt = 0L

        private var thread: Thread? = null

        val depth: Int
            get() = queue.size

        /** Idade da escrita em curso. > 0 significa write() bloqueado ha isso. */
        val writeStallMs: Long
            get() {
                val started = writeStartedAt
                return if (started == 0L) 0L else System.currentTimeMillis() - started
            }

        fun start() {
            thread = Thread({ run() }, "PanelShare-Sender").apply {
                isDaemon = true
                start()
            }
        }

        fun markHeaderSent() {
            headerWritten = true
        }

        fun enqueue(frame: StreamProtocol.Frame) {
            if (!active || failure != null) return
            queue.offer(frame)
        }

        fun throwIfFailed() {
            failure?.let { throw it }
        }

        fun stop() {
            active = false
            val current = thread
            thread = null
            current?.interrupt()
            try {
                current?.join(1500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            queue.clear()
        }

        private fun run() {
            var idleTicks = 0
            try {
                while (active) {
                    val frame = queue.poll(HEARTBEAT_TICK_MS)
                    if (frame == null) {
                        // Ocioso: manda um heartbeat para o roteador nao derrubar
                        // o socket por inatividade (e para o receptor saber que
                        // a conexao ainda esta viva).
                        if (headerWritten && ++idleTicks >= HEARTBEAT_TICKS) {
                            idleTicks = 0
                            write(
                                StreamProtocol.Frame(
                                    StreamProtocol.TYPE_KEEPALIVE,
                                    0L,
                                    ByteArray(0)
                                )
                            )
                        }
                        continue
                    }
                    idleTicks = 0
                    write(frame)
                }
            } catch (e: Exception) {
                if (active) {
                    failure = e
                    Log.w(TAG, "Falha ao enviar quadro: ${e.ignoreIo()}")
                }
            }
        }

        private fun write(frame: StreamProtocol.Frame) {
            writeStartedAt = System.currentTimeMillis()
            try {
                // Sincroniza com o header, que e gravado por outra thread.
                synchronized(out) {
                    StreamProtocol.writeFrame(out, frame.type, frame.ptsMs, frame.payload)
                    out.flush()
                }
            } finally {
                writeStartedAt = 0L
            }
        }
    }

    private val SCALE_FACTORS = floatArrayOf(1f, 0.75f, 0.5f, 0.375f, 0.25f)
}
