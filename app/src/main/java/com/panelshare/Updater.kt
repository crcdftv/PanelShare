package com.panelshare

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checagem e instalacao de atualizacoes publicadas no GitHub Releases.
 *
 * Tudo roda em thread propria: a API do GitHub e o download do APK nao podem
 * acontecer na main thread. Sem bibliotecas externas — JSON via org.json
 * (incluido no Android) e HTTP via HttpURLConnection.
 */
object Updater {

    private const val TAG = "PanelShare"

    /** Repositorio publico no GitHub, no formato owner/repo. */
    const val REPO = "crcdftv/PanelShare"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    const val APK_FILE_NAME = "update.apk"

    data class Available(
        val version: String,
        val apkUrl: String,
        val notes: String
    )

    sealed class CheckResult {
        data class Found(val available: Available) : CheckResult()
        object None : CheckResult()
        object Failed : CheckResult()
    }

    /**
     * Consulta a ultima release em thread propria. [callback] roda na thread
     * chamadora. [CheckResult.Failed] distingue erro de rede/rate limit de
     * "nao ha atualizacao", para o app nao afirmar que esta atualizado sem
     * ter conseguido consultar.
     */
    fun check(currentVersion: String, callback: (CheckResult) -> Unit) {
        Thread {
            val result = try {
                val latest = fetchLatest()
                when {
                    latest == null -> CheckResult.Failed
                    isNewer(latest.version, currentVersion) -> CheckResult.Found(latest)
                    else -> CheckResult.None
                }
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao verificar atualizacao: ${e.message}")
                CheckResult.Failed
            }
            callback(result)
        }.start()
    }

    private fun fetchLatest(): Available? {
        val endpoint = "https://api.github.com/repos/$REPO/releases/latest"
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "PanelShare")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "API de releases respondeu ${conn.responseCode}")
                return null
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val version = json.optString("tag_name").removePrefix("v").trim()
            if (version.isEmpty()) return null

            var apkUrl = ""
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name").endsWith(".apk")) {
                        apkUrl = asset.optString("browser_download_url")
                        break
                    }
                }
            }
            if (apkUrl.isEmpty()) {
                Log.w(TAG, "Release $version sem asset .apk")
                return null
            }
            return Available(version, apkUrl, json.optString("body"))
        } finally {
            conn.disconnect()
        }
    }

    /** Baixa o APK para o cache. Lanca em caso de falha. */
    fun download(context: Context, apkUrl: String): File {
        val target = File(context.cacheDir, APK_FILE_NAME)
        if (target.exists()) target.delete()
        val conn = URL(apkUrl).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "PanelShare")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            conn.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
        } finally {
            conn.disconnect()
        }
        if (!target.isFile || target.length() <= 0L) {
            throw IllegalStateException("download vazio")
        }
        return target
    }

    /** Intent que dispara o instalador de pacotes para o APK baixado. */
    fun installIntent(context: Context, apk: File): Intent {
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(ApkFileProvider.uriFor(context, apk), ApkFileProvider.MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** True se o usuario ja autorizou este app a instalar pacotes. */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Abre a tela de "instalar apps desconhecidos" para este app. */
    fun openInstallPermission(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Nao foi possivel abrir a permissao de instalacao: ${e.message}")
        }
    }

    /** Comparacao semantica de "1.2.3". Retorna >0 se [a] for mais nova que [b]. */
    fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    fun isNewer(remote: String, local: String): Boolean = compareVersions(remote, local) > 0
}
