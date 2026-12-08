package com.tgclone.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var activationCard: LinearLayout
    private lateinit var loginCard: LinearLayout
    private lateinit var dashboardCard: LinearLayout
    private lateinit var statusBanner: TextView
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

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshUiState()
            uiHandler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureEngineInitialized()
        requestRequiredPermissions()
        start24x7Service()
        buildUi()
        uiHandler.post(pollRunnable)
    }

    private fun ensureEngineInitialized() {
        try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(this))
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
                dbPath,
                tempDir,
                pubDir
            )
        } catch (_: Exception) {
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
        } catch (_: Exception) {
        }
    }

    private fun requestRequiredPermissions() {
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
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
            }
        }
    }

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
            setPadding(0, 0, 0, 20)
        }
        val appTitle = TextView(this).apply {
            text = "⚡ TG Clone 24/7"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val adminBtn = Button(this).apply {
            text = "🔑 Admin"
            setTextColor(Color.WHITE)
            background = cardBg("#334155")
            setPadding(24, 12, 24, 12)
            setOnClickListener { showAdminKeyGenDialog() }
        }
        headerRow.addView(appTitle)
        headerRow.addView(adminBtn)
        root.addView(headerRow)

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
        activationCard.addView(makeTitle("🔒 Activate App"))
        val keyInput = makeInput("Enter Admin Access Key (TG24-...)")
        activationCard.addView(keyInput)
        activationCard.addView(makeBtn("✅ Activate Key", "#10B981") {
            val k = keyInput.text.toString()
            executor.execute {
                val res = safeJson(pyCall("verify_and_activate_key", k))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
                    refreshUiState()
                }
            }
        })
        root.addView(activationCard)

        // 2. LOGIN CARD
        loginCard = makeCard().apply { visibility = View.GONE }
        loginCard.addView(makeTitle("📱 Login Telegram Account"))
        val phoneInput = makeInput("+919876543210")
        val otpInput = makeInput("Enter OTP (e.g. 12345)").apply { visibility = View.GONE }
        val twoFaInput = makeInput("Enter 2FA Password", true).apply { visibility = View.GONE }

        lateinit var verifyOtpBtn: Button
        lateinit var verify2faBtn: Button

        val sendOtpBtn = makeBtn("📩 Send OTP", "#2563EB") {
            toast("Sending OTP...")
            executor.execute {
                val res = safeJson(pyCall("ui_send_code", phoneInput.text.toString()))
                uiHandler.post {
                    toast(res.optString("msg", "Done"))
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

        loginCard.addView(phoneInput)
        loginCard.addView(sendOtpBtn)
        loginCard.addView(otpInput)
        loginCard.addView(verifyOtpBtn)
        loginCard.addView(twoFaInput)
        loginCard.addView(verify2faBtn)
        root.addView(loginCard)

        // 3. DASHBOARD CARD
        dashboardCard = makeCard().apply { visibility = View.GONE }

        // --- HYBRID BOT & SAFE MODE ---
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

        // --- TARGET GROUP SELECTOR ---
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

        // --- SOURCE LINK, GROUP MODE & CLONE RANGE ---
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

        // Clone Range Selector (All / Link ke Neeche / Link ke Upar)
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

        // Single Video Buttons (Ek-Ek Video)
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

    private fun showAdminKeyGenDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val secretInput = makeInput("Enter Admin Secret Password", true)
        val daysInput = makeInput("Validity Days (0 = Lifetime, 30 = 30 Days)").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("30")
        }
        box.addView(secretInput)
        box.addView(daysInput)

        AlertDialog.Builder(this)
            .setTitle("🔑 Admin Offline Key Generator")
            .setView(box)
            .setPositiveButton("Generate & Copy") { _, _ ->
                val sec = secretInput.text.toString()
                val days = daysInput.text.toString().toIntOrNull() ?: 30
                executor.execute {
                    try {
                        ensureEngineInitialized()
                        val mod = Python.getInstance().getModule("engine")
                        val ok = mod.callAttr("verify_admin_secret", sec)?.toBoolean() ?: false
                        uiHandler.post {
                            if (!ok) {
                                toast("❌ Wrong Admin Secret!")
                            } else {
                                executor.execute {
                                    try {
                                        val newKey = mod.callAttr("generate_access_key", days)?.toString() ?: ""
                                        uiHandler.post {
                                            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cb.setPrimaryClip(ClipData.newPlainText("AccessKey", newKey))
                                            AlertDialog.Builder(this)
                                                .setTitle("✅ Key Copied to Clipboard!")
                                                .setMessage(newKey)
                                                .setPositiveButton("OK", null)
                                                .show()
                                        }
                                    } catch (e: Exception) {
                                        uiHandler.post { toast("Error: ${e.message}") }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        uiHandler.post { toast("Error: ${e.message}") }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
            } catch (_: Exception) {
            }
        }
    }

    private fun pyCall(func: String, vararg args: Any): String {
        return try {
            ensureEngineInitialized()
            val mod = Python.getInstance().getModule("engine")
            val res = mod.callAttr(func, *args)
            res?.toString() ?: """{"ok":true,"msg":"Done"}"""
        } catch (e: Exception) {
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
