package com.tgclone.app

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var vm: AppViewModel
    private lateinit var vault: SecureVault
    private lateinit var updateMgr: UpdateManager
    private lateinit var pal: AppPalette

    private lateinit var rootLayout: LinearLayout
    private lateinit var headerStatusChip: TextView
    private lateinit var expiryReminderBanner: TextView
    private lateinit var contentScroll: ScrollView
    private lateinit var contentHost: FrameLayout
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var onboardingView: OnboardingView
    private lateinit var cloneScreen: CloneScreen
    private lateinit var chatsScreen: ChatsScreen
    private lateinit var accountsScreen: AccountsScreen
    private lateinit var botsScreen: BotsScreen
    private lateinit var moreScreen: MoreSettingsScreen

    private var cachedViews = mutableMapOf<Int, View>()
    private var appUnlockedByPin = false

    companion object {
        private const val REQ_OVERLAY = 203
        private const val REQ_PICK_FILE = 204
    }

    override fun attachBaseContext(newBase: Context) {
        val v = SecureVault(newBase)
        val lang = v.getString("app_lang", "en")
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val config = Configuration(newBase.resources.configuration)
        config.setLocale(locale)
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        vault = SecureVault(this)
        applySavedThemeMode()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        vm = ViewModelProvider(this)[AppViewModel::class.java]
        updateMgr = UpdateManager(this, lifecycleScope, vault)
        pal = ThemeSystem.palette(this, vault.getString("app_theme", "system"))

        setupBackGestureHandler()
        checkPinOrBiometricLock {
            buildMainShell()
            observeStateFlow()
            handleIncomingIntent(intent)
            updateMgr.checkForUpdate(manual = false) { meta, _ ->
                if (meta != null) {
                    updateMgr.promptAndDownload(meta) { msg ->
                        ThemeSystem.showSnack(rootLayout, msg)
                    }
                }
            }
        }
    }

    private fun applySavedThemeMode() {
        when (vault.getString("app_theme", "system")) {
            "dark" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
            "light" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            else -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
    }

    private fun checkPinOrBiometricLock(onUnlocked: () -> Unit) {
        val savedPin = vault.getString("app_pin_code", "")
        if (savedPin.isBlank() || appUnlockedByPin) {
            appUnlockedByPin = true
            onUnlocked()
            return
        }

        val bm = BiometricManager.from(this)
        if (bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS) {
            val prompt = BiometricPrompt(
                this,
                ContextCompat.getMainExecutor(this),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        appUnlockedByPin = true
                        onUnlocked()
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        showPinDialog(savedPin, onUnlocked)
                    }
                }
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock oT gram")
                .setSubtitle("Authenticate to access your chats & sessions")
                .setNegativeButtonText("Use PIN")
                .build()
            prompt.authenticate(info)
        } else {
            showPinDialog(savedPin, onUnlocked)
        }
    }

    private fun showPinDialog(expectedPin: String, onUnlocked: () -> Unit) {
        val pinInp = ThemeSystem.inputField(
            this,
            pal,
            "Enter App PIN",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        )
        AlertDialog.Builder(this)
            .setTitle("oT gram Locked")
            .setView(pinInp)
            .setCancelable(false)
            .setPositiveButton("Unlock") { _, _ ->
                if (pinInp.text.toString().trim() == expectedPin) {
                    appUnlockedByPin = true
                    onUnlocked()
                } else {
                    Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show()
                    showPinDialog(expectedPin, onUnlocked)
                }
            }
            .show()
    }

    private fun buildMainShell() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
        }

        // Edge-to-Edge WindowInsets handling (P2 3.2)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
            insets
        }

        // Compact Top Header Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ThemeSystem.roundedBg(pal.surface, 0, pal.stroke, this@MainActivity)
            elevation = ThemeSystem.dp(this@MainActivity, 3).toFloat()
            val p = ThemeSystem.dp(this@MainActivity, 16)
            setPadding(p, ThemeSystem.dp(this@MainActivity, 10), p, ThemeSystem.dp(this@MainActivity, 10))
        }
        val logoIv = ImageView(this).apply {
            contentDescription = "oT gram app logo"
            try {
                setImageDrawable(packageManager.getApplicationIcon(packageName))
            } catch (_: Throwable) {
                setImageResource(android.R.drawable.sym_def_app_icon)
            }
            layoutParams = LinearLayout.LayoutParams(ThemeSystem.dp(this@MainActivity, 42), ThemeSystem.dp(this@MainActivity, 42)).apply {
                setMargins(0, 0, ThemeSystem.dp(this@MainActivity, 10), 0)
            }
        }
        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        brandCol.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
        })
        headerStatusChip = TextView(this).apply {
            text = "●  Connecting..."
            setTextColor(pal.accent)
            setPadding(ThemeSystem.dp(this@MainActivity, 9), ThemeSystem.dp(this@MainActivity, 5), ThemeSystem.dp(this@MainActivity, 9), ThemeSystem.dp(this@MainActivity, 5))
            background = ThemeSystem.roundedBg(pal.surfaceElevated, 20, pal.stroke, this@MainActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        brandCol.addView(headerStatusChip)
        topBar.addView(logoIv)
        topBar.addView(brandCol)
        rootLayout.addView(topBar)

        // 3-Day Expiry Reminder Banner (P2 4.3)
        expiryReminderBanner = TextView(this).apply {
            text = "Your license expires in less than 3 days — tap Renew in More tab."
            setTextColor(Color.WHITE)
            setBackgroundColor(pal.warning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            val p = ThemeSystem.dp(this@MainActivity, 10)
            setPadding(p, p, p, p)
            visibility = View.GONE
        }
        rootLayout.addView(expiryReminderBanner)

        // Initialize Modular Screens
        onboardingView = OnboardingView(this, pal, lifecycleScope, vm, vault) {
            cachedViews.clear()
            switchBottomTab(vm.activeTabIndex)
        }
        cloneScreen = CloneScreen(this, pal, lifecycleScope, vm, vault)
        chatsScreen = ChatsScreen(this, pal, lifecycleScope, vm) {
            val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            startActivityForResult(Intent.createChooser(pick, "Select File"), REQ_PICK_FILE)
        }
        accountsScreen = AccountsScreen(this, pal, lifecycleScope, vm)
        botsScreen = BotsScreen(this, pal, lifecycleScope, vm)
        moreScreen = MoreSettingsScreen(
            this,
            pal,
            lifecycleScope,
            vm,
            vault,
            onToggleOverlay = { enabled -> handleOverlayToggle(enabled) },
            onThemeOrLangChanged = { recreate() },
            onCheckUpdateNow = {
                updateMgr.checkForUpdate(manual = true) { meta, msg ->
                    if (meta != null) {
                        updateMgr.promptAndDownload(meta) { err -> ThemeSystem.showSnack(rootLayout, err) }
                    } else if (!msg.isNullOrBlank()) {
                        ThemeSystem.showSnack(rootLayout, msg)
                    }
                }
            }
        )

        contentScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentHost = FrameLayout(this).apply {
            val pad = ThemeSystem.dp(this@MainActivity, 16)
            setPadding(pad, pad, pad, pad)
        }
        contentScroll.addView(contentHost)
        contentScroll.isFillViewport = true
        rootLayout.addView(contentScroll)

        // Bottom Navigation Bar (5 Tabs: Clone | Chats | Accounts | Bots | More)
        bottomNav = BottomNavigationView(this).apply {
            setBackgroundColor(pal.surface)
            elevation = ThemeSystem.dp(this@MainActivity, 8).toFloat()
            labelVisibilityMode = BottomNavigationView.LABEL_VISIBILITY_LABELED
            itemRippleColor = android.content.res.ColorStateList.valueOf(pal.primary and 0x22FFFFFF)
            itemIconTintList = android.content.res.ColorStateList.valueOf(pal.textSecondary)
            itemTextColor = android.content.res.ColorStateList.valueOf(pal.textSecondary)
            menu.add(Menu.NONE, 0, 0, getString(R.string.tab_clone)).setIcon(R.drawable.ic_clone)
            menu.add(Menu.NONE, 1, 1, getString(R.string.tab_chats)).setIcon(R.drawable.ic_chats)
            menu.add(Menu.NONE, 2, 2, getString(R.string.tab_accounts)).setIcon(R.drawable.ic_accounts)
            menu.add(Menu.NONE, 3, 3, getString(R.string.tab_bots)).setIcon(R.drawable.ic_bots)
            menu.add(Menu.NONE, 4, 4, getString(R.string.tab_more)).setIcon(R.drawable.ic_more)

            setOnItemSelectedListener { item ->
                switchBottomTab(item.itemId)
                true
            }
        }
        rootLayout.addView(bottomNav)

        setContentView(rootLayout)
        switchBottomTab(vm.activeTabIndex)
    }

    private fun switchBottomTab(index: Int) {
        vm.activeTabIndex = index
        contentHost.removeAllViews()

        val snap = vm.state.value
        val needsOnboarding = !vault.getBoolean("onboarding_done", false) || !snap.licensed || !snap.loggedIn
        if (needsOnboarding) {
            bottomNav.visibility = View.GONE
            val obView = cachedViews.getOrPut(-1) { onboardingView.build() }
            contentHost.addView(obView)
            return
        }

        bottomNav.visibility = View.VISIBLE
        val screenView = cachedViews.getOrPut(index) {
            when (index) {
                0 -> cloneScreen.build()
                1 -> chatsScreen.build()
                2 -> accountsScreen.build()
                3 -> botsScreen.build()
                else -> moreScreen.build()
            }
        }
        if (index == 1) {
            // Chats needs a full-height viewport so its RecyclerViews scroll like Telegram.
            contentHost.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            screenView.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        } else {
            contentHost.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            screenView.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        contentHost.addView(screenView)
        bindAllScreens(snap)
    }

    private fun observeStateFlow() {
        // P1 2.1: Lifecycle-aware state collection + 10s foreground fallback (zero background battery drain!)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.state.collect { snap ->
                        if (!snap.initialized) return@collect
                        headerStatusChip.text = snap.licenseStatus
                        expiryReminderBanner.visibility = if (snap.expiringSoon) View.VISIBLE else View.GONE

                        val needsOnboarding = !vault.getBoolean("onboarding_done", false) || !snap.licensed || !snap.loggedIn
                        if (needsOnboarding && bottomNav.visibility == View.VISIBLE) {
                            switchBottomTab(vm.activeTabIndex)
                        } else if (!needsOnboarding && bottomNav.visibility == View.GONE) {
                            vault.putBoolean("onboarding_done", true)
                            cachedViews.clear()
                            switchBottomTab(vm.activeTabIndex)
                        } else {
                            bindAllScreens(snap)
                        }
                    }
                }
                launch {
                    while (isActive) {
                        vm.refreshState()
                        delay(10_000L) // 10s fallback sync ONLY while foregrounded
                    }
                }
            }
        }
    }

    private fun bindAllScreens(snap: UiStateSnapshot) {
        if (cachedViews.containsKey(0)) cloneScreen.bind(snap)
        if (cachedViews.containsKey(1)) chatsScreen.bind(snap)
        if (cachedViews.containsKey(2)) accountsScreen.bind(snap)
        if (cachedViews.containsKey(3)) botsScreen.bind(snap)
        if (cachedViews.containsKey(4)) moreScreen.bind(snap)
    }

    private fun setupBackGestureHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::chatsScreen.isInitialized && vm.activeTabIndex == 1 && chatsScreen.isInChatRoom()) {
                    chatsScreen.exitChatRoomToList()
                    return
                }
                if (vm.activeTabIndex != 0 && ::bottomNav.isInitialized && bottomNav.visibility == View.VISIBLE) {
                    bottomNav.selectedItemId = 0
                    return
                }
                finish()
            }
        })
    }

    // P0 1.7: Request Overlay / Battery permissions ONLY when user enables feature, with rationale first
    private fun handleOverlayToggle(enabled: Boolean) {
        if (!enabled) {
            stopService(Intent(this, FloatingPopupService::class.java))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            ThemeSystem.requestPermissionWithRationale(
                this,
                "Display Over Other Apps",
                "To show the floating video catcher button while browsing other apps, allow 'Display over other apps'."
            ) {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                startActivityForResult(intent, REQ_OVERLAY)
            }
            return
        }
        startOverlayService()
    }

    private fun startOverlayService() {
        val svc = Intent(this, FloatingPopupService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc)
        } else {
            startService(svc)
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            ThemeSystem.requestPermissionWithRationale(
                this,
                "Keep 24/7 Sync Running",
                "Disable battery optimization so oT gram can finish large transfers reliably in the background."
            ) {
                try {
                    val bIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                    startActivity(bIntent)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            if (shared.isNotBlank()) {
                AlertDialog.Builder(this)
                    .setTitle("Link Received")
                    .setMessage("Stream or download:\n$shared")
                    .setPositiveButton("Stream -> TG") { _, _ ->
                        lifecycleScope.launch {
                            val r = vm.callTransferApi("ui_single_to_group", shared, "")
                            ThemeSystem.showSnack(rootLayout, r.optString("message", "Started"))
                        }
                    }
                    .setNeutralButton("Save Phone") { _, _ ->
                        lifecycleScope.launch {
                            val r = vm.callTransferApi("ui_single_download", shared, "")
                            ThemeSystem.showSnack(rootLayout, r.optString("message", "Started"))
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OVERLAY) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) {
                startOverlayService()
            }
        } else if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            uploadPickedChatAttachment(uri)
        }
    }

    private fun uploadPickedChatAttachment(uri: Uri) {
        val cid = vm.activeOpenChatId
        if (cid.isBlank()) return
        val acc = vm.activeChatAccId
        val cap = chatsScreen.getCurrentComposerCaption()
        val rep = chatsScreen.getReplyOrTopicId()
        chatsScreen.clearComposerAfterUpload()

        lifecycleScope.launch {
            try {
                var displayName = "attachment_${System.currentTimeMillis()}"
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) displayName = c.getString(idx) ?: displayName
                }
                val outDir = File(cacheDir, "chat_uploads").apply { mkdirs() }
                val tmpFile = File(outDir, displayName)
                contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(tmpFile).use { out -> inp.copyTo(out) }
                }
                val res = vm.callTransferApi("ui_chat_send_file", acc, cid, tmpFile.absolutePath, cap, rep)
                ThemeSystem.showSnack(rootLayout, res.optString("message", "Uploaded"))
                if (res.optBoolean("ok")) {
                    chatsScreen.openRoom(cid, vm.activeOpenChatTitle, loadOlder = false, topicId = vm.activeTopicId)
                }
            } catch (e: Exception) {
                ThemeSystem.showSnack(rootLayout, "Upload error: ${e.message}")
            }
        }
    }
}
