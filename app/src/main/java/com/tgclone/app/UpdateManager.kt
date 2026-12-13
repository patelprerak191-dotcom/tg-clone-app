package com.tgclone.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseMeta(
    val versionCode: Int,
    val versionName: String,
    val sha256: String,
    val sizeMb: Int,
    val forceUpdate: Boolean,
    val apkUrl: String,
    val notes: String
)

class UpdateManager(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val vault: SecureVault
) {
    var latestMeta: ReleaseMeta? = null
    var pendingApkFile: File? = null
    private var downloading = false

    fun isOnWifi(): Boolean {
        val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun checkForUpdate(manual: Boolean, onResult: (ReleaseMeta?, String?) -> Unit) {
        val urlStr = BuildConfig.UPDATE_JSON_URL.trim()
        if (!urlStr.startsWith("https://")) {
            if (manual) onResult(null, "Update URL must use HTTPS")
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                val conn = (URL("$urlStr?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 12000
                    readTimeout = 12000
                    setRequestProperty("Cache-Control", "no-cache")
                }
                if (conn.responseCode != 200) {
                    conn.disconnect()
                    withContext(Dispatchers.Main) {
                        if (manual) onResult(null, "Update check failed (HTTP ${conn.responseCode})")
                    }
                    return@launch
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val obj = JSONObject(body)
                val code = obj.optInt("versionCode", 0)
                val apkUrl = obj.optString("apkUrl", "").trim()

                // P0 1.4: Block rollback & enforce HTTPS
                if (code <= BuildConfig.VERSION_CODE || !apkUrl.startsWith("https://")) {
                    withContext(Dispatchers.Main) {
                        if (manual) onResult(null, "You are on the latest version (v${BuildConfig.VERSION_NAME})")
                    }
                    return@launch
                }

                val meta = ReleaseMeta(
                    versionCode = code,
                    versionName = obj.optString("versionName", "2.$code"),
                    sha256 = obj.optString("sha256", "").trim().lowercase(),
                    sizeMb = obj.optInt("sizeMb", 0),
                    forceUpdate = obj.optBoolean("forceUpdate", false),
                    apkUrl = apkUrl,
                    notes = obj.optString("notes", "Bug fixes and improvements")
                )
                latestMeta = meta
                withContext(Dispatchers.Main) { onResult(meta, null) }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (manual) onResult(null, "Update check error: ${e.message}")
                }
            }
        }
    }

    fun promptAndDownload(meta: ReleaseMeta, onStatus: (String) -> Unit) {
        val wifiOnly = vault.getBoolean("update_wifi_only", false)
        if (wifiOnly && !isOnWifi()) {
            onStatus("Wi-Fi only update is enabled in Settings")
            return
        }
        val b = AlertDialog.Builder(activity)
            .setTitle("Update Available (v${meta.versionName})")
            .setMessage(
                "Current: v${BuildConfig.VERSION_NAME}\n" +
                "New: v${meta.versionName} (${if (meta.sizeMb > 0) "${meta.sizeMb} MB" else "Verified Release"})\n\n" +
                "What's New:\n${meta.notes}"
            )
            .setPositiveButton("Download & Verify") { _, _ ->
                downloadAndVerify(meta, onStatus)
            }
        if (!meta.forceUpdate) {
            b.setNegativeButton("Later", null)
        } else {
            b.setCancelable(false)
        }
        b.show()
    }

    private fun downloadAndVerify(meta: ReleaseMeta, onStatus: (String) -> Unit) {
        if (downloading) return
        downloading = true

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val p = ThemeSystem.dp(activity, 20)
            setPadding(p, p, p, p)
        }
        val msgView = TextView(activity).apply { text = "Downloading verified update..." }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        box.addView(msgView)
        box.addView(bar)

        val dlg = AlertDialog.Builder(activity)
            .setTitle("Updating oT gram v${meta.versionName}")
            .setView(box)
            .setCancelable(false)
            .create()
        dlg.show()

        scope.launch(Dispatchers.IO) {
            try {
                val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                val outFile = File(dir, "oTgram-v${meta.versionName}.apk")
                if (outFile.exists()) outFile.delete()

                val conn = (URL(meta.apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 20000
                    readTimeout = 30000
                }
                if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}")
                val tot = conn.contentLengthLong
                var dl = 0L

                conn.inputStream.use { inp ->
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n == -1) break
                            out.write(buf, 0, n)
                            dl += n
                            if (tot > 0) {
                                val pct = ((dl * 100) / tot).toInt()
                                withContext(Dispatchers.Main) {
                                    bar.progress = pct
                                    msgView.text = "Downloading: $pct%"
                                }
                            }
                        }
                    }
                }
                conn.disconnect()

                // 1. Verify SHA-256 checksum
                if (meta.sha256.isNotBlank()) {
                    val actualHash = computeSha256(outFile)
                    if (actualHash != meta.sha256) {
                        outFile.delete()
                        throw SecurityException("SHA-256 mismatch! Update rejected for your safety.")
                    }
                }

                // 2. Verify APK signing certificate matches currently installed app
                if (!verifySigningCertificateMatches(outFile)) {
                    outFile.delete()
                    throw SecurityException("Signing certificate mismatch! Update rejected.")
                }

                withContext(Dispatchers.Main) {
                    downloading = false
                    if (dlg.isShowing) dlg.dismiss()
                    pendingApkFile = outFile
                    installApk(outFile)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    downloading = false
                    if (dlg.isShowing) dlg.dismiss()
                    onStatus("Update failed: ${e.message}")
                }
            }
        }
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n == -1) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun verifySigningCertificateMatches(apkFile: File): Boolean {
        return try {
            val pm = activity.packageManager
            val currentInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(activity.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(activity.packageName, PackageManager.GET_SIGNATURES)
            }
            val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            } ?: return false

            if (archiveInfo.packageName != activity.packageName) return false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val curSigs = currentInfo.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
                val newSigs = archiveInfo.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
                curSigs.isNotEmpty() && curSigs == newSigs
            } else {
                val curSigs = currentInfo.signatures?.map { it.toCharsString() }?.toSet() ?: return false
                val newSigs = archiveInfo.signatures?.map { it.toCharsString() }?.toSet() ?: return false
                curSigs.isNotEmpty() && curSigs == newSigs
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun installApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            ThemeSystem.requestPermissionWithRationale(
                activity,
                "Allow App Updates",
                "To install verified oT gram updates, enable 'Allow from this source' on the next screen."
            ) {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                activity.startActivityForResult(intent, 202)
            }
            return
        }
        val uri = Uri.parse("content://${activity.packageName}.apkprovider/updates/${apkFile.name}")
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        activity.startActivity(installIntent)
    }
}
