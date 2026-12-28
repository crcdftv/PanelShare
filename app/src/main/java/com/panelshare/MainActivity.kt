package com.panelshare

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import java.io.File

class MainActivity : Activity() {

    private lateinit var homePanel: View
    private lateinit var transmitterPanel: View
    private lateinit var ipEdit: EditText
    private lateinit var statusText: TextView
    private lateinit var qualitySpinner: Spinner
    private lateinit var peerContainer: LinearLayout
    private lateinit var recentContainer: LinearLayout
    private lateinit var recentLabel: TextView
    private lateinit var updateStatusText: TextView

    private var projectionResultCode = 0
    private var projectionResultData: Intent? = null
    private var pendingHost = ""
    private var pendingPort = StreamProtocol.DEFAULT_PORT
    private var pendingLabel = ""
    private var serviceRunning = false
    private var selectedQuality = StreamQuality.HIGH
    private var castMinimized = false
    private lateinit var btnStop: Button

    private var updateBusy = false
    private var updateDialogShowing = false
    private var pendingInstall: File? = null

    private val statusListener = StreamStatus.Listener { state, message ->
        runOnUiThread { renderStatus(state, message) }
    }

    private val peerListener = PeerDiscovery.Listener { peers ->
        runOnUiThread { renderPeers(peers) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        homePanel = findViewById(R.id.homePanel)
        transmitterPanel = findViewById(R.id.transmitterPanel)
        ipEdit = findViewById(R.id.ipEdit)
        statusText = findViewById(R.id.statusText)
        qualitySpinner = findViewById(R.id.qualitySpinner)
        peerContainer = findViewById(R.id.peerContainer)
        recentContainer = findViewById(R.id.recentContainer)
        recentLabel = findViewById(R.id.recentLabel)
        updateStatusText = findViewById(R.id.updateStatusText)

        setupQualitySpinner()

        findViewById<Button>(R.id.btnTransmit).setOnClickListener { showTransmitterPanel() }
        findViewById<Button>(R.id.btnReceive).setOnClickListener {
            startActivity(Intent(this, ReceiverActivity::class.java))
        }
        findViewById<Button>(R.id.btnConnect).setOnClickListener { onConnectClicked() }
        btnStop = findViewById(R.id.btnStop)
        btnStop.setOnClickListener { onStopClicked() }
        btnStop.visibility = View.GONE
        findViewById<Button>(R.id.btnBack).setOnClickListener { onBackClicked() }
        findViewById<TextView>(R.id.btnCheckUpdate).setOnClickListener { checkForUpdates(force = true) }

        requestNotificationPermissionIfNeeded()
        checkForUpdates(force = false)
    }

    override fun onStart() {
        super.onStart()
        StreamStatus.setListener(statusListener)
        PeerDiscovery.addListener(peerListener)
    }

    override fun onStop() {
        PeerDiscovery.removeListener(peerListener)
        StreamStatus.setListener(null)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val state = StreamStatus.state
        renderStatus(state, StreamStatus.message)
        if (pendingInstall != null && Updater.canInstall(this)) {
            launchInstaller()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROJECTION) return
        if (resultCode == RESULT_OK && data != null) {
            projectionResultCode = resultCode
            projectionResultData = data
            startTransmitterService()
        } else {
            setStatus(getString(R.string.status_permission_denied))
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (transmitterPanel.visibility == View.VISIBLE) {
            onBackClicked()
        } else {
            super.onBackPressed()
        }
    }

    private fun showTransmitterPanel() {
        homePanel.visibility = View.GONE
        transmitterPanel.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setStatus(getString(R.string.status_idle))
        PeerDiscovery.startListening()
        renderRecentTargets()
        ipEdit.requestFocus()
    }

    private fun showHomePanel() {
        transmitterPanel.visibility = View.GONE
        homePanel.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun onBackClicked() {
        if (serviceRunning) {
            stopTransmitterService()
        }
        showHomePanel()
    }

    private fun onConnectClicked() {
        val target = parseTarget(ipEdit.text.toString().trim())
        if (target == null) {
            setStatus(getString(R.string.status_invalid_ip))
            return
        }
        pendingHost = target.first
        pendingPort = target.second
        pendingLabel = "$pendingHost:$pendingPort"
        if (projectionResultData == null) {
            requestProjectionPermission()
        } else {
            startTransmitterService()
        }
    }

    private fun onStopClicked() {
        stopTransmitterService()
        setStatus(getString(R.string.status_stopped))
    }

    private fun requestProjectionPermission() {
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION)
        } catch (e: Exception) {
            setStatus(getString(R.string.status_permission_error, e.ignoreIo()))
        }
    }

    private fun startTransmitterService() {
        val data = projectionResultData
        if (data == null) {
            setStatus(getString(R.string.status_permission_denied))
            return
        }
        val intent = Intent(this, TransmitterService::class.java).apply {
            action = TransmitterService.ACTION_START
            putExtra(TransmitterService.EXTRA_HOST, pendingHost)
            putExtra(TransmitterService.EXTRA_PORT, pendingPort)
            putExtra(TransmitterService.EXTRA_RESULT_CODE, projectionResultCode)
            putExtra(TransmitterService.EXTRA_RESULT_DATA, data)
            putExtra(TransmitterService.EXTRA_QUALITY, selectedQuality.ordinal)
        }
        serviceRunning = true
        castMinimized = false
        try {
            startForegroundService(intent)
            setStopVisible(true)
            setStatus(getString(R.string.status_connecting, pendingLabel))
        } catch (e: Exception) {
            serviceRunning = false
            setStopVisible(false)
            setStatus(getString(R.string.status_permission_error, e.ignoreIo()))
        }
    }

    private fun stopTransmitterService() {
        serviceRunning = false
        // O consentimento de captura vale para um Intent so: zerar aqui evita
        // reaproveitar um MediaProjection ja revogado no proximo CONECTAR.
        projectionResultData = null
        castMinimized = false
        setStopVisible(false)
        try {
            stopService(Intent(this, TransmitterService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao parar servico: ${e.ignoreIo()}")
        }
        StreamStatus.reset()
    }

    /** ENCERRAR so faz sentido com uma transmissao em andamento. */
    private fun setStopVisible(visible: Boolean) {
        btnStop.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun renderStatus(state: StreamStatus.State, message: String) {
        val text = when (state) {
            StreamStatus.State.IDLE -> getString(R.string.status_idle)
            StreamStatus.State.CONNECTING -> getString(R.string.status_connecting, pendingLabel)
            StreamStatus.State.CONNECTED -> getString(R.string.status_connected)
            StreamStatus.State.STREAMING -> getString(R.string.status_streaming)
            StreamStatus.State.ERROR -> getString(R.string.status_error, message)
            StreamStatus.State.STOPPED -> getString(R.string.status_stopped)
        }
        if (state == StreamStatus.State.CONNECTED && pendingLabel.isNotBlank()) {
            rememberTarget(pendingLabel)
        }
        if (state == StreamStatus.State.ERROR || state == StreamStatus.State.STOPPED) {
            projectionResultData = null
            setStopVisible(false)
        }
        // Assim que a imagem comeca a circular, o painel sai de cima: quem esta
        // transmitindo quer ver a TV, nao o proprio app. Volta so quando o
        // usuario reabrir o painel (castMinimized zerado em startTransmitterService).
        if (state == StreamStatus.State.STREAMING && !castMinimized) {
            castMinimized = true
            moveTaskToBack(true)
        }
        setStatus(text)
    }

    private fun setStatus(text: String) {
        statusText.text = text
    }

    private fun setupQualitySpinner() {
        val adapter = ArrayAdapter.createFromResource(
            this,
            R.array.quality_options,
            android.R.layout.simple_spinner_item
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        qualitySpinner.adapter = adapter
        qualitySpinner.setSelection(StreamQuality.HIGH.ordinal)
        qualitySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                selectedQuality = StreamQuality.fromOrdinal(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
            }
        }
    }

    private fun renderPeers(peers: List<PeerDiscovery.Peer>) {
        peerContainer.removeAllViews()
        if (peers.isEmpty()) {
            val empty = TextView(this)
            empty.text = getString(R.string.peer_none)
            empty.setTextColor(getColor(R.color.text_secondary))
            empty.textSize = 16f
            empty.setPadding(0, 24, 0, 24)
            peerContainer.addView(empty)
            return
        }
        for (peer in peers.take(6)) {
            val row = TextView(this)
            row.text = getString(R.string.peer_row, peer.address, peer.port, peer.model)
            row.setTextColor(getColor(R.color.text_primary))
            row.textSize = 18f
            row.setPadding(28, 22, 28, 22)
            row.setBackgroundResource(R.drawable.peer_row_background)
            val layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            layoutParams.topMargin = 8
            row.layoutParams = layoutParams
            row.setOnClickListener {
                val target = "${peer.address}:${peer.port}"
                ipEdit.setText(target)
                ipEdit.setSelection(target.length)
                setStatus(getString(R.string.peer_selected, peer.address, peer.port))
                onConnectClicked()
            }
            peerContainer.addView(row)
        }
    }

    /**
     * Destinos usados anteriormente, persistidos entre sessoes.
     *
     * A descoberta automatica so funciona na mesma sub-rede (broadcast nao
     * atravessa roteador/VLAN). Como os painéis podem estar em redes
     * diferentes, lembrar do ultimo endereço usado evita digitar o IP da TV
     * toda vez.
     */
    private fun loadRecentTargets(): List<String> {
        val raw = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(PREFS_RECENT_TARGETS, "")
            .orEmpty()
        return raw.split(',').map { it.trim() }.filter { it.isNotBlank() }.take(MAX_RECENT_TARGETS)
    }

    private fun rememberTarget(target: String) {
        if (target.isBlank()) return
        val updated = ArrayList<String>()
        updated.add(target)
        for (existing in loadRecentTargets()) {
            if (existing != target) updated.add(existing)
        }
        while (updated.size > MAX_RECENT_TARGETS) {
            updated.removeAt(updated.size - 1)
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(PREFS_RECENT_TARGETS, updated.joinToString(","))
            .apply()
        renderRecentTargets()
    }

    private fun renderRecentTargets() {
        val targets = loadRecentTargets()
        recentContainer.removeAllViews()
        recentLabel.visibility = if (targets.isEmpty()) View.GONE else View.VISIBLE
        if (targets.isEmpty()) return
        for (target in targets) {
            val row = TextView(this)
            row.text = target
            row.setTextColor(getColor(R.color.text_primary))
            row.textSize = 18f
            row.setPadding(28, 22, 28, 22)
            row.setBackgroundResource(R.drawable.peer_row_background)
            val layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            layoutParams.topMargin = 8
            row.layoutParams = layoutParams
            row.setOnClickListener {
                ipEdit.setText(target)
                ipEdit.setSelection(target.length)
                setStatus(getString(R.string.peer_selected_target, target))
                onConnectClicked()
            }
            recentContainer.addView(row)
        }
    }

    /**
     * Consulta o GitHub Releases em background.
     *
     * A checagem automatica e limitada a uma a cada [UPDATE_CHECK_INTERVAL_MS]
     * para nao estourar o rate limit da API publica do GitHub (60 req/h por IP).
     * O botão "Verificar atualizações" sempre força a consulta.
     */
    private fun checkForUpdates(force: Boolean) {
        if (updateBusy) return
        if (!force && !shouldAutoCheck()) return
        updateBusy = true
        if (force) setUpdateStatus(getString(R.string.update_checking))
        val current = currentVersion()
        Updater.check(current) { result ->
            runOnUiThread {
                updateBusy = false
                when (result) {
                    is Updater.CheckResult.Found -> showUpdateDialog(result.available, current)
                    Updater.CheckResult.None -> if (force) {
                        setUpdateStatus(getString(R.string.update_none, current))
                    }
                    Updater.CheckResult.Failed -> if (force) {
                        setUpdateStatus(getString(R.string.update_failed))
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(available: Updater.Available, current: String) {
        if (updateDialogShowing || isFinishing || isDestroyed) return
        updateDialogShowing = true
        val message = buildString {
            append(getString(R.string.update_message, available.version, current))
            val notes = available.notes.trim()
            if (notes.isNotEmpty()) {
                append("\n\n")
                append(notes.take(400))
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.update_title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(R.string.update_btn) { _, _ -> startUpdate(available) }
            .setNegativeButton(R.string.update_later) { dialog, _ -> dialog.dismiss() }
            .setOnDismissListener { updateDialogShowing = false }
            .show()
    }

    private fun startUpdate(available: Updater.Available) {
        if (updateBusy) return
        updateBusy = true
        setUpdateStatus(getString(R.string.update_downloading, available.version))
        Thread {
            val apk = try {
                Updater.download(this, available.apkUrl)
            } catch (e: Exception) {
                Log.w(TAG, "Falha no download da atualizacao: ${e.ignoreIo()}")
                null
            }
            runOnUiThread {
                updateBusy = false
                if (apk == null) {
                    setUpdateStatus(getString(R.string.update_download_failed, "download"))
                    return@runOnUiThread
                }
                pendingInstall = apk
                if (Updater.canInstall(this)) {
                    launchInstaller()
                } else {
                    setUpdateStatus(getString(R.string.update_permission_needed))
                    Updater.openInstallPermission(this)
                }
            }
        }.start()
    }

    private fun launchInstaller() {
        val apk = pendingInstall ?: return
        pendingInstall = null
        if (!apk.isFile) {
            setUpdateStatus(getString(R.string.update_download_failed, "arquivo ausente"))
            return
        }
        try {
            startActivity(Updater.installIntent(this, apk))
            setUpdateStatus(getString(R.string.update_install_hint))
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao abrir o instalador: ${e.ignoreIo()}")
            setUpdateStatus(getString(R.string.update_download_failed, e.ignoreIo()))
        }
    }

    private fun currentVersion(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Nao foi possivel ler a versao instalada: ${e.ignoreIo()}")
            ""
        }
    }

    private fun shouldAutoCheck(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(PREFS_LAST_UPDATE_CHECK, 0L)
        if (now - last < UPDATE_CHECK_INTERVAL_MS) return false
        prefs.edit().putLong(PREFS_LAST_UPDATE_CHECK, now).apply()
        return true
    }

    private fun setUpdateStatus(text: String) {
        updateStatusText.text = text
        updateStatusText.visibility = View.VISIBLE
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        try {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } catch (e: Exception) {
            Log.w(TAG, "Permissao de notificacao indisponivel: ${e.ignoreIo()}")
        }
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split(".")
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (!part.all { it.isDigit() }) return false
            val octet = part.toIntOrNull() ?: return false
            if (octet < 0 || octet > 255) return false
        }
        return true
    }

    private fun parseTarget(value: String): Pair<String, Int>? {
        if (value.isBlank()) return null
        val separator = value.lastIndexOf(':')
        if (separator <= 0) {
            return if (isValidIpv4(value)) value to StreamProtocol.DEFAULT_PORT else null
        }
        val host = value.substring(0, separator).trim()
        val portText = value.substring(separator + 1).trim()
        val port = portText.toIntOrNull() ?: return null
        if (!isValidIpv4(host)) return null
        if (port < 1 || port > 65535) return null
        return host to port
    }

    companion object {
        private const val TAG = "PanelShare"
        private const val REQUEST_PROJECTION = 1001
        private const val REQUEST_NOTIFICATIONS = 1002
        private const val PREFS_NAME = "panelshare"
        private const val PREFS_RECENT_TARGETS = "recent_targets"
        private const val PREFS_LAST_UPDATE_CHECK = "last_update_check"
        private const val MAX_RECENT_TARGETS = 6
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    }
}
