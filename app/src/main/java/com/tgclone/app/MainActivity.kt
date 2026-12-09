package com.tgclone.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaDrm
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var activationCard: LinearLayout
    private lateinit var loginCard: LinearLayout
    private lateinit var dashboardCard: LinearLayout
    private lateinit var updateBannerCard: LinearLayout
    private lateinit var updateBannerText: TextView
    private lateinit var statusBanner: TextView
    private lateinit var licenseBanner: TextView
    private lateinit var botStatusView: TextView
    private lateinit var destStatusView: TextView
    private lateinit var safeModeCheck: CheckBox
    private lateinit var logsView: TextView
    private lateinit var scanResultView: TextView
    private lateinit var monitorsContainer: LinearLayout

    private var selectedMode = "no_topics"
    private var selectedRange = "all"
    private var lastStateHash = ""
    private var updatingSafeCheck = false

    private var latestRemoteCode = 0
    private var latestRemoteName = ""
    private var latestApkUrl = ""
    private var latestNotes = ""
    private var pendingInstallApk: File? = null
    private var isDownloadingUpdate = false

    companion object {
        private const val UPDATE_CHANNEL_ID = "tgclone_updates"
        private const val UPDATE_NOTIF_ID = 9001
        private const val REQ_UNKNOWN_SOURCES = 202
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshUiState()
            uiHandler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashRecorder()
        super.onCreate(savedInstanceState)

        // Build UI immediately so main thread never blocks/ANRs
        buildUi()
        showPreviousCrashIfAny()

        // Initialize Python engine in background thread
        executor.execute {
            ensureEngineInitialized()
        }

        // Start 24/7 foreground service & request permissions safely after UI renders
        uiHandler.postDelayed({
            start24x7Service()
            requestRequiredPermissions()
        }, 1200)

        uiHandler.post(pollRunnable)
        uiHandler.postDelayed({ checkForAppUpdate(manual = false) }, 3500)
        handleUpdateIntent(intent)
    }

    private fun installCrashRecorder() {
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val crashFile = File(filesDir, "last_crash.txt")
                crashFile.writeText(sw.toString().take(3500))
            } catch (_: Throwable) {
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun showPreviousCrashIfAny() {
        try {
            val crashFile = File(filesDir, "last_crash.txt")
            if (crashFile.exists()) {
                val trace = crashFile.readText()
                crashFile.delete()
                if (trace.isNotBlank()) {
                    AlertDialog.Builder(this)
                        .setTitle("⚠️ Previous Crash Log")
                        .setMessage(trace.take(1500))
                        .setPositiveButton("Copy Error") { _, _ ->
                            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("CrashLog", trace))
                            toast("Crash log copied!")
                        }
                        .setNegativeButton("Close", null)
                        .show()
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleUpdateIntent(intent)
        }
    }

    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("open_update_dialog", false) == true && latestRemoteCode > BuildConfig.VERSION_CODE) {
            showUpdatePopupDialog()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_UNKNOWN_SOURCES) {
            val apk = pendingInstallApk
            if (apk != null && apk.exists()) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                    launchApkInstaller(apk)
                } else {
                    toast("⚠️ Install permission allow karein tabhi update hoga!")
                }
            }
        }
    }

    private fun getPersistentDeviceId(): String {
        try {
            val widevineUuid = UUID(-1301668207276963122L, -6645017420763422227L)
            val wvDrm = MediaDrm(widevineUuid)
            val wvId = wvDrm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                wvDrm.close()
            } else {
                @Suppress("DEPRECATION")
                wvDrm.release()
            }
            if (wvId != null && wvId.isNotEmpty()) {
                val md = MessageDigest.getInstance("SHA-256")
                val hex = md.digest(wvId).joinToString("") { "%02x".format(it) }
                return "DEV-" + hex.substring(0, 20).uppercase()
            }
        } catch (_: Throwable) {
        }

        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        val raw = "$androidId:${Build.BRAND}:${Build.MODEL}:${Build.HARDWARE}"
        val md = MessageDigest.getInstance("SHA-256")
        val hex = md.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
        return "DEV-" + hex.substring(0, 20).uppercase()
    }

    private fun getDeviceModelName(): String {
        val brand = Build.BRAND.replaceFirstChar { it.uppercase() }
        return "$brand ${Build.MODEL}".trim()
    }

    private fun ensureEngineInitialized() {
        try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(applicationContext))
            }
            val dbPath = File(filesDir, "bot_db.json").absolutePath
            val tempDir = File(cacheDir, "temp").absolutePath
            val pubDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "TGClone"
            ).absolutePath

            Python.getInstance().getModule("engine").callAttr(
                "init_engine",
                BuildConfig.TG_API_ID,
                BuildConfig.TG_API_HASH,
                BuildConfig.ADMIN_SECRET,
                BuildConfig.SUPABASE_URL,
                BuildConfig.SUPABASE_KEY,
                getPersistentDeviceId(),
                getDeviceModelName(),
                dbPath,
                tempDir,
                pubDir
            )
        } catch (t: Throwable) {
            uiHandler.post {
                statusBanner.text = "⚠️ Engine Init Error: ${t.message}"
            }
        }
    }

    private fun start24x7Service() {
        try {
            val svc = Intent(this, BotForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        } catch (_: Throwable) {
        }
    }

    private fun requestRequiredPermissions() {
        try {
            val perms = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                }
            } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
            if (perms.isNotEmpty()) {
                requestPermissions(perms.toTypedArray(), 101)
            }

            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------- IN-APP GITHUB OTA UPDATER ----------------
    private fun checkForAppUpdate(manual: Boolean) {
        if (manual) {
            toast("Checking GitHub for updates...")
        }
        updateExecutor.execute {
            try {
                val urlStr = BuildConfig.UPDATE_JSON_URL + "?t=" + System.currentTimeMillis()
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 12000
                    readTimeout = 12000
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", "TGClone-Android/${BuildConfig.VERSION_NAME}")
                }
                val code = conn.responseCode
                if (code != 200) {
                    conn.disconnect()
                    if (manual) {
                        uiHandler.post { toast("Update check failed (HTTP $code)") }
                    }
                    return@execute
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val json = JSONObject(body)
                val remoteCode = json.optInt("versionCode", 0)
                val remoteName = json.optString("versionName", "1.$remoteCode")
                val apkUrl = json.optString("apkUrl", "")
                val notes = json.optString("notes", "New improvements & fixes")

                uiHandler.post {
                    if (remoteCode > BuildConfig.VERSION_CODE && apkUrl.isNotBlank()) {
                        latestRemoteCode = remoteCode
                        latestRemoteName = remoteName
                        latestApkUrl = apkUrl
                        latestNotes = notes

                        updateBannerText.text = "🚀 New Update v$remoteName Available!\n$notes"
                        updateBannerCard.visibility = View.VISIBLE

                        showUpdateSystemNotification(remoteName, notes)
                        showUpdatePopupDialog()
                    } else if (manual) {
                        toast("✅ App already latest version (v${BuildConfig.VERSION_NAME}) par hai!")
                    }
                }
            } catch (e: Exception) {
                if (manual) {
                    uiHandler.post { toast("Update check error: ${e.message}") }
                }
            }
        }
    }

    private fun showUpdateSystemNotification(versionName: String, notes: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    UPDATE_CHANNEL_ID,
                    "App Updates",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
            val tapIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_update_dialog", true)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(this, 102, tapIntent, flags)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(this, UPDATE_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }
            val notif = builder
                .setContentTitle("🚀 TG Clone Update v$versionName Available!")
                .setContentText("Tap karke in-app download aur update karein: $notes")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            nm.notify(UPDATE_NOTIF_ID, notif)
        } catch (_: Throwable) {
        }
    }

    private fun showUpdatePopupDialog() {
        if (latestApkUrl.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle("🚀 New App Update (v$latestRemoteName)")
            .setMessage(
                "Current Version: v${BuildConfig.VERSION_NAME}\n" +
                "New Version: v$latestRemoteName\n\n" +
                "What's New:\n$latestNotes\n\n" +
                "Note: Aapka device token, login aur progress safe rahega."
            )
            .setPositiveButton("⬇️ Download & Update Now") { _, _ ->
                downloadAndInstallUpdate(latestApkUrl, latestRemoteName)
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun downloadAndInstallUpdate(apkUrl: String, versionName: String) {
        if (isDownloadingUpdate) {
            toast("Update pehle se download ho raha hai...")
            return
        }
        isDownloadingUpdate = true

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 36)
        }
        val msgView = TextView(this).apply {
            text = "Connecting to GitHub..."
            textSize = 15f
            setPadding(0, 0, 0, 24)
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        box.addView(msgView)
        box.addView(bar)

        val dlg = AlertDialog.Builder(this)
            .setTitle("⬇️ Downloading Update v$versionName")
            .setView(box)
            .setCancelable(false)
            .create()
        dlg.show()

        updateExecutor.execute {
            try {
                val updatesDir = File(cacheDir, "updates")
                if (!updatesDir.exists()) updatesDir.mkdirs()
                val outFile = File(updatesDir, "TGClone-v$versionName.apk")
                if (outFile.exists()) outFile.delete()

                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 20000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "TGClone-Android/${BuildConfig.VERSION_NAME}")
                }
                val resp = conn.responseCode
                if (resp != 200) {
                    conn.disconnect()
                    throw RuntimeException("Server returned HTTP $resp")
                }

                val totalBytes = conn.contentLengthLong
                var downloadedBytes = 0L
                var lastUiUpdate = 0L

                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            output.write(buf, 0, n)
                            downloadedBytes += n
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate >= 250) {
                                lastUiUpdate = now
                                val dlMb = downloadedBytes / (1024.0 * 1024.0)
                                if (totalBytes > 0) {
                                    val pct = ((downloadedBytes * 100) / totalBytes).toInt()
                                    val totMb = totalBytes / (1024.0 * 1024.0)
                                    uiHandler.post {
                                        bar.progress = pct
                                        msgView.text = String.format("Downloading: %d%% (%.1f / %.1f MB)", pct, dlMb, totMb)
                                    }
                                } else {
                                    uiHandler.post {
                                        msgView.text = String.format("Downloading: %.1f MB...", dlMb)
                                    }
                                }
                            }
                        }
                    }
                }
                conn.disconnect()

                uiHandler.post {
                    isDownloadingUpdate = false
                    if (dlg.isShowing) dlg.dismiss()
                    pendingInstallApk = outFile
                    startInstallFlow(outFile)
                }
            } catch (e: Exception) {
                uiHandler.post {
                    isDownloadingUpdate = false
                    if (dlg.isShowing) dlg.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("❌ Update Download Failed")
                        .setMessage("Error: ${e.message}")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun startInstallFlow(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("🔓 Install Permission Required")
                .setMessage("In-app update install karne ke liye agli screen par 'Allow from this source' ko ON karein, phir Back aayein.")
                .setPositiveButton("Open Settings") { _, _ ->
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivityForResult(intent, REQ_UNKNOWN_SOURCES)
                    } catch (_: Exception) {
                        launchApkInstaller(apkFile)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            val contentUri = Uri.parse("content://$packageName.apkprovider/updates/${apkFile.name}")
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(installIntent)
        } catch (e: Exception) {
            toast("Installer error: ${e.message}")
        }
    }

    // ---------------- UI HELPERS ----------------
    private fun cardBg(colorHex: String = "#1E293B"): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = 28f
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(36, 36, 36, 36)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 28)
            layoutParams = lp
        }
    }

    private fun makeBtn(text: String, bgHex: String = "#2563EB", onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 20f
            }
            setPadding(24, 24, 24, 24)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 10, 0, 8)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun makeSmallBtn(text: String, bgHex: String, weight: Float = 1f, marginRight: Int = 0, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 18f
            }
            setPadding(16, 20, 16, 20)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                setMargins(0, 8, marginRight, 8)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeInput(hintText: String, isPassword: Boolean = false): EditText {
        return EditText(this).apply {
            hint = hintText
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            textSize = 14f
            if (isPassword) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 18f
                setStroke(2, Color.parseColor("#334155"))
            }
            setPadding(26, 24, 26, 24)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 8, 0, 12)
            layoutParams = lp
        }
    }

    private fun makeTitle(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 8, 0, 8)
        }
    }

    private fun makeSubLabel(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 14, 0, 4)
        }
    }

    private fun makeDivider(): View {
        return View(this).apply {
            setBackgroundColor(Color.parseColor("#334155"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 2
            ).apply {
                setMargins(0, 22, 0, 18)
            }
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 64)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 16)
        }
        val appTitle = TextView(this).apply {
            text = "⚡ TG Clone v${BuildConfig.VERSION_NAME}"
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val checkUpdBtn = Button(this).apply {
            text = "🔄 Update"
            setTextColor(Color.WHITE)
            textSize = 12f
            background = cardBg("#0284C7")
            setPadding(22, 12, 22, 12)
            setOnClickListener { checkForAppUpdate(manual = true) }
        }
        headerRow.addView(appTitle)
        headerRow.addView(checkUpdBtn)
        root.addView(headerRow)

        licenseBanner = TextView(this).apply {
            text = "🔒 Checking Device License..."
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            background = cardBg("#064E3B")
            setPadding(24, 16, 24, 16)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 16)
            layoutParams = lp
        }
        root.addView(licenseBanner)

        updateBannerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#065F46")
            setPadding(28, 24, 28, 24)
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 20)
            layoutParams = lp
        }
        updateBannerText = TextView(this).apply {
            text = "🚀 New Update Available!"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 10)
        }
        updateBannerCard.addView(updateBannerText)
        updateBannerCard.addView(makeBtn("⬇️ Tap to Download & Install Update", "#10B981") {
            if (latestApkUrl.isNotBlank()) {
                downloadAndInstallUpdate(latestApkUrl, latestRemoteName)
            }
        })
        root.addView(updateBannerCard)

        statusBanner = TextView(this).apply {
            text = "⏳ Starting 24/7 Engine..."
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 14f
            background = cardBg("#1E293B")
            setPadding(28, 24, 28, 24)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 24)
            layoutParams = lp
        }
        root.addView(statusBanner)

        // 1. ACTIVATION CARD
        activationCard = makeCard()
        activationCard.addView(makeTitle("🔒 Activate Device Token"))

        val devId = getPersistentDeviceId()
        val devInfoText = TextView(this).apply {
            text = "📱 Device: ${getDeviceModelName()}\n🆔 ID: $devId\n\n" +
                   "• Ek token sirf isi ek device me lock hoga.\n" +
                   "• Ek baar activate hone ke baad app reinstall karne par bhi dobara token nahi dalna padega."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            setPadding(0, 4, 0, 12)
        }
        activationCard.addView(devInfoText)

        val keyInput = makeInput("Enter Token from Admin (e.g. TG-XXXX-XXXX)")
        activationCard.addView(keyInput)

        activationCard.addView(makeBtn("✅ Verify & Lock Token to This Phone", "#10B981") {
            toast("Verifying token with server...")
            val k = keyInput.text.toString()
            executor.execute {
                val res = safeJson(pyCall("verify_and_activate_key", k))
                uiHandler.post {
                    val msg = res.optString("msg", "Done")
                    if (res.optBoolean("ok")) {
                        toast(msg)
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("Activation Failed")
                            .setMessage(msg)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    refreshUiState()
                }
            }
        })

        activationCard.addView(makeBtn("💬 Request Token from Admin (Telegram)", "#2563EB") {
            val reqMsg = "Hello Admin! Mujhe TG Clone App ka Token chahiye.\n" +
                         "Device: ${getDeviceModelName()}\n" +
                         "Device ID: $devId"
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("DeviceRequest", reqMsg))
            toast("Device details copied!")

            val adminLink = BuildConfig.ADMIN_CONTACT.trim()
            if (adminLink.isNotBlank()) {
                try {
                    val url = if (adminLink.startsWith("http")) {
                        adminLink
                    } else {
                        "https://t.me/" + adminLink.removePrefix("@")
                    }
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                }
            }
        })
        root.addView(activationCard)

        // 2. LOGIN CARD
        loginCard = makeCard().apply { visibility = View.GONE }
        loginCard.addView(makeTitle("📱 Login Telegram Account"))

        val hasBuiltInApi = BuildConfig.TG_API_ID.trim().let { it.isNotEmpty() && it != "0" } &&
                            BuildConfig.TG_API_HASH.trim().isNotEmpty()

        val apiBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (hasBuiltInApi) View.GONE else View.VISIBLE
        }
        val apiHelpText = TextView(this).apply {
            text = if (hasBuiltInApi) {
                "⚙️ Optional: Apna custom API ID / Hash use karne ke liye bharein:"
            } else {
                "⚠️ APK me API ID / Hash empty hai! my.telegram.org se lekar neeche dalein (1 baar save hoga):"
            }
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 12f
            setPadding(0, 4, 0, 6)
        }
        val apiIdInput = makeInput("Enter Telegram API ID (numbers, e.g. 24159876)").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val apiHashInput = makeInput("Enter Telegram API Hash (32-char code)")
        apiBox.addView(apiHelpText)
        apiBox.addView(apiIdInput)
        apiBox.addView(apiHashInput)

        val toggleApiBtn = Button(this).apply {
            text = if (hasBuiltInApi) "⚙️ Custom API ID / Hash (Optional)" else "🔑 API ID & Hash Required"
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 12f
            background = cardBg("#0F172A")
            setPadding(20, 12, 20, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 4, 0, 10) }
            setOnClickListener {
                apiBox.visibility = if (apiBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

        val phoneInput = makeInput("+919876543210")
        val otpInput = makeInput("Enter OTP (e.g. 12345)").apply { visibility = View.GONE }
        val twoFaInput = makeInput("Enter 2FA Password", true).apply { visibility = View.GONE }

        lateinit var verifyOtpBtn: Button
        lateinit var verify2faBtn: Button

        val sendOtpBtn = makeBtn("📩 Send OTP", "#2563EB") {
            toast("Sending OTP...")
            val ph = phoneInput.text.toString()
            val cid = apiIdInput.text.toString()
            val chash = apiHashInput.text.toString()
            executor.execute {
                val res = safeJson(pyCall("ui_send_code", ph, cid, chash))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    if (res.optBoolean("need_api")) {
                        apiBox.visibility = View.VISIBLE
                    }
                    if (res.optBoolean("ok")) {
                        otpInput.visibility = View.VISIBLE
                        verifyOtpBtn.visibility = View.VISIBLE
                    }
                }
            }
        }
        verifyOtpBtn = makeBtn("🔓 Verify OTP", "#10B981") {
            toast("Verifying OTP...")
            executor.execute {
                val res = safeJson(pyCall("ui_verify_otp", otpInput.text.toString()))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    if (res.optBoolean("need_2fa")) {
                        twoFaInput.visibility = View.VISIBLE
                        verify2faBtn.visibility = View.VISIBLE
                    }
                    refreshUiState()
                }
            }
        }.apply { visibility = View.GONE }

        verify2faBtn = makeBtn("🔐 Verify 2FA", "#10B981") {
            toast("Verifying 2FA...")
            executor.execute {
                val res = safeJson(pyCall("ui_verify_2fa", twoFaInput.text.toString()))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    refreshUiState()
                }
            }
        }.apply { visibility = View.GONE }

        loginCard.addView(toggleApiBtn)
        loginCard.addView(apiBox)
        loginCard.addView(phoneInput)
        loginCard.addView(sendOtpBtn)
        loginCard.addView(otpInput)
        loginCard.addView(verifyOtpBtn)
        loginCard.addView(twoFaInput)
        loginCard.addView(verify2faBtn)
        root.addView(loginCard)

        // 3. DASHBOARD CARD
        dashboardCard = makeCard().apply { visibility = View.GONE }

        dashboardCard.addView(makeTitle("🤖 Hybrid Bot Uploader & Safe Mode"))
        botStatusView = TextView(this).apply {
            text = "⚪ No Bot Token (Direct Mode)"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 13f
            setPadding(0, 0, 0, 8)
        }
        dashboardCard.addView(botStatusView)

        val botTokenInput = makeInput("Paste @BotFather Token (123456:ABC...)")
        dashboardCard.addView(botTokenInput)

        val botRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        botRow.addView(makeSmallBtn("💾 Save Bot", "#059669", 1.5f, 12) {
            toast("Connecting Bot...")
            val tok = botTokenInput.text.toString()
            executor.execute {
                val res = safeJson(pyCall("ui_set_bot_token", tok))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    if (res.optBoolean("ok")) botTokenInput.setText("")
                    refreshUiState()
                }
            }
        })
        botRow.addView(makeSmallBtn("✖️ Remove", "#475569", 1f, 0) {
            executor.execute {
                val res = safeJson(pyCall("ui_clear_bot_token"))
                uiHandler.post {
                    toast(res.optString("msg", "Removed"))
                    refreshUiState()
                }
            }
        })
        dashboardCard.addView(botRow)

        safeModeCheck = CheckBox(this).apply {
            text = "🛡️ Safe Mode (2-3 Conn + 5m Auto Rest / 25 Videos)"
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 13f
            isChecked = true
            setPadding(8, 14, 8, 8)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingSafeCheck) {
                    executor.execute {
                        val res = safeJson(pyCall("ui_set_safe_mode", checked.toString()))
                        uiHandler.post { toast(res.optString("msg", "Updated")) }
                    }
                }
            }
        }
        dashboardCard.addView(safeModeCheck)

        dashboardCard.addView(makeDivider())

        dashboardCard.addView(makeTitle("📂 Target Upload Group / Channel"))
        destStatusView = TextView(this).apply {
            text = "Target: Auto-Create New Channel"
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 13f
            setPadding(0, 0, 0, 8)
        }
        dashboardCard.addView(destStatusView)

        val destInput = makeInput("Target Group Link / ID / @user (Optional)")
        dashboardCard.addView(destInput)

        val destRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        destRow.addView(makeSmallBtn("📂 Pick Group", "#7C3AED", 1.2f, 10) {
            showGroupPickerDialog()
        })
        destRow.addView(makeSmallBtn("✅ Set", "#2563EB", 0.9f, 10) {
            toast("Verifying Group & Bot Admin...")
            val raw = destInput.text.toString()
            executor.execute {
                val res = safeJson(pyCall("ui_set_dest_group", raw))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    refreshUiState()
                }
            }
        })
        destRow.addView(makeSmallBtn("✖️ Auto", "#475569", 0.8f, 0) {
            destInput.setText("")
            executor.execute {
                val res = safeJson(pyCall("ui_set_dest_group", ""))
                uiHandler.post {
                    toast(res.optString("msg", "Auto-Create Set"))
                    refreshUiState()
                }
            }
        })
        dashboardCard.addView(destRow)

        dashboardCard.addView(makeDivider())

        dashboardCard.addView(makeTitle("🎯 Source Link & Action"))

        val modeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val rOnly = RadioButton(this).apply {
            text = "📌 Only Topic"
            setTextColor(Color.WHITE)
            id = View.generateViewId()
        }
        val rNoTopic = RadioButton(this).apply {
            text = "📢 Without Topics Group/Channel"
            setTextColor(Color.WHITE)
            id = View.generateViewId()
            isChecked = true
        }
        val rAllTopic = RadioButton(this).apply {
            text = "🗂️ Group With All Topics"
            setTextColor(Color.WHITE)
            id = View.generateViewId()
        }
        modeGroup.addView(rOnly)
        modeGroup.addView(rNoTopic)
        modeGroup.addView(rAllTopic)
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedMode = when (checkedId) {
                rOnly.id -> "only_topic"
                rAllTopic.id -> "all_topics"
                else -> "no_topics"
            }
        }
        dashboardCard.addView(modeGroup)

        dashboardCard.addView(makeSubLabel("📍 Clone Range (Sequence-wise):"))
        val rangeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val rRangeAll = RadioButton(this).apply {
            text = "🌐 Poora Group / Topic (All)"
            setTextColor(Color.parseColor("#E2E8F0"))
            id = View.generateViewId()
            isChecked = true
        }
        val rRangeBelow = RadioButton(this).apply {
            text = "⬇️ Is Link ke Neeche (Link → End)"
            setTextColor(Color.parseColor("#86EFAC"))
            id = View.generateViewId()
        }
        val rRangeAbove = RadioButton(this).apply {
            text = "⬆️ Is Link ke Upar (Start → Link)"
            setTextColor(Color.parseColor("#FDE68A"))
            id = View.generateViewId()
        }
        rangeGroup.addView(rRangeAll)
        rangeGroup.addView(rRangeBelow)
        rangeGroup.addView(rRangeAbove)
        rangeGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedRange = when (checkedId) {
                rRangeBelow.id -> "below"
                rRangeAbove.id -> "above"
                else -> "all"
            }
        }
        dashboardCard.addView(rangeGroup)

        val linkInput = makeInput("Paste Source Link: https://t.me/c/...")
        dashboardCard.addView(linkInput)

        dashboardCard.addView(makeBtn("🚀 Single Video → Selected Group (Clean Bot)", "#0D9488") {
            toast("Starting single video upload...")
            executor.execute {
                val res = safeJson(pyCall("ui_single_to_group", linkInput.text.toString()))
                uiHandler.post { toast(res.optString("msg", "Done")) }
            }
        })

        dashboardCard.addView(makeBtn("⬇️ Save Single Video to Phone (10s Cooldown)", "#0284C7") {
            executor.execute {
                val res = safeJson(pyCall("ui_single_download", linkInput.text.toString()))
                uiHandler.post { toast(res.optString("msg", "Done")) }
            }
        })

        scanResultView = TextView(this).apply {
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 14f
            visibility = View.GONE
            setPadding(0, 8, 0, 8)
        }
        dashboardCard.addView(scanResultView)

        lateinit var confirmCloneBtn: Button

        dashboardCard.addView(makeBtn("🔍 Scan & Preview Clone", "#2563EB") {
            toast("Scanning messages...")
            executor.execute {
                val res = safeJson(
                    pyCall("ui_scan_clone", selectedMode, selectedRange, linkInput.text.toString())
                )
                uiHandler.post {
                    if (res.optBoolean("ok")) {
                        scanResultView.text = res.optString("msg")
                        scanResultView.visibility = View.VISIBLE
                        confirmCloneBtn.visibility = View.VISIBLE
                    } else {
                        toast(res.optString("msg", "Scan failed"))
                    }
                }
            }
        })

        confirmCloneBtn = makeBtn("✅ Confirm & Start Clone", "#10B981") {
            toast("Starting Clone...")
            executor.execute {
                val res = safeJson(pyCall("ui_confirm_clone"))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    scanResultView.visibility = View.GONE
                    confirmCloneBtn.visibility = View.GONE
                    refreshUiState()
                }
            }
        }.apply { visibility = View.GONE }
        dashboardCard.addView(confirmCloneBtn)

        dashboardCard.addView(makeBtn("📡 Start 24/7 Live Monitor", "#7C3AED") {
            toast("Setting up 24/7 Monitor...")
            executor.execute {
                val res = safeJson(
                    pyCall("ui_add_monitor", selectedMode, selectedRange, linkInput.text.toString())
                )
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    refreshUiState()
                }
            }
        })

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 14, 0, 10)
        }
        ctrlRow.addView(makeSmallBtn("⏸️ Pause", "#D97706", 1f, 10) {
            executor.execute {
                val res = safeJson(pyCall("ui_task_control", "pause"))
                uiHandler.post {
                    toast(res.optString("msg", "Paused"))
                    refreshUiState()
                }
            }
        })
        ctrlRow.addView(makeSmallBtn("▶️ Resume", "#059669", 1f, 10) {
            executor.execute {
                val res = safeJson(pyCall("ui_task_control", "resume"))
                uiHandler.post {
                    toast(res.optString("msg", "Resumed"))
                    refreshUiState()
                }
            }
        })
        ctrlRow.addView(makeSmallBtn("🛑 Stop", "#DC2626", 1f, 0) {
            executor.execute {
                val res = safeJson(pyCall("ui_task_control", "stop"))
                uiHandler.post {
                    toast(res.optString("msg", "Stopped"))
                    refreshUiState()
                }
            }
        })
        dashboardCard.addView(ctrlRow)

        dashboardCard.addView(makeBtn("🔓 Logout Telegram Account", "#475569") {
            executor.execute {
                val res = safeJson(pyCall("ui_logout"))
                uiHandler.post {
                    toast(res.optString("msg", "Logged out"))
                    refreshUiState()
                }
            }
        })
        root.addView(dashboardCard)

        // 4. MONITORS CARD
        val monCard = makeCard()
        monCard.addView(makeTitle("📡 Active 24/7 Monitors"))
        monitorsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        monCard.addView(monitorsContainer)
        root.addView(monCard)

        // 5. LOGS CARD
        val logCard = makeCard()
        logCard.addView(makeTitle("📟 Live Activity Logs"))
        logsView = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            text = "Waiting for engine..."
        }
        logCard.addView(logsView)
        root.addView(logCard)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun showGroupPickerDialog() {
        toast("Loading your groups & channels...")
        executor.execute {
            val res = safeJson(pyCall("ui_get_dialogs"))
            uiHandler.post {
                if (!res.optBoolean("ok")) {
                    toast(res.optString("msg", "Could not load groups"))
                    return@post
                }
                val chats: JSONArray = res.optJSONArray("chats") ?: JSONArray()
                if (chats.length() == 0) {
                    toast("No groups/channels found!")
                    return@post
                }
                val titles = Array<CharSequence>(chats.length()) { i ->
                    chats.getJSONObject(i).optString("title", "Unknown")
                }
                val ids = Array(chats.length()) { i ->
                    chats.getJSONObject(i).optString("id", "")
                }
                AlertDialog.Builder(this)
                    .setTitle("📂 Select Target Group / Channel")
                    .setItems(titles) { _, which ->
                        val chosenId = ids[which]
                        toast("Verifying Bot Admin...")
                        executor.execute {
                            val sres = safeJson(pyCall("ui_set_dest_group", chosenId))
                            uiHandler.post {
                                AlertDialog.Builder(this)
                                    .setTitle("Target Group Status")
                                    .setMessage(sres.optString("msg", "Done"))
                                    .setPositiveButton("OK", null)
                                    .show()
                                refreshUiState()
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun refreshUiState() {
        executor.execute {
            try {
                val raw = pyCall("ui_get_state")
                val obj = safeJson(raw)
                if (!obj.has("licensed")) return@execute
                uiHandler.post {
                    val licensed = obj.optBoolean("licensed")
                    val loggedIn = obj.optBoolean("logged_in")
                    statusBanner.text = obj.optString("status", "Running...")
                    licenseBanner.text = "🛡️ Plan Status: " + obj.optString("license_info", "🔒 Locked")
                    botStatusView.text = obj.optString("bot_label", "⚪ No Bot Token")
                    destStatusView.text = "Target: " + obj.optString("dest_label", "Auto-Create New Channel")
                    logsView.text = obj.optString("logs", "")

                    val safeOn = obj.optBoolean("safe_mode", true)
                    if (safeModeCheck.isChecked != safeOn) {
                        updatingSafeCheck = true
                        safeModeCheck.isChecked = safeOn
                        updatingSafeCheck = false
                    }

                    activationCard.visibility = if (!licensed) View.VISIBLE else View.GONE
                    loginCard.visibility = if (licensed && !loggedIn) View.VISIBLE else View.GONE
                    dashboardCard.visibility = if (licensed && loggedIn) View.VISIBLE else View.GONE

                    val mons = obj.optJSONArray("monitors")
                    val sig = mons?.toString() ?: ""
                    if (sig != lastStateHash) {
                        lastStateHash = sig
                        monitorsContainer.removeAllViews()
                        if (mons == null || mons.length() == 0) {
                            monitorsContainer.addView(TextView(this).apply {
                                text = "No active monitors."
                                setTextColor(Color.parseColor("#94A3B8"))
                            })
                        } else {
                            for (i in 0 until mons.length()) {
                                val m = mons.getJSONObject(i)
                                val mkey = m.getString("key")
                                val paused = m.getBoolean("paused")
                                val row = LinearLayout(this).apply {
                                    orientation = LinearLayout.VERTICAL
                                    background = cardBg("#0F172A")
                                    setPadding(24, 20, 24, 20)
                                    val lp = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    )
                                    lp.setMargins(0, 8, 0, 8)
                                    layoutParams = lp
                                }
                                row.addView(TextView(this).apply {
                                    text = "${m.getString("title")} [${m.getString("status")}]"
                                    setTextColor(Color.WHITE)
                                    textSize = 14f
                                })
                                val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                                btns.addView(makeSmallBtn(
                                    if (paused) "▶️ Resume" else "⏸️ Pause",
                                    if (paused) "#059669" else "#D97706",
                                    1f, 10
                                ) {
                                    executor.execute {
                                        val res = safeJson(
                                            pyCall("ui_monitor_control", mkey, if (paused) "resume" else "pause")
                                        )
                                        uiHandler.post {
                                            toast(res.optString("msg", "Updated"))
                                            refreshUiState()
                                        }
                                    }
                                })
                                btns.addView(makeSmallBtn("🛑 Stop", "#DC2626", 1f, 0) {
                                    executor.execute {
                                        val res = safeJson(pyCall("ui_monitor_control", mkey, "stop"))
                                        uiHandler.post {
                                            toast(res.optString("msg", "Stopped"))
                                            refreshUiState()
                                        }
                                    }
                                })
                                row.addView(btns)
                                monitorsContainer.addView(row)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun pyCall(func: String, vararg args: Any): String {
        return try {
            ensureEngineInitialized()
            val mod = Python.getInstance().getModule("engine")
            val res = mod.callAttr(func, *args)
            res?.toString() ?: """{"ok":true,"msg":"Done"}"""
        } catch (e: Throwable) {
            val clean = (e.message ?: "Error").replace("\"", "'").replace("\n", " ")
            """{"ok":false,"msg":"$clean"}"""
        }
    }

    private fun safeJson(raw: String): JSONObject {
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject("""{"ok":false,"msg":"Invalid response"}""")
        }
    }

    private fun toast(msg: String) {
        if (msg.isNotBlank()) {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(pollRunnable)
        super.onDestroy()
    }
}
