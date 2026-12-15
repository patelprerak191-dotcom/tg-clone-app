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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.provider.OpenableColumns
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
import android.view.inputmethod.EditorInfo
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
import android.content.ContentValues
import android.provider.MediaStore
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    // Top Bars & Status
    private lateinit var activationCard: LinearLayout
    private lateinit var loginCard: LinearLayout
    private lateinit var mainAppShell: LinearLayout
    private lateinit var updateBannerCard: LinearLayout
    private lateinit var updateBannerText: TextView
    private lateinit var statusBanner: TextView
    private lateinit var licenseBanner: TextView
    private lateinit var liveProgressCard: LinearLayout
    private lateinit var liveProgressBar: ProgressBar
    private lateinit var liveProgressText: TextView

    // Tab Navigation
    private lateinit var tabBtnClone: Button
    private lateinit var tabBtnBots: Button
    private lateinit var tabBtnAccounts: Button
    private lateinit var tabBtnChats: Button
    private lateinit var tabBtnLogs: Button
    private lateinit var tabPageClone: LinearLayout
    private lateinit var tabPageBots: LinearLayout
    private lateinit var tabPageAccounts: LinearLayout
    private lateinit var tabPageChats: LinearLayout
    private lateinit var tabPageLogs: LinearLayout
    private var activeTab = 0

    // In-App Telegram Chats Tab Views & State
    private lateinit var chatAccSwitcherRow: LinearLayout
    private lateinit var chatListSection: LinearLayout
    private lateinit var chatRoomSection: LinearLayout
    private lateinit var chatSearchInput: EditText
    private lateinit var chatCountLabel: TextView
    private lateinit var chatFilterAllBtn: Button
    private lateinit var chatFilterChanBtn: Button
    private lateinit var chatFilterGrpBtn: Button
    private lateinit var chatFilterPrivBtn: Button
    private lateinit var chatFilterArchBtn: Button
    private lateinit var chatDialogsContainer: LinearLayout
    private lateinit var chatRoomTitleView: TextView
    private lateinit var chatRoomSubView: TextView
    private lateinit var chatTopicsScroll: HorizontalScrollView
    private lateinit var chatTopicsRow: LinearLayout
    private lateinit var chatPinnedBanner: TextView
    private lateinit var chatJoinBtn: Button
    private lateinit var chatRoomSearchInput: EditText
    private lateinit var roomFilterAllBtn: Button
    private lateinit var roomFilterVidBtn: Button
    private lateinit var roomFilterFileBtn: Button
    private lateinit var roomFilterPhotoBtn: Button
    private lateinit var chatMessagesContainer: LinearLayout
    private lateinit var chatReplyBar: LinearLayout
    private lateinit var chatReplyLabel: TextView
    private lateinit var chatMsgInput: EditText
    private var selectedChatAccId = ""
    private var selectedChatFilter = "all"
    private var activeOpenChatId = ""
    private var activeOpenChatTitle = ""
    private var activeTopicId = 0
    private var activeRoomMediaFilter = "all"
    private var activeChatIsForum = false
    private var oldestLoadedMsgId = 0
    private var chatReplyToMsgId = 0
    private var localStreamPort = 0
    private var lastChatAccSig = ""
    private var chatsLoadedOnce = false
    private var cachedDialogsList = JSONArray()

    // Clone Tab Views
    private lateinit var destStatusView: TextView
    private lateinit var scanResultView: TextView
    private var selectedMode = "no_topics"
    private var selectedRange = "all"

    // Bots & Filters Tab Views
    private lateinit var botStatusView: TextView
    private lateinit var botPoolContainer: LinearLayout
    private lateinit var safeModeCheck: CheckBox
    private lateinit var stripMentionsCheck: CheckBox
    private lateinit var stripLinksCheck: CheckBox
    private lateinit var findTextInput: EditText
    private lateinit var replaceTextInput: EditText
    private lateinit var footerTextInput: EditText
    private lateinit var onlyVideosCheck: CheckBox
    private lateinit var skipDuplicatesCheck: CheckBox
    private lateinit var minSizeInput: EditText
    private lateinit var dupCountLabel: TextView
    private var lastBotsSig = ""
    private var rulesLoadedOnce = false

    // Accounts Tab Views
    private lateinit var accountsContainer: LinearLayout
    private var lastAccountsSig = ""

    // Logs & Monitors Tab Views
    private lateinit var monitorsContainer: LinearLayout
    private lateinit var logsView: TextView
    private var lastMonitorsSig = ""

    // Updater State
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
        private const val REQ_OVERLAY_PERMISSION = 203
        private const val REQ_PICK_CHAT_FILE = 204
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

        buildUi()
        showPreviousCrashIfAny()

        executor.execute {
            ensureEngineInitialized()
        }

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
                File(filesDir, "last_crash.txt").writeText(sw.toString().take(3500))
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
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrBlank()) {
                getSharedPreferences(FloatingPopupService.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(FloatingPopupService.KEY_SHARED_TEXT, sharedText)
                    .apply()
                launchFloatingPopup(sharedText)
            }
        }
    }

    private fun launchFloatingPopup(sharedText: String? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("🪟 Display Over Other Apps Permission")
                .setMessage("Floating Video Catcher popup ko Telegram aur doosre course apps ke upar chalane ke liye 'Allow display over other apps' ko ON karein.")
                .setPositiveButton("Allow Now") { _, _ ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivityForResult(intent, REQ_OVERLAY_PERMISSION)
                    } catch (_: Exception) {
                        toast("Settings me Overlay permission allow karein")
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        try {
            val svc = Intent(this, FloatingPopupService::class.java).apply {
                if (!sharedText.isNullOrBlank()) putExtra("shared_url", sharedText)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            toast("🪟 Floating Popup ON! Ab Telegram ya koi bhi app khol sakte hain.")
        } catch (e: Exception) {
            toast("Popup error: ${e.message}")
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
        } else if (requestCode == REQ_OVERLAY_PERMISSION) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) {
                launchFloatingPopup()
            } else {
                toast("⚠️ Overlay permission allow karein tabhi floating popup dikhega!")
            }
        } else if (requestCode == REQ_PICK_CHAT_FILE && resultCode == RESULT_OK) {
            val fileUri = data?.data ?: return
            handlePickedChatAttachment(fileUri)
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
                .setContentTitle("🚀 oT gram Update v$versionName Available!")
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
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, packageName)
            }
            startActivity(installIntent)
        } catch (e: Exception) {
            toast("Installer error: ${e.message}")
        }
    }

    // ---------------- STYLING & UI BUILDERS ----------------
    private fun cardBg(colorHex: String = "#162032", strokeHex: String = "#26354D"): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = 28f
            setStroke(2, Color.parseColor(strokeHex))
        }
    }

    private fun pillBg(colorHex: String): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = 999f
        }
    }

    private fun makeCard(bgHex: String = "#162032", strokeHex: String = "#26354D"): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgHex, strokeHex)
            setPadding(32, 30, 32, 30)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 22)
            layoutParams = lp
        }
    }

    private fun makeBtn(text: String, bgHex: String = "#2563EB", onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 22f
            }
            setPadding(24, 22, 24, 22)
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
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 18f
            }
            setPadding(16, 18, 16, 18)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                setMargins(0, 8, marginRight, 8)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeInput(hintText: String, isPassword: Boolean = false): EditText {
        return EditText(this).apply {
            hint = hintText
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            if (isPassword) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1220"))
                cornerRadius = 18f
                setStroke(2, Color.parseColor("#334155"))
            }
            setPadding(24, 22, 24, 22)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 8, 0, 10)
            layoutParams = lp
        }
    }

    private fun makeTitle(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 4, 0, 8)
        }
    }

    private fun makeSubLabel(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 12, 0, 4)
        }
    }

    private fun makeDivider(): View {
        return View(this).apply {
            setBackgroundColor(Color.parseColor("#26354D"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 2
            ).apply {
                setMargins(0, 18, 0, 16)
            }
        }
    }

    private fun selectTab(idx: Int) {
        activeTab = idx
        val tabs = listOf(tabBtnClone, tabBtnBots, tabBtnAccounts, tabBtnChats, tabBtnLogs)
        val pages = listOf(tabPageClone, tabPageBots, tabPageAccounts, tabPageChats, tabPageLogs)
        for (i in tabs.indices) {
            val isSel = (i == idx)
            tabs[i].background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isSel) "#2563EB" else "#162032"))
                cornerRadius = 18f
                if (!isSel) setStroke(2, Color.parseColor("#26354D"))
            }
            tabs[i].setTextColor(Color.parseColor(if (isSel) "#FFFFFF" else "#94A3B8"))
            pages[i].visibility = if (isSel) View.VISIBLE else View.GONE
        }
        if (idx == 3) {
            if (!chatsLoadedOnce) {
                chatsLoadedOnce = true
                loadInAppChatsList(instantFirst = true)
            }
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 42, 28, 64)
        }

        // --- TOP BRANDING HEADER ---
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4, 0, 4, 14)
        }
        val logoView = ImageView(this).apply {
            try {
                setImageDrawable(packageManager.getApplicationIcon(packageName))
            } catch (_: Throwable) {
                setImageResource(android.R.drawable.sym_def_app_icon)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(92, 92).apply {
                setMargins(0, 0, 18, 0)
            }
        }
        headerRow.addView(logoView)
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "oT gram"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME} • Zero-Storage Live RAM Pipe"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
        })
        val checkUpdBtn = Button(this).apply {
            text = "🔄 Update"
            setTextColor(Color.WHITE)
            textSize = 12f
            isAllCaps = false
            background = pillBg("#0284C7")
            setPadding(24, 12, 24, 12)
            setOnClickListener { checkForAppUpdate(manual = true) }
        }
        headerRow.addView(titleCol)
        headerRow.addView(checkUpdBtn)
        root.addView(headerRow)

        // --- LICENSE & STORAGE BADGE BAR ---
        licenseBanner = TextView(this).apply {
            text = "🟢 oT gram Active • 💾 RAM Streaming Ready"
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            background = cardBg("#064E3B", "#059669")
            setPadding(24, 14, 24, 14)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 14)
            layoutParams = lp
        }
        root.addView(licenseBanner)

        // --- IN-APP UPDATE BANNER ---
        updateBannerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#065F46", "#10B981")
            setPadding(26, 22, 26, 22)
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 16)
            layoutParams = lp
        }
        updateBannerText = TextView(this).apply {
            text = "🚀 New Update Available!"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 8)
        }
        updateBannerCard.addView(updateBannerText)
        updateBannerCard.addView(makeBtn("⬇️ Tap to Download & Install Update", "#10B981") {
            if (latestApkUrl.isNotBlank()) {
                downloadAndInstallUpdate(latestApkUrl, latestRemoteName)
            }
        })
        root.addView(updateBannerCard)

        // --- LIVE STATUS & STREAM PROGRESS CARD ---
        liveProgressCard = makeCard("#111C33", "#1E3A5F")
        statusBanner = TextView(this).apply {
            text = "⏳ Starting 24/7 Engine..."
            setTextColor(Color.parseColor("#E0F2FE"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 10)
        }
        liveProgressText = TextView(this).apply {
            text = "💾 Disk Usage: 0 MB (RAM Streaming Ready)"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 12f
            setPadding(0, 0, 0, 8)
        }
        liveProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                16
            )
        }
        liveProgressCard.addView(statusBanner)
        liveProgressCard.addView(liveProgressText)
        liveProgressCard.addView(liveProgressBar)
        root.addView(liveProgressCard)

        // ============================================================
        // 1. ACTIVATION CARD (Shown until Device Token is Activated)
        // ============================================================
        activationCard = makeCard().apply { visibility = View.GONE }
        activationCard.addView(makeTitle("🔒 Activate Device Token"))

        val devId = getPersistentDeviceId()
        activationCard.addView(TextView(this).apply {
            text = "📱 Device: ${getDeviceModelName()}\n🆔 ID: $devId\n\n" +
                   "• Ek token sirf isi ek device me lock hoga.\n" +
                   "• Ek baar activate hone ke baad reinstall par bhi dobara token nahi dalna padega."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            setPadding(0, 4, 0, 12)
        })

        val keyInput = makeInput("Enter Token OR Owner Admin Password")
        activationCard.addView(keyInput)

        activationCard.addView(makeBtn("✅ Verify & Unlock App", "#10B981") {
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
            val reqMsg = "Hello Admin! Mujhe oT gram ka Token chahiye.\n" +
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

        activationCard.addView(makeBtn("👑 Owner Admin Panel (Generate / Manage Tokens)", "#7C3AED") {
            openOwnerAdminDialog()
        })
        root.addView(activationCard)

        // ============================================================
        // 2. INITIAL LOGIN CARD (Shown when Licensed but 0 accounts)
        // ============================================================
        loginCard = makeCard().apply { visibility = View.GONE }
        buildOtpLoginForm(loginCard, "📱 Login Telegram Account")
        root.addView(loginCard)

        // ============================================================
        // 3. MAIN TABBED SHELL (Shown when Licensed & Logged In)
        // ============================================================
        mainAppShell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 18)
        }
        tabBtnClone = makeSmallBtn("🎯 Clone", "#2563EB", 1f, 6) { selectTab(0) }.apply { textSize = 11f; setPadding(8, 16, 8, 16) }
        tabBtnBots = makeSmallBtn("🤖 Bots", "#162032", 0.95f, 6) { selectTab(1) }.apply { textSize = 11f; setPadding(8, 16, 8, 16) }
        tabBtnAccounts = makeSmallBtn("👤 IDs", "#162032", 0.9f, 6) { selectTab(2) }.apply { textSize = 11f; setPadding(8, 16, 8, 16) }
        tabBtnChats = makeSmallBtn("💬 Chats", "#162032", 1.05f, 6) { selectTab(3) }.apply { textSize = 11f; setPadding(8, 16, 8, 16) }
        tabBtnLogs = makeSmallBtn("📡 Logs", "#162032", 0.95f, 0) { selectTab(4) }.apply { textSize = 11f; setPadding(8, 16, 8, 16) }
        tabBar.addView(tabBtnClone)
        tabBar.addView(tabBtnBots)
        tabBar.addView(tabBtnAccounts)
        tabBar.addView(tabBtnChats)
        tabBar.addView(tabBtnLogs)
        mainAppShell.addView(tabBar)

        // -------------------- TAB 0: CLONE & LIVE --------------------
        tabPageClone = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val popupCard = makeCard("#132238", "#0284C7")
        popupCard.addView(makeTitle("🪟 Universal Floating Video Catcher Popup"))
        popupCard.addView(TextView(this).apply {
            text = "Telegram ya kisi bhi web course app ke upar floating popup chalayein — video detect karke custom naam dein aur direct RAM se TG group me transfer ya phone me save karein:"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding(0, 0, 0, 8)
        })
        val popRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        popRow.addView(makeSmallBtn("🪟 Open Floating Popup", "#0284C7", 1.4f, 8) {
            launchFloatingPopup()
        })
        popRow.addView(makeSmallBtn("✖️ Off", "#475569", 0.7f, 0) {
            stopService(Intent(this, FloatingPopupService::class.java))
            toast("Floating Popup closed")
        })
        popupCard.addView(popRow)
        tabPageClone.addView(popupCard)

        val destCard = makeCard()
        destCard.addView(makeTitle("📂 Target Upload Group / Channel"))
        destStatusView = TextView(this).apply {
            text = "Target: Auto-Create New Channel"
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 13f
            setPadding(0, 0, 0, 8)
        }
        destCard.addView(destStatusView)

        val destInput = makeInput("Target Group Link / ID / @user (Optional)")
        destCard.addView(destInput)

        val destRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        destRow.addView(makeSmallBtn("📂 Pick Group", "#7C3AED", 1.2f, 8) {
            showGroupPickerDialog()
        })
        destRow.addView(makeSmallBtn("✅ Set", "#2563EB", 0.9f, 8) {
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
        destCard.addView(destRow)
        tabPageClone.addView(destCard)

        val actionCard = makeCard()
        actionCard.addView(makeTitle("🎯 Source Link & Sequence Mode"))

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
        actionCard.addView(modeGroup)

        actionCard.addView(makeSubLabel("📍 Clone Range (Sequence-wise):"))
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
        actionCard.addView(rangeGroup)

        val linkInput = makeInput("Paste Source Link: https://t.me/c/...")
        actionCard.addView(linkInput)

        actionCard.addView(makeBtn("⚡ Single Video → Target Group (RAM Pipe)", "#0D9488") {
            toast("Starting zero-storage RAM stream...")
            executor.execute {
                val res = safeJson(pyCall("ui_single_to_group", linkInput.text.toString()))
                uiHandler.post { toast(res.optString("msg", "Done")) }
            }
        })

        actionCard.addView(makeBtn("⬇️ Save Single Video to Phone Gallery/Downloads", "#0284C7") {
            executor.execute {
                val res = safeJson(pyCall("ui_single_download", linkInput.text.toString()))
                uiHandler.post { toast(res.optString("msg", "Done")) }
            }
        })

        scanResultView = TextView(this).apply {
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 13f
            visibility = View.GONE
            setPadding(0, 10, 0, 10)
        }
        actionCard.addView(scanResultView)

        lateinit var confirmCloneBtn: Button

        actionCard.addView(makeBtn("🔍 Scan & Preview Clone", "#2563EB") {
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

        confirmCloneBtn = makeBtn("✅ Confirm & Start RAM Stream Clone", "#10B981") {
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
        actionCard.addView(confirmCloneBtn)

        actionCard.addView(makeBtn("📡 Start 24/7 Live Monitor (Auto-Resume on Reboot)", "#7C3AED") {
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
            setPadding(0, 12, 0, 4)
        }
        ctrlRow.addView(makeSmallBtn("⏸️ Pause", "#D97706", 1f, 8) {
            executor.execute {
                val res = safeJson(pyCall("ui_task_control", "pause"))
                uiHandler.post {
                    toast(res.optString("msg", "Paused"))
                    refreshUiState()
                }
            }
        })
        ctrlRow.addView(makeSmallBtn("▶️ Resume", "#059669", 1f, 8) {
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
        actionCard.addView(ctrlRow)
        tabPageClone.addView(actionCard)
        mainAppShell.addView(tabPageClone)

        // -------------------- TAB 1: MULTI-BOT POOL, CAPTION & FILTERS --------------------
        tabPageBots = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        // 1A. Multi-Bot Upload Pool
        val botCard = makeCard()
        botCard.addView(makeTitle("🤖 Multi-Bot Upload Pool (Round-Robin)"))
        botStatusView = TextView(this).apply {
            text = "⚡ Direct RAM Pipe (No Bot)"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 13f
            setPadding(0, 0, 0, 8)
        }
        botCard.addView(botStatusView)

        botPoolContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        botCard.addView(botPoolContainer)

        val botTokenInput = makeInput("Add @BotFather Token (123456:ABC...)")
        botCard.addView(botTokenInput)

        val botRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        botRow.addView(makeSmallBtn("➕ Add Bot to Pool", "#059669", 1.5f, 10) {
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
        botRow.addView(makeSmallBtn("🗑️ Clear All", "#475569", 1f, 0) {
            executor.execute {
                val res = safeJson(pyCall("ui_clear_bot_token"))
                uiHandler.post {
                    toast(res.optString("msg", "Cleared"))
                    refreshUiState()
                }
            }
        })
        botCard.addView(botRow)

        safeModeCheck = CheckBox(this).apply {
            text = "🛡️ Safe Mode (3 Conn + 5m Auto Rest / 25 Videos)"
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 13f
            isChecked = true
            setPadding(8, 12, 8, 4)
            setOnCheckedChangeListener { _, checked ->
                executor.execute {
                    val res = safeJson(pyCall("ui_set_safe_mode", checked.toString()))
                    uiHandler.post { toast(res.optString("msg", "Updated")) }
                }
            }
        }
        botCard.addView(safeModeCheck)
        tabPageBots.addView(botCard)

        // 1B. Smart Caption Cleaner & Auto-Branding
        val capCard = makeCard()
        capCard.addView(makeTitle("✍️ Smart Caption Cleaner & Auto-Branding"))
        stripMentionsCheck = CheckBox(this).apply {
            text = "🧹 Auto-Remove @usernames from captions"
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        stripLinksCheck = CheckBox(this).apply {
            text = "🔗 Auto-Remove https:// & t.me links"
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        findTextInput = makeInput("Find word / @old_channel (Optional)")
        replaceTextInput = makeInput("Replace with (Optional)")
        footerTextInput = makeInput("Custom Footer / Branding (e.g. Uploaded by @MyChannel)")

        capCard.addView(stripMentionsCheck)
        capCard.addView(stripLinksCheck)
        capCard.addView(findTextInput)
        capCard.addView(replaceTextInput)
        capCard.addView(footerTextInput)
        capCard.addView(makeBtn("💾 Save Caption & Branding Rules", "#2563EB") {
            val sl = stripLinksCheck.isChecked.toString()
            val sm = stripMentionsCheck.isChecked.toString()
            val ft = findTextInput.text.toString()
            val rt = replaceTextInput.text.toString()
            val fo = footerTextInput.text.toString()
            executor.execute {
                val res = safeJson(pyCall("ui_set_caption_rules", sl, sm, ft, rt, fo))
                uiHandler.post { toast(res.optString("msg", "Saved")) }
            }
        })
        tabPageBots.addView(capCard)

        // 1C. Media Filters & Duplicate Skipper
        val fltCard = makeCard()
        fltCard.addView(makeTitle("🎛️ Media Filters & Duplicate Skipper"))
        onlyVideosCheck = CheckBox(this).apply {
            text = "🎬 Only Videos Mode (Skip text, photos, stickers)"
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        skipDuplicatesCheck = CheckBox(this).apply {
            text = "♻️ Skip Duplicate Videos (Auto-dedupe)"
            setTextColor(Color.WHITE)
            textSize = 13f
            isChecked = true
        }
        minSizeInput = makeInput("Min Video Size in MB (e.g. 5 to skip short promos)").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        dupCountLabel = TextView(this).apply {
            text = "Tracked Unique Media IDs: 0"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            setPadding(4, 4, 4, 8)
        }
        fltCard.addView(onlyVideosCheck)
        fltCard.addView(skipDuplicatesCheck)
        fltCard.addView(minSizeInput)
        fltCard.addView(dupCountLabel)

        val fltRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fltRow.addView(makeSmallBtn("💾 Save Filters", "#059669", 1.3f, 10) {
            val ov = onlyVideosCheck.isChecked.toString()
            val ms = minSizeInput.text.toString()
            val sd = skipDuplicatesCheck.isChecked.toString()
            executor.execute {
                val res = safeJson(pyCall("ui_set_filters", ov, ms, sd))
                uiHandler.post { toast(res.optString("msg", "Saved")) }
            }
        })
        fltRow.addView(makeSmallBtn("🧹 Clear History", "#475569", 1f, 0) {
            executor.execute {
                val res = safeJson(pyCall("ui_clear_duplicate_history"))
                uiHandler.post {
                    toast(res.optString("msg", "Cleared"))
                    refreshUiState()
                }
            }
        })
        fltCard.addView(fltRow)
        tabPageBots.addView(fltCard)
        mainAppShell.addView(tabPageBots)

        // -------------------- TAB 2: MULTI-ACCOUNT & BACKUP --------------------
        tabPageAccounts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val accListCard = makeCard()
        accListCard.addView(makeTitle("🔗 Cross-Account Linker & Multi-Account"))
        accListCard.addView(TextView(this).apply {
            text = "1 ID ko 📥 Reader (Private Group) aur doosri ID ko 🔗 Link Uploader (Target Group) banayein — dono ke beech direct RAM pipe se chunks upload honge:"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding(0, 0, 0, 10)
        })
        accountsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accListCard.addView(accountsContainer)
        tabPageAccounts.addView(accListCard)

        val addAccCard = makeCard()
        buildOtpLoginForm(addAccCard, "➕ Add Another Telegram Account")
        tabPageAccounts.addView(addAccCard)

        val backupCard = makeCard()
        backupCard.addView(makeTitle("💾 Settings & Monitors Backup"))
        backupCard.addView(TextView(this).apply {
            text = "Apne 24/7 Monitors, Bot Pool, Caption Rules aur Filters ka backup copy ya restore karein:"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            setPadding(0, 0, 0, 10)
        })
        val bkpRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bkpRow.addView(makeSmallBtn("📤 Copy Backup", "#2563EB", 1f, 10) {
            executor.execute {
                val res = safeJson(pyCall("ui_export_backup"))
                uiHandler.post {
                    val bkp = res.optString("backup", "")
                    if (bkp.isNotBlank()) {
                        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("TGCloneBackup", bkp))
                        toast("✅ Backup JSON copied to clipboard!")
                    }
                }
            }
        })
        bkpRow.addView(makeSmallBtn("📥 Restore Backup", "#059669", 1f, 0) {
            showRestoreBackupDialog()
        })
        backupCard.addView(bkpRow)
        tabPageAccounts.addView(backupCard)

        val adminOwnerCard = makeCard("#1E1B4B", "#7C3AED")
        adminOwnerCard.addView(makeTitle("👑 Owner Token & User Manager"))
        adminOwnerCard.addView(TextView(this).apply {
            text = "Supabase website khole bina yahin se naye users ke liye 1-Day, 7-Day, 30-Day ya Lifetime tokens banayein, device lock reset karein ya block karein:"
            setTextColor(Color.parseColor("#DDD6FE"))
            textSize = 12f
            setPadding(0, 0, 0, 10)
        })
        adminOwnerCard.addView(makeBtn("👑 Open Owner Admin Panel", "#7C3AED") {
            openOwnerAdminDialog()
        })
        // Token manager removed: app no longer uses device licenses or activation tokens.

        mainAppShell.addView(tabPageAccounts)

        // -------------------- TAB 3: IN-APP TELEGRAM CHATS & STREAM PLAYER --------------------
        tabPageChats = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        // Account Switcher Bar for Chats
        val chatAccCard = makeCard("#111C33", "#1E3A5F")
        chatAccCard.addView(TextView(this).apply {
            text = "📱 Active Telegram Account (Tap to Switch):"
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 6)
        })
        val accHScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        chatAccSwitcherRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        accHScroll.addView(chatAccSwitcherRow)
        chatAccCard.addView(accHScroll)
        tabPageChats.addView(chatAccCard)

        // SECTION A: ALL CHATS, GROUPS, CHANNELS & ARCHIVED LIST
        chatListSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val searchCard = makeCard()
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chatSearchInput = EditText(this).apply {
            hint = "🔍 Search channel, @username, or paste t.me link..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 13f
            setSingleLine(true)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1220"))
                cornerRadius = 16f
                setStroke(2, Color.parseColor("#334155"))
            }
            setPadding(20, 16, 20, 16)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    loadInAppChatsList(instantFirst = false)
                    true
                } else false
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, 10, 0)
            }
        }
        val searchGoBtn = Button(this).apply {
            text = "🔍"
            setTextColor(Color.WHITE)
            textSize = 14f
            background = pillBg("#2563EB")
            setPadding(22, 14, 22, 14)
            setOnClickListener { loadInAppChatsList() }
        }
        val refreshChatsBtn = Button(this).apply {
            text = "🔄"
            setTextColor(Color.WHITE)
            textSize = 14f
            background = pillBg("#059669")
            setPadding(22, 14, 22, 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(8, 0, 0, 0) }
            setOnClickListener {
                chatSearchInput.setText("")
                loadInAppChatsList()
            }
        }
        searchRow.addView(chatSearchInput)
        searchRow.addView(searchGoBtn)
        searchRow.addView(refreshChatsBtn)
        searchCard.addView(searchRow)

        val filterHScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 10, 0, 4)
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chatFilterAllBtn = Button(this).apply { text = "🌐 All"; textSize = 11f; isAllCaps = false; setPadding(22, 12, 22, 12); setOnClickListener { setChatCategoryFilter("all") } }
        chatFilterChanBtn = Button(this).apply { text = "📢 Channels"; textSize = 11f; isAllCaps = false; setPadding(22, 12, 22, 12); setOnClickListener { setChatCategoryFilter("channel") } }
        chatFilterGrpBtn = Button(this).apply { text = "👥 Groups"; textSize = 11f; isAllCaps = false; setPadding(22, 12, 22, 12); setOnClickListener { setChatCategoryFilter("group") } }
        chatFilterPrivBtn = Button(this).apply { text = "👤 Private"; textSize = 11f; isAllCaps = false; setPadding(22, 12, 22, 12); setOnClickListener { setChatCategoryFilter("private") } }
        chatFilterArchBtn = Button(this).apply { text = "📦 Archived"; textSize = 11f; isAllCaps = false; setPadding(22, 12, 22, 12); setOnClickListener { setChatCategoryFilter("archived") } }
        for (b in listOf(chatFilterAllBtn, chatFilterChanBtn, chatFilterGrpBtn, chatFilterPrivBtn, chatFilterArchBtn)) {
            b.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 8, 0) }
            filterRow.addView(b)
        }
        filterHScroll.addView(filterRow)
        searchCard.addView(filterHScroll)

        chatCountLabel = TextView(this).apply {
            text = "All joined channels, groups & archived chats"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(4, 4, 4, 0)
        }
        searchCard.addView(chatCountLabel)
        chatListSection.addView(searchCard)

        chatDialogsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        chatListSection.addView(chatDialogsContainer)
        tabPageChats.addView(chatListSection)

        // SECTION B: FULL TELEGRAM-STYLE CHAT ROOM
        chatRoomSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val roomHeaderCard = makeCard("#132238", "#2563EB")
        val roomTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backToChatsBtn = Button(this).apply {
            text = "← Back"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = pillBg("#334155")
            setPadding(20, 10, 20, 10)
            setOnClickListener {
                activeOpenChatId = ""
                activeTopicId = 0
                chatReplyToMsgId = 0
                chatReplyBar.visibility = View.GONE
                chatRoomSection.visibility = View.GONE
                chatListSection.visibility = View.VISIBLE
            }
        }
        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 0, 10, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        chatRoomTitleView = TextView(this).apply {
            text = "Chat"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }
        chatRoomSubView = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 11f
        }
        titleStack.addView(chatRoomTitleView)
        titleStack.addView(chatRoomSubView)

        val roomRefreshBtn = Button(this).apply {
            text = "🔄"
            setTextColor(Color.WHITE)
            textSize = 13f
            background = pillBg("#0284C7")
            setPadding(16, 10, 16, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 6, 0) }
            setOnClickListener {
                if (activeOpenChatId.isNotBlank()) {
                    openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                }
            }
        }
        val roomMenuBtn = Button(this).apply {
            text = "⋮"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            background = pillBg("#334155")
            setPadding(18, 10, 18, 10)
            setOnClickListener { showChatRoomOptionsDialog() }
        }
        roomTopRow.addView(backToChatsBtn)
        roomTopRow.addView(titleStack)
        roomTopRow.addView(roomRefreshBtn)
        roomTopRow.addView(roomMenuBtn)
        roomHeaderCard.addView(roomTopRow)

        // Pinned message bar inside chat
        chatPinnedBanner = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 12f
            background = cardBg("#0B1220", "#D97706")
            setPadding(18, 10, 18, 10)
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 10, 0, 0)
            layoutParams = lp
        }
        roomHeaderCard.addView(chatPinnedBanner)

        // Forum Topics horizontal bar (shown automatically for Forum groups)
        chatTopicsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setPadding(0, 10, 0, 2)
        }
        chatTopicsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chatTopicsScroll.addView(chatTopicsRow)
        roomHeaderCard.addView(chatTopicsScroll)

        // Join button if viewing an unjoined public channel
        chatJoinBtn = makeBtn("➕ Join Channel / Group", "#10B981") {
            if (activeOpenChatId.isBlank()) return@makeBtn
            executor.execute {
                val res = safeJson(pyCall("ui_chat_msg_action", selectedChatAccId, activeOpenChatId, 0, "join", ""))
                uiHandler.post {
                    toast(res.optString("msg", "Joined"))
                    openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                }
            }
        }.apply { visibility = View.GONE }
        roomHeaderCard.addView(chatJoinBtn)

        // In-Chat Search Bar (Search inside this group/channel)
        val roomSearchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 10, 0, 4)
        }
        chatRoomSearchInput = EditText(this).apply {
            hint = "🔍 Search lecture, PDF or keyword in this group..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 12f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    if (activeOpenChatId.isNotBlank()) {
                        openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                    }
                    true
                } else false
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1220"))
                cornerRadius = 14f
                setStroke(2, Color.parseColor("#334155"))
            }
            setPadding(16, 12, 16, 12)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, 8, 0)
            }
        }
        val roomSearchBtn = Button(this).apply {
            text = "🔍"
            setTextColor(Color.WHITE)
            textSize = 12f
            background = pillBg("#2563EB")
            setPadding(18, 10, 18, 10)
            setOnClickListener {
                if (activeOpenChatId.isNotBlank()) {
                    openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                }
            }
        }
        val roomClearSearchBtn = Button(this).apply {
            text = "✖️"
            setTextColor(Color.WHITE)
            textSize = 11f
            background = pillBg("#475569")
            setPadding(16, 10, 16, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(6, 0, 0, 0) }
            setOnClickListener {
                chatRoomSearchInput.setText("")
                if (activeOpenChatId.isNotBlank()) {
                    openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                }
            }
        }
        roomSearchRow.addView(chatRoomSearchInput)
        roomSearchRow.addView(roomSearchBtn)
        roomSearchRow.addView(roomClearSearchBtn)
        roomHeaderCard.addView(roomSearchRow)

        // Media & All Files Filter Bar inside Chat (All | Videos | Files/PDF | Photos)
        val roomMediaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6, 0, 4)
        }
        roomFilterAllBtn = makeSmallBtn("💬 All", "#2563EB", 0.95f, 6) { setRoomMediaFilter("all") }.apply { textSize = 11f; setPadding(6, 10, 6, 10) }
        roomFilterVidBtn = makeSmallBtn("🎬 Videos", "#0B1220", 1.1f, 6) { setRoomMediaFilter("video") }.apply { textSize = 11f; setPadding(6, 10, 6, 10) }
        roomFilterFileBtn = makeSmallBtn("📄 Files/PDF", "#0B1220", 1.15f, 6) { setRoomMediaFilter("file") }.apply { textSize = 11f; setPadding(6, 10, 6, 10) }
        roomFilterPhotoBtn = makeSmallBtn("🖼️ Photos", "#0B1220", 1f, 0) { setRoomMediaFilter("photo") }.apply { textSize = 11f; setPadding(6, 10, 6, 10) }
        roomMediaRow.addView(roomFilterAllBtn)
        roomMediaRow.addView(roomFilterVidBtn)
        roomMediaRow.addView(roomFilterFileBtn)
        roomMediaRow.addView(roomFilterPhotoBtn)
        roomHeaderCard.addView(roomMediaRow)

        roomHeaderCard.addView(makeBtn("⬆️ Load Older Messages / Files", "#1E293B") {
            if (activeOpenChatId.isNotBlank() && oldestLoadedMsgId > 0) {
                openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = true, topicId = activeTopicId)
            }
        })
        chatRoomSection.addView(roomHeaderCard)

        chatMessagesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        chatRoomSection.addView(chatMessagesContainer)

        // Bottom Telegram-Style Composer (Attachment + Reply Quote + Text + Send)
        val composerCard = makeCard("#111C33", "#334155")
        chatReplyBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#0B1220", "#38BDF8")
            setPadding(16, 10, 16, 10)
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 8)
            layoutParams = lp
        }
        chatReplyLabel = TextView(this).apply {
            text = "Replying..."
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancelReplyBtn = Button(this).apply {
            text = "✖️"
            setTextColor(Color.WHITE)
            textSize = 11f
            background = pillBg("#DC2626")
            setPadding(14, 4, 14, 4)
            setOnClickListener {
                chatReplyToMsgId = 0
                chatReplyBar.visibility = View.GONE
            }
        }
        chatReplyBar.addView(chatReplyLabel)
        chatReplyBar.addView(cancelReplyBtn)
        composerCard.addView(chatReplyBar)

        val composeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val attachFileBtn = Button(this).apply {
            text = "📎"
            setTextColor(Color.WHITE)
            textSize = 16f
            background = pillBg("#334155")
            setPadding(18, 14, 18, 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 8, 0) }
            setOnClickListener {
                if (activeOpenChatId.isBlank()) return@setOnClickListener
                try {
                    val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "*/*"
                        addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    startActivityForResult(Intent.createChooser(pick, "Select Photo, Video or File"), REQ_PICK_CHAT_FILE)
                } catch (e: Exception) {
                    toast("Picker error: ${e.message}")
                }
            }
        }
        chatMsgInput = EditText(this).apply {
            hint = "Message..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1220"))
                cornerRadius = 18f
                setStroke(2, Color.parseColor("#334155"))
            }
            setPadding(20, 16, 20, 16)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, 8, 0)
            }
        }
        val sendChatMsgBtn = Button(this).apply {
            text = "➤"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            background = pillBg("#10B981")
            setPadding(24, 14, 24, 14)
            setOnClickListener {
                val msgTxt = chatMsgInput.text.toString().trim()
                if (msgTxt.isBlank() || activeOpenChatId.isBlank()) return@setOnClickListener
                chatMsgInput.setText("")
                val repId = if (chatReplyToMsgId > 0) chatReplyToMsgId else activeTopicId
                chatReplyToMsgId = 0
                chatReplyBar.visibility = View.GONE
                executor.execute {
                    val res = safeJson(pyCall("ui_chat_send_text", selectedChatAccId, activeOpenChatId, msgTxt, repId))
                    uiHandler.post {
                        if (res.optBoolean("ok")) {
                            openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                        } else {
                            toast(res.optString("msg", "Send failed"))
                        }
                    }
                }
            }
        }
        composeRow.addView(attachFileBtn)
        composeRow.addView(chatMsgInput)
        composeRow.addView(sendChatMsgBtn)
        composerCard.addView(composeRow)
        chatRoomSection.addView(composerCard)

        tabPageChats.addView(chatRoomSection)
        mainAppShell.addView(tabPageChats)

        // -------------------- TAB 4: 24/7 MONITORS & LOGS --------------------
        tabPageLogs = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val monCard = makeCard()
        monCard.addView(makeTitle("📡 Active 24/7 Live Monitors"))
        monitorsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        monCard.addView(monitorsContainer)
        tabPageLogs.addView(monCard)

        val logCard = makeCard("#0D1526", "#1E293B")
        logCard.addView(makeTitle("📟 Live Activity Logs"))
        logsView = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            text = "Waiting for engine..."
        }
        logCard.addView(logsView)
        tabPageLogs.addView(logCard)
        mainAppShell.addView(tabPageLogs)

        root.addView(mainAppShell)

        scroll.addView(root)
        setContentView(scroll)
        selectTab(0)
    }

    private fun buildOtpLoginForm(container: LinearLayout, heading: String) {
        container.addView(makeTitle(heading))

        var useCustomApiMode = false

        val modeHintText = TextView(this).apply {
            text = "✅ Direct Mode: Sirf apna Phone Number dalein aur OTP se login karein (API ID/Hash ki zaroorat nahi)."
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 12f
            setPadding(0, 2, 0, 10)
        }

        val apiBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        apiBox.addView(TextView(this).apply {
            text = "🔑 Custom my.telegram.org API ID & Hash (Optional):"
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 12f
            setPadding(0, 4, 0, 6)
        })
        val apiIdInput = makeInput("Telegram API ID (numbers, e.g. 24159876)").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val apiHashInput = makeInput("Telegram API Hash (32-char code)")
        apiBox.addView(apiIdInput)
        apiBox.addView(apiHashInput)

        lateinit var btnDirectMode: Button
        lateinit var btnCustomApiMode: Button

        fun updateLoginModeUi() {
            btnDirectMode.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (!useCustomApiMode) "#059669" else "#0B1220"))
                cornerRadius = 18f
                if (useCustomApiMode) setStroke(2, Color.parseColor("#334155"))
            }
            btnCustomApiMode.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (useCustomApiMode) "#2563EB" else "#0B1220"))
                cornerRadius = 18f
                if (!useCustomApiMode) setStroke(2, Color.parseColor("#334155"))
            }
            apiBox.visibility = if (useCustomApiMode) View.VISIBLE else View.GONE
            modeHintText.text = if (!useCustomApiMode) {
                "✅ Direct Mode: Sirf Phone Number (+91...) dalein aur OTP se login karein."
            } else {
                "🔑 Custom API Mode: Apni personal API ID aur Hash ke sath login karein."
            }
            modeHintText.setTextColor(Color.parseColor(if (!useCustomApiMode) "#A7F3D0" else "#FDE68A"))
        }

        val modeSwitchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 4, 0, 8)
        }
        btnDirectMode = makeSmallBtn("📱 Direct Number + OTP", "#059669", 1f, 8) {
            useCustomApiMode = false
            apiIdInput.setText("")
            apiHashInput.setText("")
            updateLoginModeUi()
            executor.execute { pyCall("ui_clear_custom_api") }
        }
        btnCustomApiMode = makeSmallBtn("🔑 Custom API + Hash", "#0B1220", 1f, 0) {
            useCustomApiMode = true
            updateLoginModeUi()
        }
        modeSwitchRow.addView(btnDirectMode)
        modeSwitchRow.addView(btnCustomApiMode)

        val toggleApiBtn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(modeSwitchRow)
            addView(modeHintText)
        }

        val phoneInput = makeInput("Phone Number: +919876543210")
        val otpInput = makeInput("Enter OTP (e.g. 12345)").apply { visibility = View.GONE }
        val twoFaInput = makeInput("Enter 2FA Password", true).apply { visibility = View.GONE }

        lateinit var verifyOtpBtn: Button
        lateinit var verify2faBtn: Button


        val qrImage = ImageView(this).apply {
            visibility = View.GONE
            adjustViewBounds = true
            setPadding(12, 12, 12, 12)
        }
        val qrStatus = TextView(this).apply {
            text = "QR login: Telegram app se scan karke sign in karein."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            visibility = View.GONE
            setPadding(0, 8, 0, 8)
        }
        var currentQrBitmap: Bitmap? = null
        var qrPolling = false
        lateinit var saveQrBtn: Button
        fun pollQrStatus() {
            if (!qrPolling) return
            executor.execute {
                val state = safeJson(pyCall("ui_qr_status"))
                uiHandler.post {
                    val status = state.optString("status", "pending")
                    qrStatus.text = state.optString("msg", "Waiting for QR scan...")
                    when (status) {
                        "success" -> {
                            qrPolling = false
                            qrImage.visibility = View.GONE
                            saveQrBtn.visibility = View.GONE
                            refreshUiState()
                        }
                        "expired", "error", "need_2fa" -> {
                            qrPolling = false
                            if (status == "need_2fa") {
                                twoFaInput.visibility = View.VISIBLE
                                verify2faBtn.visibility = View.VISIBLE
                                qrStatus.text = "🔐 Telegram 2-Step Verification password enter karein."
                            }
                        }
                        else -> uiHandler.postDelayed({ pollQrStatus() }, 1800)
                    }
                }
            }
        }
        val startQrBtn = makeBtn("🔳 Login with Telegram QR", "#7C3AED") {
            qrStatus.visibility = View.VISIBLE
            qrStatus.text = "Connecting to Telegram..."
            qrImage.visibility = View.GONE
            saveQrBtn.visibility = View.GONE
            executor.execute {
                val res = safeJson(pyCall("ui_start_qr_login"))
                uiHandler.post {
                    toast(res.optString("msg", "QR login"))
                    val qrUrl = res.optString("url", "")
                    if (res.optBoolean("ok") && qrUrl.isNotBlank()) {
                        try {
                            val matrix = QRCodeWriter().encode(qrUrl, BarcodeFormat.QR_CODE, 720, 720)
                            val bmp = Bitmap.createBitmap(720, 720, Bitmap.Config.ARGB_8888)
                            for (x in 0 until 720) for (y in 0 until 720) {
                                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
                            }
                            currentQrBitmap = bmp
                            qrImage.setImageBitmap(bmp)
                            qrImage.visibility = View.VISIBLE
                            saveQrBtn.visibility = View.VISIBLE
                            qrStatus.text = "Telegram → Settings → Devices → Link Desktop Device → Scan QR"
                            qrPolling = true
                            pollQrStatus()
                        } catch (ex: Exception) {
                            qrStatus.text = "QR render error: ${ex.message}"
                        }
                    } else {
                        qrStatus.text = res.optString("msg", "QR login start nahi hua.")
                    }
                }
            }
        }
        saveQrBtn = makeBtn("💾 Save QR to Gallery", "#0D9488") {
            val bmp = currentQrBitmap
            if (bmp == null) {
                toast("Pehle QR generate karein.")
            } else {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "oTgram-Telegram-Login-QR-${System.currentTimeMillis()}.png")
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/oT gram")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Gallery destination unavailable")
                    contentResolver.openOutputStream(uri)?.use { out ->
                        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IllegalStateException("QR image save failed")
                    } ?: throw IllegalStateException("Cannot open Gallery file")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                    }
                    toast("QR Gallery/oT gram mein save ho gaya. ⚠️ Is QR ko private rakhein.")
                } catch (ex: Exception) {
                    toast("Gallery save error: ${ex.message}")
                }
            }
        }.apply { visibility = View.GONE }

        val sendOtpBtn = makeBtn("📩 Send OTP", "#2563EB") {
            toast("Sending OTP...")
            val ph = phoneInput.text.toString()
            val cid = if (useCustomApiMode) apiIdInput.text.toString() else "__DIRECT__"
            val chash = if (useCustomApiMode) apiHashInput.text.toString() else ""
            executor.execute {
                val res = safeJson(pyCall("ui_send_code", ph, cid, chash))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    if (res.optBoolean("need_api")) {
                        useCustomApiMode = true
                        updateLoginModeUi()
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
                    if (res.optBoolean("ok") && !res.optBoolean("need_2fa")) {
                        phoneInput.setText("")
                        otpInput.setText("")
                        otpInput.visibility = View.GONE
                        verifyOtpBtn.visibility = View.GONE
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
                    if (res.optBoolean("ok")) {
                        phoneInput.setText("")
                        otpInput.setText("")
                        twoFaInput.setText("")
                        otpInput.visibility = View.GONE
                        verifyOtpBtn.visibility = View.GONE
                        twoFaInput.visibility = View.GONE
                        verify2faBtn.visibility = View.GONE
                    }
                    refreshUiState()
                }
            }
        }.apply { visibility = View.GONE }

        container.addView(toggleApiBtn)
        container.addView(apiBox)
        container.addView(startQrBtn)
        container.addView(qrStatus)
        container.addView(qrImage)
        container.addView(saveQrBtn)
        container.addView(phoneInput)
        container.addView(sendOtpBtn)
        container.addView(otpInput)
        container.addView(verifyOtpBtn)
        container.addView(twoFaInput)
        container.addView(verify2faBtn)
    }

    private var cachedAdminSecret = ""

    private fun openOwnerAdminDialog() {
        if (cachedAdminSecret.isNotBlank()) {
            showAdminManagerSheet(cachedAdminSecret)
            return
        }
        val passInput = makeInput("Enter Owner ADMIN_SECRET Password", isPassword = true)
        AlertDialog.Builder(this)
            .setTitle("👑 Owner Admin Verification")
            .setMessage("Apna ADMIN_SECRET password dalein (Default: admin1234):")
            .setView(passInput)
            .setPositiveButton("Unlock Panel") { _, _ ->
                val sec = passInput.text.toString().trim()
                executor.execute {
                    val res = safeJson(pyCall("ui_admin_verify", sec))
                    uiHandler.post {
                        if (res.optBoolean("ok")) {
                            cachedAdminSecret = sec
                            showAdminManagerSheet(sec)
                        } else {
                            toast(res.optString("msg", "❌ Wrong Admin Password!"))
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAdminManagerSheet(secret: String) {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 28, 36, 28)
        }

        box.addView(TextView(this).apply {
            text = "⚡ 1-Tap Generate New Token (Auto-Copies):"
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 8)
        })

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 0)
        }

        fun reloadTokenList() {
            listBox.removeAllViews()
            listBox.addView(TextView(this).apply {
                text = "⏳ Loading tokens from cloud..."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
            })
            executor.execute {
                val res = safeJson(pyCall("ui_admin_list_tokens", secret))
                uiHandler.post {
                    listBox.removeAllViews()
                    if (!res.optBoolean("ok")) {
                        listBox.addView(TextView(this).apply {
                            text = res.optString("msg", "Failed to load tokens")
                            setTextColor(Color.parseColor("#FCA5A5"))
                            textSize = 12f
                        })
                        return@post
                    }
                    val arr = res.optJSONArray("items") ?: JSONArray()
                    if (arr.length() == 0) {
                        listBox.addView(TextView(this).apply {
                            text = "No tokens yet. Tap any button above to generate!"
                            setTextColor(Color.parseColor("#94A3B8"))
                            textSize = 12f
                        })
                        return@post
                    }
                    for (i in 0 until arr.length()) {
                        val it = arr.getJSONObject(i)
                        val tok = it.getString("token")
                        val lbl = it.optString("label", "")
                        val st = it.optString("status", "")
                        val dev = it.optString("device_name", "")
                        val isRev = it.optBoolean("revoked", false)

                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            background = cardBg("#0B1220", "#334155")
                            setPadding(20, 14, 20, 14)
                            val lp = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            )
                            lp.setMargins(0, 6, 0, 6)
                            layoutParams = lp
                        }
                        row.addView(TextView(this).apply {
                            text = "🔑 $tok  [$lbl]\n$st • 📱 $dev"
                            setTextColor(Color.WHITE)
                            textSize = 12f
                        })
                        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        actRow.addView(makeSmallBtn("📋 Copy", "#2563EB", 1f, 6) {
                            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("TGToken", tok))
                            toast("Copied: $tok")
                        })
                        actRow.addView(makeSmallBtn("🔓 Reset", "#D97706", 1f, 6) {
                            executor.execute {
                                val mres = safeJson(pyCall("ui_admin_manage_token", secret, tok, "reset_device"))
                                uiHandler.post {
                                    toast(mres.optString("msg", "Reset"))
                                    reloadTokenList()
                                }
                            }
                        })
                        actRow.addView(makeSmallBtn(
                            if (isRev) "✅ Unblock" else "🚫 Block",
                            if (isRev) "#059669" else "#DC2626",
                            1f,
                            6
                        ) {
                            val actName = if (isRev) "unrevoke" else "revoke"
                            executor.execute {
                                val mres = safeJson(pyCall("ui_admin_manage_token", secret, tok, actName))
                                uiHandler.post {
                                    toast(mres.optString("msg", "Done"))
                                    reloadTokenList()
                                }
                            }
                        })
                        actRow.addView(makeSmallBtn("🗑️", "#475569", 0.6f, 0) {
                            executor.execute {
                                val mres = safeJson(pyCall("ui_admin_manage_token", secret, tok, "delete"))
                                uiHandler.post {
                                    toast(mres.optString("msg", "Deleted"))
                                    reloadTokenList()
                                }
                            }
                        })
                        row.addView(actRow)
                        listBox.addView(row)
                    }
                }
            }
        }

        fun createPlanToken(hours: Int, label: String) {
            toast("Generating $label token...")
            executor.execute {
                val res = safeJson(pyCall("ui_admin_create_token", secret, hours.toString(), label))
                uiHandler.post {
                    val msg = res.optString("msg", "Done")
                    toast(msg)
                    val newTok = res.optString("token", "")
                    if (newTok.isNotBlank()) {
                        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("TGToken", newTok))
                    }
                    reloadTokenList()
                }
            }
        }

        val genRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        genRow1.addView(makeSmallBtn("+ 1 Day", "#0284C7", 1f, 8) { createPlanToken(24, "1 Day") })
        genRow1.addView(makeSmallBtn("+ 7 Days", "#2563EB", 1f, 0) { createPlanToken(168, "7 Days") })

        val genRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        genRow2.addView(makeSmallBtn("+ 30 Days", "#059669", 1f, 8) { createPlanToken(720, "30 Days") })
        genRow2.addView(makeSmallBtn("+ Lifetime", "#7C3AED", 1f, 0) { createPlanToken(0, "Lifetime") })

        box.addView(genRow1)
        box.addView(genRow2)
        box.addView(makeDivider())
        box.addView(TextView(this).apply {
            text = "📋 All User Tokens & Locked Devices:"
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(listBox)
        scroll.addView(box)

        AlertDialog.Builder(this)
            .setTitle("👑 Owner Token & User Manager")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()

        reloadTokenList()
    }

    private fun setChatCategoryFilter(filterType: String) {
        selectedChatFilter = filterType
        val map = listOf(
            Pair("all", chatFilterAllBtn),
            Pair("channel", chatFilterChanBtn),
            Pair("group", chatFilterGrpBtn),
            Pair("private", chatFilterPrivBtn),
            Pair("archived", chatFilterArchBtn)
        )
        for ((key, btn) in map) {
            val sel = (key == filterType)
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (sel) "#2563EB" else "#0B1220"))
                cornerRadius = 16f
                if (!sel) setStroke(2, Color.parseColor("#334155"))
            }
            btn.setTextColor(Color.parseColor(if (sel) "#FFFFFF" else "#94A3B8"))
        }
        loadInAppChatsList()
    }

    private fun setRoomMediaFilter(mFilter: String) {
        activeRoomMediaFilter = mFilter
        val pairs = listOf(
            Pair("all", roomFilterAllBtn),
            Pair("video", roomFilterVidBtn),
            Pair("file", roomFilterFileBtn),
            Pair("photo", roomFilterPhotoBtn)
        )
        for ((key, btn) in pairs) {
            val sel = (key == mFilter)
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (sel) "#2563EB" else "#0B1220"))
                cornerRadius = 16f
                if (!sel) setStroke(2, Color.parseColor("#334155"))
            }
            btn.setTextColor(Color.parseColor(if (sel) "#FFFFFF" else "#94A3B8"))
        }
        if (activeOpenChatId.isNotBlank()) {
            openChatRoom(activeOpenChatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
        }
    }

    private fun renderDialogsArray(arr: JSONArray, isCachedSnapshot: Boolean) {
        chatDialogsContainer.removeAllViews()
        cachedDialogsList = arr
        val tag = if (isCachedSnapshot) "⚡ Instant Cache • Syncing live..." else "✅ All Joined + Archived Synced"
        chatCountLabel.text = "${arr.length()} Chats/Channels ($tag)"

        if (arr.length() == 0) {
            chatDialogsContainer.addView(TextView(this).apply {
                text = if (isCachedSnapshot) {
                    "⏳ Syncing all joined channels & groups from Telegram..."
                } else {
                    "No chats found. Try searching by name, @username, or pasting t.me link."
                }
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 13f
                setPadding(12, 20, 12, 20)
            })
            return
        }

        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val cid = item.getString("id")
            val ctitle = item.optString("title", cid)
            val ctype = item.optString("type", "group")
            val isForum = item.optBoolean("is_forum", false)
            val isArch = item.optBoolean("archived", false)
            val isPinned = item.optBoolean("pinned", false)
            val unread = item.optInt("unread", 0)
            val lastMsg = item.optString("last_msg", "")
            val lastTime = item.optString("last_time", "")
            val isRestr = item.optBoolean("restricted", false)

            val icon = when {
                isForum -> "🗂️"
                ctype == "channel" -> "📢"
                ctype == "group" -> "👥"
                else -> "👤"
            }
            val badges = buildString {
                if (isPinned) append(" 📌")
                if (isRestr) append(" 🔒")
                if (isArch) append(" [Archived]")
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardBg("#162032", if (isPinned) "#3B82F6" else "#26354D")
                setPadding(24, 18, 20, 18)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 12)
                layoutParams = lp
                setOnClickListener {
                    activeTopicId = 0
                    activeRoomMediaFilter = "all"
                    chatRoomSearchInput.setText("")
                    setRoomMediaFilter("all")
                }
            }
            // Fix click listener so tapping card opens the chat room cleanly
            card.setOnClickListener {
                activeTopicId = 0
                activeRoomMediaFilter = "all"
                chatRoomSearchInput.setText("")
                val pairs = listOf(
                    Pair("all", roomFilterAllBtn),
                    Pair("video", roomFilterVidBtn),
                    Pair("file", roomFilterFileBtn),
                    Pair("photo", roomFilterPhotoBtn)
                )
                for ((key, btn) in pairs) {
                    val sel = (key == "all")
                    btn.background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (sel) "#2563EB" else "#0B1220"))
                        cornerRadius = 16f
                        if (!sel) setStroke(2, Color.parseColor("#334155"))
                    }
                    btn.setTextColor(Color.parseColor(if (sel) "#FFFFFF" else "#94A3B8"))
                }
                openChatRoom(cid, ctitle, loadOlder = false, topicId = 0)
            }

            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(TextView(this).apply {
                text = "$icon $ctitle$badges"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            })
            if (lastMsg.isNotBlank()) {
                leftCol.addView(TextView(this).apply {
                    text = lastMsg
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 12f
                    maxLines = 1
                    setPadding(0, 4, 0, 0)
                })
            }
            card.addView(leftCol)

            val rightCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            }
            if (lastTime.isNotBlank()) {
                rightCol.addView(TextView(this).apply {
                    text = lastTime
                    setTextColor(Color.parseColor("#64748B"))
                    textSize = 11f
                })
            }
            if (unread > 0) {
                rightCol.addView(TextView(this).apply {
                    text = unread.toString()
                    setTextColor(Color.WHITE)
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    background = pillBg("#2563EB")
                    setPadding(14, 4, 14, 4)
                    val ulp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    ulp.setMargins(0, 4, 0, 0)
                    layoutParams = ulp
                })
            }
            card.addView(rightCol)
            chatDialogsContainer.addView(card)
        }
    }

    private fun loadInAppChatsList(instantFirst: Boolean = true) {
        val q = chatSearchInput.text.toString().trim()
        val f = selectedChatFilter
        val acc = selectedChatAccId

        executor.execute {
            if (instantFirst) {
                val cachedRes = safeJson(pyCall("ui_chat_get_dialogs", acc, f, q, "true"))
                val cArr = cachedRes.optJSONArray("chats") ?: JSONArray()
                val cp = cachedRes.optInt("stream_port", 0)
                if (cp > 0) localStreamPort = cp
                if (cArr.length() > 0) {
                    uiHandler.post { renderDialogsArray(cArr, isCachedSnapshot = true) }
                } else {
                    uiHandler.post {
                        chatDialogsContainer.removeAllViews()
                        chatDialogsContainer.addView(TextView(this).apply {
                            text = "⏳ Loading ALL joined channels, groups & archived chats..."
                            setTextColor(Color.parseColor("#38BDF8"))
                            textSize = 13f
                            setPadding(12, 24, 12, 24)
                        })
                    }
                }
            } else {
                uiHandler.post {
                    chatDialogsContainer.removeAllViews()
                    chatDialogsContainer.addView(TextView(this).apply {
                        text = "⏳ Refreshing channels & groups..."
                        setTextColor(Color.parseColor("#38BDF8"))
                        textSize = 13f
                        setPadding(12, 24, 12, 24)
                    })
                }
            }

            val res = safeJson(pyCall("ui_chat_get_dialogs", acc, f, q, "false"))
            uiHandler.post {
                if (!res.optBoolean("ok")) {
                    if (cachedDialogsList.length() == 0) {
                        chatDialogsContainer.removeAllViews()
                        chatDialogsContainer.addView(TextView(this).apply {
                            text = res.optString("msg", "Could not load chats")
                            setTextColor(Color.parseColor("#FCA5A5"))
                            textSize = 13f
                            setPadding(12, 20, 12, 20)
                        })
                    }
                    return@post
                }
                val resolvedAcc = res.optString("acc_id", "")
                if (resolvedAcc.isNotBlank()) selectedChatAccId = resolvedAcc
                val p = res.optInt("stream_port", 0)
                if (p > 0) localStreamPort = p

                val arr = res.optJSONArray("chats") ?: JSONArray()
                renderDialogsArray(arr, isCachedSnapshot = false)
            }
        }
    }

    private fun openChatRoom(chatId: String, chatTitle: String, loadOlder: Boolean, topicId: Int = 0) {
        activeOpenChatId = chatId
        activeOpenChatTitle = chatTitle
        activeTopicId = topicId
        chatRoomTitleView.text = chatTitle
        chatListSection.visibility = View.GONE
        chatRoomSection.visibility = View.VISIBLE

        val offsetArg = if (loadOlder) oldestLoadedMsgId else 0
        if (!loadOlder) {
            oldestLoadedMsgId = 0
            chatMessagesContainer.removeAllViews()
            chatMessagesContainer.addView(TextView(this).apply {
                text = "⏳ Loading messages, topics & media..."
                setTextColor(Color.parseColor("#38BDF8"))
                textSize = 13f
                setPadding(12, 24, 12, 24)
            })
        } else {
            toast("Loading older messages...")
        }

        val acc = selectedChatAccId
        executor.execute {
            val mFilter = activeRoomMediaFilter
        val roomQ = chatRoomSearchInput.text.toString().trim()
        val res = safeJson(pyCall("ui_chat_get_messages", acc, chatId, offsetArg, topicId, mFilter, roomQ, 45))
            uiHandler.post {
                if (!loadOlder) {
                    chatMessagesContainer.removeAllViews()
                }
                if (!res.optBoolean("ok")) {
                    toast(res.optString("msg", "Error loading messages"))
                    return@post
                }
                val p = res.optInt("stream_port", 0)
                if (p > 0) localStreamPort = p

                val subInfo = res.optString("sub_info", "")
                chatRoomSubView.text = subInfo
                chatRoomSubView.visibility = if (subInfo.isNotBlank()) View.VISIBLE else View.GONE

                val isLeft = res.optBoolean("is_left", false)
                chatJoinBtn.visibility = if (isLeft) View.VISIBLE else View.GONE

                val pinTxt = res.optString("pinned_preview", "")
                chatPinnedBanner.text = pinTxt
                chatPinnedBanner.visibility = if (pinTxt.isNotBlank()) View.VISIBLE else View.GONE

                // Render Forum Topics bar if group has Topics
                activeChatIsForum = res.optBoolean("is_forum", false)
                val topicsArr = res.optJSONArray("topics") ?: JSONArray()
                if (activeChatIsForum && topicsArr.length() > 0) {
                    chatTopicsScroll.visibility = View.VISIBLE
                    chatTopicsRow.removeAllViews()

                    fun addTopicPill(tid: Int, tname: String) {
                        val isSel = (tid == activeTopicId)
                        val btn = Button(this).apply {
                            text = tname
                            setTextColor(Color.WHITE)
                            textSize = 11f
                            isAllCaps = false
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor(if (isSel) "#7C3AED" else "#0B1220"))
                                cornerRadius = 999f
                                if (!isSel) setStroke(2, Color.parseColor("#334155"))
                            }
                            setPadding(20, 8, 20, 8)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { setMargins(0, 0, 8, 0) }
                            setOnClickListener {
                                openChatRoom(chatId, chatTitle, loadOlder = false, topicId = tid)
                            }
                        }
                        chatTopicsRow.addView(btn)
                    }

                    addTopicPill(0, "🌐 All Topics")
                    for (tIdx in 0 until topicsArr.length()) {
                        val tObj = topicsArr.getJSONObject(tIdx)
                        addTopicPill(tObj.getInt("id"), "📌 " + tObj.optString("title", "Topic"))
                    }
                } else {
                    chatTopicsScroll.visibility = View.GONE
                }

                val msgs = res.optJSONArray("messages") ?: JSONArray()
                if (msgs.length() == 0) {
                    if (!loadOlder) {
                        chatMessagesContainer.addView(TextView(this).apply {
                            text = "No messages in this view."
                            setTextColor(Color.parseColor("#94A3B8"))
                            setPadding(12, 20, 12, 20)
                        })
                    } else {
                        toast("No older messages")
                    }
                    return@post
                }

                val firstId = msgs.getJSONObject(0).optInt("id", 0)
                if (firstId > 0 && (oldestLoadedMsgId == 0 || firstId < oldestLoadedMsgId)) {
                    oldestLoadedMsgId = firstId
                }

                for (i in 0 until msgs.length()) {
                    val m = msgs.getJSONObject(i)
                    val mid = m.getInt("id")
                    val isOut = m.optBoolean("out", false)
                    val sender = m.optString("sender", "")
                    val fwdFrom = m.optString("fwd_from", "")
                    val replyPrev = m.optString("reply_preview", "")
                    val mtime = m.optString("time", "")
                    val mtext = m.optString("text", "")
                    val mtype = m.optString("media_type", "")
                    val fname = m.optString("file_name", "")
                    val szMb = m.optDouble("size_mb", 0.0)
                    val dur = m.optString("duration", "")
                    val hasThumb = m.optBoolean("has_thumb", false)
                    val msgLink = m.optString("msg_link", "")
                    val views = m.optInt("views", 0)

                    val bubble = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = cardBg(
                            if (isOut) "#1E3A5F" else "#162032",
                            if (isOut) "#38BDF8" else "#26354D"
                        )
                        setPadding(22, 16, 22, 16)
                        val lp = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        lp.setMargins(if (isOut) 32 else 0, 0, if (isOut) 0 else 32, 12)
                        layoutParams = lp
                    }

                    val viewsStr = if (views > 0) "  •  👁️ $views" else ""
                    bubble.addView(TextView(this).apply {
                        text = "$sender  •  $mtime$viewsStr  (#$mid)"
                        setTextColor(Color.parseColor("#93C5FD"))
                        textSize = 11f
                        typeface = Typeface.DEFAULT_BOLD
                    })

                    if (fwdFrom.isNotBlank()) {
                        bubble.addView(TextView(this).apply {
                            text = "↪️ Forwarded from $fwdFrom"
                            setTextColor(Color.parseColor("#A7F3D0"))
                            textSize = 11f
                            setPadding(0, 2, 0, 2)
                        })
                    }

                    if (replyPrev.isNotBlank()) {
                        bubble.addView(TextView(this).apply {
                            text = "┃ $replyPrev"
                            setTextColor(Color.parseColor("#CBD5E1"))
                            textSize = 11f
                            background = cardBg("#0B1220", "#38BDF8")
                            setPadding(14, 8, 14, 8)
                            val rlp = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            )
                            rlp.setMargins(0, 6, 0, 4)
                            layoutParams = rlp
                        })
                    }

                    // Inline Thumbnail / Photo Preview
                    if (hasThumb && localStreamPort > 0) {
                        val thumbImg = ImageView(this).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            background = cardBg("#0B1220", "#334155")
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                360
                            ).apply { setMargins(0, 8, 0, 6) }
                            setOnClickListener {
                                if (mtype == "video") {
                                    openInAppVideoPlayer(acc, chatId, mid, fname)
                                } else {
                                    openFullScreenPhotoViewer(acc, chatId, mid, fname)
                                }
                            }
                        }
                        bubble.addView(thumbImg)
                        val tUrl = "http://127.0.0.1:$localStreamPort/thumb?acc_id=${Uri.encode(acc)}&chat_id=${Uri.encode(chatId)}&msg_id=$mid"
                        executor.execute {
                            try {
                                val bmp = URL(tUrl).openStream().use { BitmapFactory.decodeStream(it) }
                                if (bmp != null) {
                                    uiHandler.post { thumbImg.setImageBitmap(bmp) }
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }

                    if (mtype.isNotBlank()) {
                        val badgeIcon = when (mtype) {
                            "video" -> "🎬"
                            "file" -> "📄"
                            else -> "🖼️"
                        }
                        val metaParts = mutableListOf<String>()
                        if (szMb > 0) metaParts.add("${szMb} MB")
                        if (dur.isNotBlank()) metaParts.add(dur)
                        val metaStr = if (metaParts.isNotEmpty()) " (${metaParts.joinToString(" • ")})" else ""

                        bubble.addView(TextView(this).apply {
                            text = "$badgeIcon $fname$metaStr"
                            setTextColor(Color.parseColor("#34D399"))
                            textSize = 13f
                            typeface = Typeface.DEFAULT_BOLD
                            setPadding(0, 4, 0, 4)
                        })
                    }

                    if (mtext.isNotBlank()) {
                        bubble.addView(TextView(this).apply {
                            text = mtext
                            setTextColor(Color.WHITE)
                            textSize = 13f
                            setPadding(0, 4, 0, 6)
                        })
                    }

                    val btnBar = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, 4, 0, 0)
                    }

                    if (mtype == "video") {
                        btnBar.addView(makeSmallBtn("▶️ Watch", "#2563EB", 1.1f, 6) {
                            openInAppVideoPlayer(acc, chatId, mid, fname)
                        }.apply { textSize = 11f; setPadding(8, 12, 8, 12) })
                    }

                    if (mtype.isNotBlank()) {
                        btnBar.addView(makeSmallBtn("⚡ Send TG", "#10B981", 1.15f, 6) {
                            promptChatMediaTransfer(acc, chatId, mid, fname, "telegram")
                        }.apply { textSize = 11f; setPadding(8, 12, 8, 12) })

                        btnBar.addView(makeSmallBtn("⬇️ Save", "#0284C7", 1f, 6) {
                            promptChatMediaTransfer(acc, chatId, mid, fname, "phone")
                        }.apply { textSize = 11f; setPadding(8, 12, 8, 12) })
                    }

                    btnBar.addView(makeSmallBtn("↩️ Reply", "#334155", 0.9f, 6) {
                        chatReplyToMsgId = mid
                        chatReplyLabel.text = "↩️ Replying to #$mid ($sender)"
                        chatReplyBar.visibility = View.VISIBLE
                        chatMsgInput.requestFocus()
                    }.apply { textSize = 11f; setPadding(8, 12, 8, 12) })

                    btnBar.addView(makeSmallBtn("⋮", "#1E293B", 0.55f, 0) {
                        showMessageContextMenu(acc, chatId, mid, isOut, mtext, msgLink)
                    }.apply { textSize = 12f; setPadding(6, 12, 6, 12) })

                    bubble.addView(btnBar)
                    if (loadOlder) {
                        chatMessagesContainer.addView(bubble, i)
                    } else {
                        chatMessagesContainer.addView(bubble)
                    }
                }
            }
        }
    }

    private fun showChatRoomOptionsDialog() {
        if (activeOpenChatId.isBlank()) return
        val opts = arrayOf(
            "🎯 Set as Clone Target Group",
            "🔇 Mute Notifications",
            "🔔 Unmute Notifications",
            "🚪 Leave Channel / Group"
        )
        AlertDialog.Builder(this)
            .setTitle(activeOpenChatTitle)
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> {
                        executor.execute {
                            val res = safeJson(pyCall("ui_set_dest_group", activeOpenChatId))
                            uiHandler.post {
                                toast(res.optString("msg", "Target set!"))
                                refreshUiState()
                            }
                        }
                    }
                    1 -> {
                        executor.execute {
                            val res = safeJson(pyCall("ui_chat_msg_action", selectedChatAccId, activeOpenChatId, 0, "mute", ""))
                            uiHandler.post { toast(res.optString("msg", "Muted")) }
                        }
                    }
                    2 -> {
                        executor.execute {
                            val res = safeJson(pyCall("ui_chat_msg_action", selectedChatAccId, activeOpenChatId, 0, "unmute", ""))
                            uiHandler.post { toast(res.optString("msg", "Unmuted")) }
                        }
                    }
                    3 -> {
                        executor.execute {
                            val res = safeJson(pyCall("ui_chat_msg_action", selectedChatAccId, activeOpenChatId, 0, "leave", ""))
                            uiHandler.post {
                                toast(res.optString("msg", "Left"))
                                activeOpenChatId = ""
                                chatRoomSection.visibility = View.GONE
                                chatListSection.visibility = View.VISIBLE
                                loadInAppChatsList()
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showMessageContextMenu(accId: String, chatId: String, msgId: Int, isOut: Boolean, text: String, msgLink: String) {
        val items = mutableListOf<String>()
        items.add("↪️ Forward to Another Chat/Group")
        if (text.isNotBlank()) items.add("📋 Copy Text / Caption")
        if (msgLink.isNotBlank()) items.add("🔗 Copy Message Link")
        items.add("📌 Pin Message")
        if (isOut && text.isNotBlank()) items.add("✏️ Edit Message")
        items.add("🗑️ Delete Message")

        val arr = items.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Message #$msgId")
            .setItems(arr) { _, idx ->
                val chosen = arr[idx]
                when {
                    chosen.startsWith("↪️") -> {
                        if (cachedDialogsList.length() == 0) {
                            toast("Open chats list once to load forward targets")
                            return@setItems
                        }
                        val titles = Array<CharSequence>(cachedDialogsList.length()) { k ->
                            cachedDialogsList.getJSONObject(k).optString("title", "Chat")
                        }
                        val cids = Array(cachedDialogsList.length()) { k ->
                            cachedDialogsList.getJSONObject(k).getString("id")
                        }
                        AlertDialog.Builder(this)
                            .setTitle("↪️ Forward To:")
                            .setItems(titles) { _, pickIdx ->
                                val destCid = cids[pickIdx]
                                executor.execute {
                                    val res = safeJson(pyCall("ui_chat_msg_action", accId, chatId, msgId, "forward", destCid))
                                    uiHandler.post { toast(res.optString("msg", "Forwarded")) }
                                }
                            }
                            .show()
                    }
                    chosen.startsWith("📋") -> {
                        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("TGMsgText", text))
                        toast("📋 Text copied!")
                    }
                    chosen.startsWith("🔗") -> {
                        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("TGMsgLink", msgLink))
                        toast("🔗 Link copied!")
                    }
                    chosen.startsWith("📌") -> {
                        executor.execute {
                            val res = safeJson(pyCall("ui_chat_msg_action", accId, chatId, msgId, "pin", ""))
                            uiHandler.post {
                                toast(res.optString("msg", "Pinned"))
                                openChatRoom(chatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                            }
                        }
                    }
                    chosen.startsWith("✏️") -> {
                        val editInp = makeInput("Edit message...").apply { setText(text) }
                        AlertDialog.Builder(this)
                            .setTitle("✏️ Edit Message")
                            .setView(editInp)
                            .setPositiveButton("Save") { _, _ ->
                                val nt = editInp.text.toString().trim()
                                executor.execute {
                                    val res = safeJson(pyCall("ui_chat_msg_action", accId, chatId, msgId, "edit", nt))
                                    uiHandler.post {
                                        toast(res.optString("msg", "Edited"))
                                        openChatRoom(chatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                                    }
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    chosen.startsWith("🗑️") -> {
                        executor.execute {
                            val res = safeJson(pyCall("ui_chat_msg_action", accId, chatId, msgId, "delete", ""))
                            uiHandler.post {
                                toast(res.optString("msg", "Deleted"))
                                openChatRoom(chatId, activeOpenChatTitle, loadOlder = false, topicId = activeTopicId)
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun handlePickedChatAttachment(uri: Uri) {
        if (activeOpenChatId.isBlank()) return
        toast("Preparing file...")
        val acc = selectedChatAccId
        val cid = activeOpenChatId
        val ctitle = activeOpenChatTitle
        val repId = if (chatReplyToMsgId > 0) chatReplyToMsgId else activeTopicId
        val cap = chatMsgInput.text.toString().trim()
        chatMsgInput.setText("")
        chatReplyToMsgId = 0
        chatReplyBar.visibility = View.GONE

        executor.execute {
            try {
                var displayName = "upload_${System.currentTimeMillis()}"
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && cursor.moveToFirst()) {
                        displayName = cursor.getString(nameIdx) ?: displayName
                    }
                }
                val outDir = File(cacheDir, "chat_uploads").apply { mkdirs() }
                val tmpFile = File(outDir, displayName)
                contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(tmpFile).use { out ->
                        inp.copyTo(out)
                    }
                }
                val res = safeJson(pyCall("ui_chat_send_file", acc, cid, tmpFile.absolutePath, cap, repId))
                uiHandler.post {
                    toast(res.optString("msg", "Uploaded!"))
                    if (res.optBoolean("ok") && activeOpenChatId == cid) {
                        openChatRoom(cid, ctitle, loadOlder = false, topicId = activeTopicId)
                    }
                }
            } catch (e: Exception) {
                uiHandler.post { toast("Attachment error: ${e.message}") }
            }
        }
    }

    private fun openFullScreenPhotoViewer(accId: String, chatId: String, msgId: Int, title: String) {
        if (localStreamPort <= 0) return
        val fullUrl = "http://127.0.0.1:$localStreamPort/thumb?acc_id=${Uri.encode(accId)}&chat_id=${Uri.encode(chatId)}&msg_id=$msgId&full=1"
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        AlertDialog.Builder(this)
            .setTitle("🖼️ $title")
            .setView(iv)
            .setPositiveButton("Close", null)
            .show()
        executor.execute {
            try {
                val bmp = URL(fullUrl).openStream().use { BitmapFactory.decodeStream(it) }
                if (bmp != null) {
                    uiHandler.post { iv.setImageBitmap(bmp) }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun promptChatMediaTransfer(accId: String, chatId: String, msgId: Int, defaultName: String, mode: String) {
        val nameInp = makeInput("Custom file name (Optional)").apply {
            setText(defaultName.substringBeforeLast("."))
        }
        val title = if (mode == "telegram") "⚡ Send to Target Group (RAM Pipe)" else "⬇️ Save to Phone (Download/TGClone)"
        val posLabel = if (mode == "telegram") "⚡ Stream Now" else "⬇️ Download Now"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Video/File ka naam edit kar sakte hain (0 storage use hoga RAM transfer me):")
            .setView(nameInp)
            .setPositiveButton(posLabel) { _, _ ->
                val cname = nameInp.text.toString().trim()
                executor.execute {
                    val res = safeJson(pyCall("ui_chat_transfer_msg", accId, chatId, msgId, mode, cname))
                    uiHandler.post {
                        toast(res.optString("msg", "Started"))
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openInAppVideoPlayer(accId: String, chatId: String, msgId: Int, title: String) {
        if (localStreamPort <= 0) {
            toast("⚠️ Local stream server starting, 2 sec baad try karein...")
            return
        }
        val streamUrl = "http://127.0.0.1:$localStreamPort/stream?acc_id=${Uri.encode(accId)}&chat_id=${Uri.encode(chatId)}&msg_id=$msgId"
        InAppVideoPlayerDialog.show(
            activity = this,
            streamUrl = streamUrl,
            title = title,
            onSendTg = { promptChatMediaTransfer(accId, chatId, msgId, title, "telegram") },
            onSavePhone = { promptChatMediaTransfer(accId, chatId, msgId, title, "phone") }
        )
    }

    private fun showRestoreBackupDialog() {
        val inp = makeInput("Paste Backup JSON here...")
        AlertDialog.Builder(this)
            .setTitle("📥 Restore Backup")
            .setView(inp)
            .setPositiveButton("Restore") { _, _ ->
                val raw = inp.text.toString()
                executor.execute {
                    val res = safeJson(pyCall("ui_import_backup", raw))
                    uiHandler.post {
                        toast(res.optString("msg", "Done"))
                        rulesLoadedOnce = false
                        refreshUiState()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
                    licenseBanner.text = "🟢 oT gram Active  •  💾 Storage: 0 MB (RAM Pipe)"

                    val srvPort = obj.optInt("stream_port", 0)
                    if (srvPort > 0) localStreamPort = srvPort
                    val pct = obj.optInt("progress_pct", 0)
                    val pdet = obj.optString("progress_detail", "")
                    liveProgressBar.progress = pct
                    if (pdet.isNotBlank()) {
                        liveProgressText.text = pdet
                    }

                    val crossLbl = obj.optString("cross_account_label", "")
                    botStatusView.text = if (crossLbl.isNotBlank()) crossLbl else obj.optString("bot_label", "⚡ Direct RAM Pipe")
                    destStatusView.text = if (crossLbl.isNotBlank()) {
                        "Target: " + obj.optString("dest_label", "Auto-Create New Channel") + "\n" + crossLbl
                    } else {
                        "Target: " + obj.optString("dest_label", "Auto-Create New Channel")
                    }
                    logsView.text = obj.optString("logs", "")
                    dupCountLabel.text = "Tracked Unique Media IDs: " + obj.optInt("seen_count", 0)

                    activationCard.visibility = if (!licensed) View.VISIBLE else View.GONE
                    loginCard.visibility = if (licensed && !loggedIn) View.VISIBLE else View.GONE
                    mainAppShell.visibility = if (licensed && loggedIn) View.VISIBLE else View.GONE

                    // Hydrate saved Caption Rules & Filters once on load
                    if (!rulesLoadedOnce) {
                        rulesLoadedOnce = true
                        safeModeCheck.isChecked = obj.optBoolean("safe_mode", true)
                        val cr = obj.optJSONObject("caption_rules")
                        if (cr != null) {
                            stripMentionsCheck.isChecked = cr.optBoolean("strip_mentions", false)
                            stripLinksCheck.isChecked = cr.optBoolean("strip_links", false)
                            findTextInput.setText(cr.optString("find_text", ""))
                            replaceTextInput.setText(cr.optString("replace_text", ""))
                            footerTextInput.setText(cr.optString("footer", ""))
                        }
                        val fl = obj.optJSONObject("filters")
                        if (fl != null) {
                            onlyVideosCheck.isChecked = fl.optBoolean("only_videos", false)
                            skipDuplicatesCheck.isChecked = fl.optBoolean("skip_duplicates", true)
                            val ms = fl.optDouble("min_size_mb", 0.0)
                            if (ms > 0) minSizeInput.setText(ms.toInt().toString())
                        }
                    }

                    // Render Bot Pool list
                    val botsArr = obj.optJSONArray("bot_usernames") ?: JSONArray()
                    val bSig = botsArr.toString()
                    if (bSig != lastBotsSig) {
                        lastBotsSig = bSig
                        botPoolContainer.removeAllViews()
                        for (i in 0 until botsArr.length()) {
                            val uname = botsArr.getString(i)
                            val row = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                background = cardBg("#0B1220", "#1E3A5F")
                                setPadding(22, 12, 16, 12)
                                val lp = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                )
                                lp.setMargins(0, 4, 0, 6)
                                layoutParams = lp
                            }
                            row.addView(TextView(this).apply {
                                text = "🤖 @$uname (Active in Pool)"
                                setTextColor(Color.parseColor("#A7F3D0"))
                                textSize = 13f
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            })
                            val rmBtn = Button(this).apply {
                                text = "✖️"
                                setTextColor(Color.WHITE)
                                textSize = 12f
                                background = pillBg("#DC2626")
                                setPadding(18, 6, 18, 6)
                                setOnClickListener {
                                    executor.execute {
                                        val res = safeJson(pyCall("ui_remove_bot_token", uname))
                                        uiHandler.post {
                                            toast(res.optString("msg", "Removed"))
                                            refreshUiState()
                                        }
                                    }
                                }
                            }
                            row.addView(rmBtn)
                            botPoolContainer.addView(row)
                        }
                    }

                    // Render Saved Multi-Accounts list & Chats Tab Account Switcher
                    val accsArr = obj.optJSONArray("accounts") ?: JSONArray()
                    val chatAccSig = "${accsArr}|$selectedChatAccId"
                    if (chatAccSig != lastChatAccSig) {
                        lastChatAccSig = chatAccSig
                        chatAccSwitcherRow.removeAllViews()
                        if (accsArr.length() == 0) {
                            chatAccSwitcherRow.addView(TextView(this).apply {
                                text = "No Telegram account logged in"
                                setTextColor(Color.parseColor("#94A3B8"))
                                textSize = 12f
                            })
                        } else {
                            if (selectedChatAccId.isBlank()) {
                                selectedChatAccId = accsArr.getJSONObject(0).getString("id")
                            }
                            for (i in 0 until accsArr.length()) {
                                val a = accsArr.getJSONObject(i)
                                val aid = a.getString("id")
                                val aname = a.optString("name", aid)
                                val aphone = a.optString("phone", "")
                                val isSel = (aid == selectedChatAccId)

                                val pillBtn = Button(this).apply {
                                    text = if (accsArr.length() == 1) {
                                        "🟢 $aname ($aphone)"
                                    } else {
                                        (if (isSel) "🟢 " else "⚪ ") + aname
                                    }
                                    setTextColor(Color.WHITE)
                                    textSize = 12f
                                    typeface = Typeface.DEFAULT_BOLD
                                    isAllCaps = false
                                    background = GradientDrawable().apply {
                                        setColor(Color.parseColor(if (isSel) "#059669" else "#0B1220"))
                                        cornerRadius = 999f
                                        if (!isSel) setStroke(2, Color.parseColor("#334155"))
                                    }
                                    setPadding(24, 10, 24, 10)
                                    val lp = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.WRAP_CONTENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    )
                                    lp.setMargins(0, 0, 10, 0)
                                    layoutParams = lp
                                    setOnClickListener {
                                        if (selectedChatAccId != aid) {
                                            selectedChatAccId = aid
                                            lastChatAccSig = ""
                                            activeOpenChatId = ""
                                            chatRoomSection.visibility = View.GONE
                                            chatListSection.visibility = View.VISIBLE
                                            loadInAppChatsList()
                                        }
                                    }
                                }
                                chatAccSwitcherRow.addView(pillBtn)
                            }
                        }
                    }

                    val aSig = accsArr.toString()
                    if (aSig != lastAccountsSig) {
                        lastAccountsSig = aSig
                        accountsContainer.removeAllViews()
                        if (accsArr.length() == 0) {
                            accountsContainer.addView(TextView(this).apply {
                                text = "No saved accounts."
                                setTextColor(Color.parseColor("#94A3B8"))
                            })
                        } else {
                            for (i in 0 until accsArr.length()) {
                                val a = accsArr.getJSONObject(i)
                                val aid = a.getString("id")
                                val aname = a.optString("name", aid)
                                val aphone = a.optString("phone", "")
                                val isAct = a.optBoolean("active", false)
                                val isUp = a.optBoolean("is_uploader", false)

                                val bgCol = when {
                                    isAct -> "#064E3B"
                                    isUp -> "#1E1B4B"
                                    else -> "#0B1220"
                                }
                                val strokeCol = when {
                                    isAct -> "#10B981"
                                    isUp -> "#8B5CF6"
                                    else -> "#26354D"
                                }
                                val roleTag = when {
                                    isAct -> "📥 READER (Source Group)"
                                    isUp -> "📤 LINKED UPLOADER (Target Group)"
                                    else -> "⚪ Saved Account"
                                }

                                val row = LinearLayout(this).apply {
                                    orientation = LinearLayout.VERTICAL
                                    background = cardBg(bgCol, strokeCol)
                                    setPadding(22, 16, 18, 16)
                                    val lp = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    )
                                    lp.setMargins(0, 6, 0, 8)
                                    layoutParams = lp
                                }
                                row.addView(TextView(this).apply {
                                    text = "$roleTag\n👤 $aname ($aphone)"
                                    setTextColor(Color.WHITE)
                                    textSize = 13f
                                    setPadding(0, 0, 0, 8)
                                })

                                val btnRow = LinearLayout(this).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                }
                                if (!isAct) {
                                    if (isUp) {
                                        btnRow.addView(makeSmallBtn("❌ Unlink Uploader", "#DC2626", 1.2f, 8) {
                                            executor.execute {
                                                val res = safeJson(pyCall("ui_clear_upload_account"))
                                                uiHandler.post {
                                                    toast(res.optString("msg", "Unlinked"))
                                                    refreshUiState()
                                                }
                                            }
                                        })
                                    } else {
                                        btnRow.addView(makeSmallBtn("🔗 Link Uploader", "#7C3AED", 1.2f, 8) {
                                            toast("Linking as Target Uploader...")
                                            executor.execute {
                                                val res = safeJson(pyCall("ui_set_upload_account", aid))
                                                uiHandler.post {
                                                    toast(res.optString("msg", "Linked"))
                                                    refreshUiState()
                                                }
                                            }
                                        })
                                    }
                                    btnRow.addView(makeSmallBtn("📥 Make Reader", "#2563EB", 1.1f, 8) {
                                        toast("Switching Reader account...")
                                        executor.execute {
                                            val res = safeJson(pyCall("ui_switch_account", aid))
                                            uiHandler.post {
                                                toast(res.optString("msg", "Switched"))
                                                refreshUiState()
                                            }
                                        }
                                    })
                                } else {
                                    btnRow.addView(TextView(this).apply {
                                        text = "✅ Reads Private Group Chunks"
                                        setTextColor(Color.parseColor("#A7F3D0"))
                                        textSize = 12f
                                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                                    })
                                }
                                btnRow.addView(Button(this).apply {
                                    text = "🗑️"
                                    setTextColor(Color.WHITE)
                                    textSize = 12f
                                    background = pillBg("#475569")
                                    setPadding(16, 10, 16, 10)
                                    setOnClickListener {
                                        executor.execute {
                                            val res = safeJson(pyCall("ui_remove_account", aid))
                                            uiHandler.post {
                                                toast(res.optString("msg", "Removed"))
                                                refreshUiState()
                                            }
                                        }
                                    }
                                })
                                row.addView(btnRow)
                                accountsContainer.addView(row)
                            }
                        }
                    }

                    // Render Active Monitors
                    val mons = obj.optJSONArray("monitors")
                    val mSig = mons?.toString() ?: ""
                    if (mSig != lastMonitorsSig) {
                        lastMonitorsSig = mSig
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
                                    background = cardBg("#0B1220", "#26354D")
                                    setPadding(22, 18, 22, 18)
                                    val lp = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    )
                                    lp.setMargins(0, 6, 0, 8)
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
