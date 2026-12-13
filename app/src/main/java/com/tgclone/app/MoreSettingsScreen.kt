package com.tgclone.app

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MoreSettingsScreen(
    private val ctx: Context,
    private val pal: AppPalette,
    private val scope: CoroutineScope,
    private val vm: AppViewModel,
    private val vault: SecureVault,
    private val onToggleOverlay: (Boolean) -> Unit,
    private val onThemeOrLangChanged: () -> Unit,
    private val onCheckUpdateNow: () -> Unit
) {
    private lateinit var planDetailsTv: TextView
    private lateinit var monitorsContainer: LinearLayout
    private lateinit var logsTv: TextView
    private var lastMonsSig = ""
    private var adminAccessToken: String? = null

    fun build(): View {
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // 1. Plan & Renew Card
        val planCard = ThemeSystem.card(ctx, pal)
        planCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Subscription & License"))
        planDetailsTv = TextView(ctx).apply {
            text = "Checking license..."
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, ThemeSystem.dp(ctx, 8))
        }
        planCard.addView(planDetailsTv)
        val pRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        pRow.addView(ThemeSystem.chipButton(ctx, "Renew / Extend", pal.success, Color.WHITE, 1f, 6) {
            val contact = BuildConfig.ADMIN_CONTACT.trim()
            if (contact.isNotBlank()) {
                val url = if (contact.startsWith("http")) contact else "https://t.me/${contact.removePrefix("@")}"
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } else {
                ThemeSystem.showSnack(root, "Contact your administrator to renew")
            }
        })
        pRow.addView(ThemeSystem.chipButton(ctx, "Check Update", pal.primary, Color.WHITE, 1f, 0) {
            onCheckUpdateNow()
        })
        planCard.addView(pRow)
        planCard.addView(ThemeSystem.primaryButton(ctx, "Admin Panel", pal.surfaceElevated) { openAdminLogin(root) })
        root.addView(planCard)

        // 2. App Preferences: Language (EN/HI/GU), Theme (System/Dark/Light), Wi-Fi Only, Floating Popup, App PIN Lock
        val prefCard = ThemeSystem.card(ctx, pal)
        prefCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "App Settings & Preferences"))

        // Language Picker
        prefCard.addView(TextView(ctx).apply {
            text = "Language (English / Hindi / Gujarati):"
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        val langRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        langRow.addView(ThemeSystem.chipButton(ctx, "English", pal.primary, Color.WHITE, 1f, 6) {
            vault.putString("app_lang", "en")
            onThemeOrLangChanged()
        })
        langRow.addView(ThemeSystem.chipButton(ctx, "हिंदी", pal.primary, Color.WHITE, 1f, 6) {
            vault.putString("app_lang", "hi")
            onThemeOrLangChanged()
        })
        langRow.addView(ThemeSystem.chipButton(ctx, "ગુજરાતી", pal.primary, Color.WHITE, 1f, 0) {
            vault.putString("app_lang", "gu")
            onThemeOrLangChanged()
        })
        prefCard.addView(langRow)

        // Theme Picker
        prefCard.addView(TextView(ctx).apply {
            text = "Theme:"
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, ThemeSystem.dp(ctx, 6), 0, 0)
        })
        val themeRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        themeRow.addView(ThemeSystem.chipButton(ctx, "System", pal.surfaceElevated, pal.textPrimary, 1f, 6) {
            vault.putString("app_theme", "system")
            onThemeOrLangChanged()
        })
        themeRow.addView(ThemeSystem.chipButton(ctx, "Dark", pal.surfaceElevated, pal.textPrimary, 1f, 6) {
            vault.putString("app_theme", "dark")
            onThemeOrLangChanged()
        })
        themeRow.addView(ThemeSystem.chipButton(ctx, "Light", pal.surfaceElevated, pal.textPrimary, 1f, 0) {
            vault.putString("app_theme", "light")
            onThemeOrLangChanged()
        })
        prefCard.addView(themeRow)

        val wifiOnlyCb = CheckBox(ctx).apply {
            text = "Wi-Fi Only Transfers & Updates"
            setTextColor(pal.textPrimary)
            isChecked = vault.getBoolean("wifi_only_transfers", false)
            setOnCheckedChangeListener { _, checked ->
                vault.putBoolean("wifi_only_transfers", checked)
                vault.putBoolean("update_wifi_only", checked)
            }
        }
        val overlayCb = CheckBox(ctx).apply {
            text = "Floating Video Catcher Overlay"
            setTextColor(pal.textPrimary)
            isChecked = vault.getBoolean("overlay_enabled", false)
            setOnCheckedChangeListener { _, checked ->
                vault.putBoolean("overlay_enabled", checked)
                onToggleOverlay(checked)
            }
        }
        prefCard.addView(wifiOnlyCb)
        prefCard.addView(overlayCb)

        // App PIN Lock setup (P3 5)
        prefCard.addView(ThemeSystem.primaryButton(ctx, "Set / Clear App Lock PIN", pal.surfaceElevated) {
            val pinInp = ThemeSystem.inputField(ctx, pal, "4-6 digit PIN (leave empty to disable)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            AlertDialog.Builder(ctx)
                .setTitle("App Security PIN")
                .setMessage("Protect oT gram with a startup PIN lock:")
                .setView(pinInp)
                .setPositiveButton("Save PIN") { _, _ ->
                    val p = pinInp.text.toString().trim()
                    vault.putString("app_pin_code", p)
                    ThemeSystem.showSnack(root, if (p.isBlank()) "App PIN removed" else "App PIN enabled")
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        root.addView(prefCard)

        // 3. Password-Encrypted Backup & Restore (P0 1.6: Share sheet, never plain clipboard!)
        val bkpCard = ThemeSystem.card(ctx, pal)
        bkpCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Encrypted Backup & Restore"))
        val bRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        bRow.addView(ThemeSystem.chipButton(ctx, "Export Encrypted", pal.primary, Color.WHITE, 1f, 6) {
            val passInp = ThemeSystem.inputField(ctx, pal, "Create backup password (min 6 chars)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            AlertDialog.Builder(ctx)
                .setTitle("Encrypt Backup")
                .setView(passInp)
                .setPositiveButton("Export") { _, _ ->
                    val pass = passInp.text.toString()
                    scope.launch {
                        try {
                            val res = vm.callStateApi("ui_export_backup")
                            val rawJson = res.optJSONObject("data")?.optString("backup_json", "") ?: ""
                            val enc = SecureVault.encryptBackupWithPassword(rawJson, pass)
                            val bkpFile = File(ctx.cacheDir, "oTgram-Backup.enc").apply { writeText(enc) }
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "oT gram Encrypted Backup")
                                putExtra(Intent.EXTRA_TEXT, enc)
                            }
                            ctx.startActivity(Intent.createChooser(share, "Save Encrypted Backup"))
                            bkpFile.deleteOnExit()
                        } catch (e: Exception) {
                            ThemeSystem.showSnack(root, "Export error: ${e.message}")
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        bRow.addView(ThemeSystem.chipButton(ctx, "Restore Encrypted", pal.success, Color.WHITE, 1f, 0) {
            val blobInp = ThemeSystem.inputField(ctx, pal, "Paste OTGRAM_ENC_V1:... text")
            val passInp = ThemeSystem.inputField(ctx, pal, "Backup password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val p = ThemeSystem.dp(ctx, 16)
                setPadding(p, p, p, p)
                addView(blobInp)
                addView(passInp)
            }
            AlertDialog.Builder(ctx)
                .setTitle("Restore Encrypted Backup")
                .setView(box)
                .setPositiveButton("Restore") { _, _ ->
                    val blob = blobInp.text.toString()
                    val pass = passInp.text.toString()
                    scope.launch {
                        try {
                            val decrypted = SecureVault.decryptBackupWithPassword(blob, pass)
                            val res = vm.callStateApi("ui_import_backup", decrypted)
                            ThemeSystem.showSnack(root, res.optString("message", "Restored"))
                            vm.refreshState()
                        } catch (e: Exception) {
                            ThemeSystem.showSnack(root, "Decrypt failed: ${e.message}")
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        bkpCard.addView(bRow)
        root.addView(bkpCard)

        // 4. Active 24/7 Monitors
        val monCard = ThemeSystem.card(ctx, pal)
        monCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Active 24/7 Monitors"))
        monitorsContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        monCard.addView(monitorsContainer)
        root.addView(monCard)

        // 5. Persistent Masked Logs & Share Logs (P1 2.5)
        val logCard = ThemeSystem.card(ctx, pal)
        logCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Activity Logs (PII Masked)"))
        val logFilterRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        for (lvl in listOf("ALL", "INFO", "WARN", "ERROR")) {
            logFilterRow.addView(ThemeSystem.chipButton(ctx, lvl, pal.surfaceElevated, pal.textPrimary, 1f, 4) {
                vm.logLevelFilter = lvl
                vm.refreshState()
            })
        }
        logCard.addView(logFilterRow)

        logsTv = TextView(ctx).apply {
            text = "Loading logs..."
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(0, ThemeSystem.dp(ctx, 8), 0, ThemeSystem.dp(ctx, 8))
        }
        logCard.addView(logsTv)

        logCard.addView(ThemeSystem.primaryButton(ctx, "Share Masked Logs with Support", pal.primary) {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "oT gram Diagnostic Logs (v${BuildConfig.VERSION_NAME})")
                putExtra(Intent.EXTRA_TEXT, logsTv.text.toString())
            }
            ctx.startActivity(Intent.createChooser(share, "Share Logs"))
        })
        root.addView(logCard)

        // 6. Trust, Privacy Policy, Terms, OEM Battery Guide & FAQ (P1 2.4, P2 4.4)
        val infoCard = ThemeSystem.card(ctx, pal)
        infoCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Help, Privacy & Legal"))
        val infoRow1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        infoRow1.addView(ThemeSystem.chipButton(ctx, "Privacy Policy", pal.surfaceElevated, pal.textPrimary, 1f, 6) {
            AlertDialog.Builder(ctx)
                .setTitle("Privacy Policy")
                .setMessage(ctx.getString(R.string.privacy_policy_text))
                .setPositiveButton("OK", null)
                .show()
        })
        infoRow1.addView(ThemeSystem.chipButton(ctx, "Terms of Use", pal.surfaceElevated, pal.textPrimary, 1f, 0) {
            AlertDialog.Builder(ctx)
                .setTitle("Terms of Use")
                .setMessage(ctx.getString(R.string.terms_text))
                .setPositiveButton("OK", null)
                .show()
        })
        infoCard.addView(infoRow1)

        val infoRow2 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        infoRow2.addView(ThemeSystem.chipButton(ctx, "Battery Guide", pal.surfaceElevated, pal.textPrimary, 1f, 6) {
            AlertDialog.Builder(ctx)
                .setTitle("24/7 Background Battery Guide")
                .setMessage(
                    "For uninterrupted background sync:\n\n" +
                    "• Xiaomi / POCO (MIUI/HyperOS): App Info -> Battery Saver -> No restrictions + enable Autostart.\n" +
                    "• Oppo / Realme / OnePlus: App Info -> Battery Usage -> Allow background activity.\n" +
                    "• Vivo / iQOO: Settings -> Battery -> Background power consumption -> High background power.\n" +
                    "• Samsung One UI: App Info -> Battery -> Unrestricted."
                )
                .setPositiveButton("Got It", null)
                .show()
        })
        infoRow2.addView(ThemeSystem.chipButton(ctx, "FAQ & Version", pal.surfaceElevated, pal.textPrimary, 1f, 0) {
            AlertDialog.Builder(ctx)
                .setTitle("oT gram v${BuildConfig.VERSION_NAME}")
                .setMessage(
                    "FAQ:\n" +
                    "Q: Does RAM streaming fill phone storage?\n" +
                    "A: No, chunks flow through a bounded 512 KB RAM buffer.\n\n" +
                    "Q: What happens if internet drops?\n" +
                    "A: Signed license includes a 48-hour offline grace window, and tasks resume from the last saved SQLite checkpoint."
                )
                .setPositiveButton("Close", null)
                .show()
        })
        infoCard.addView(infoRow2)
        root.addView(infoCard)

        return root
    }


    private fun openAdminLogin(anchor: View) {
        val email = ThemeSystem.inputField(ctx, pal, "Admin email", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val password = ThemeSystem.inputField(ctx, pal, "Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; val p = ThemeSystem.dp(ctx, 16); setPadding(p, p, p, p); addView(email); addView(password) }
        AlertDialog.Builder(ctx).setTitle("Admin Login")
            .setMessage("Sign in with your authorized Supabase admin account.")
            .setView(box)
            .setPositiveButton("Login") { _, _ ->
                val e = email.text.toString().trim()
                val p = password.text.toString()
                if (e.isBlank() || p.isBlank()) { ThemeSystem.showSnack(anchor, "Email and password are required"); return@setPositiveButton }
                scope.launch {
                    try {
                        adminAccessToken = withContext(Dispatchers.IO) { supabasePasswordLogin(e, p) }
                        ThemeSystem.showSnack(anchor, "Admin login successful")
                        showAdminDashboard(anchor)
                    } catch (ex: Exception) { ThemeSystem.showSnack(anchor, "Admin login failed: ${ex.message ?: "Check credentials"}") }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun supabasePasswordLogin(email: String, password: String): String {
        val base = BuildConfig.SUPABASE_URL.trim().trimEnd('/')
        val anon = BuildConfig.SUPABASE_ANON_KEY.trim()
        if (!base.startsWith("https://") || anon.isBlank()) throw IllegalStateException("Supabase URL / anon key not configured")
        val conn = (URL("$base/auth/v1/token?grant_type=password").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15000; readTimeout = 20000; doOutput = true
            setRequestProperty("apikey", anon); setRequestProperty("Content-Type", "application/json")
        }
        try {
            val payload = JSONObject().put("email", email).put("password", password).toString()
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
            val json = JSONObject(raw)
            if (code !in 200..299) throw IllegalStateException(json.optString("msg", json.optString("message", "Supabase sign-in rejected")))
            return json.optString("access_token").takeIf { it.isNotBlank() } ?: throw IllegalStateException("No access token returned")
        } finally { conn.disconnect() }
    }

    private fun adminApi(action: String, payload: JSONObject = JSONObject()): JSONObject {
        val token = adminAccessToken ?: throw IllegalStateException("Please login again")
        val base = BuildConfig.SUPABASE_URL.trim().trimEnd('/')
        val anon = BuildConfig.SUPABASE_ANON_KEY.trim()
        val conn = (URL("$base/functions/v1/license-api/$action").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15000; readTimeout = 20000; doOutput = true
            setRequestProperty("apikey", anon); setRequestProperty("Authorization", "Bearer $token"); setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
            val json = JSONObject(raw)
            if (code !in 200..299 || !json.optBoolean("ok", false)) {
                if (code == 401 || code == 403) adminAccessToken = null
                throw IllegalStateException(json.optString("message", "Admin request failed ($code)"))
            }
            return json
        } finally { conn.disconnect() }
    }

    private fun showAdminDashboard(anchor: View) {
        val content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; val p = ThemeSystem.dp(ctx, 12); setPadding(p, p, p, p) }
        val status = TextView(ctx).apply { text = "Admin session active"; setTextColor(pal.textSecondary) }
        content.addView(status)
        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val createRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        for ((hours, label) in listOf(24 to "1 Day", 168 to "7 Days", 720 to "30 Days", 0 to "Lifetime")) {
            createRow.addView(ThemeSystem.chipButton(ctx, label, pal.primary, Color.WHITE, 1f, 3) {
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) { adminApi("admin-create", JSONObject().put("duration_hours", hours).put("label", label)) }
                        status.text = "Created: " + (result.optJSONObject("data")?.optString("token") ?: result.optString("message"))
                        loadAdminLicenses(listBox, status)
                    } catch (ex: Exception) { status.text = "Error: ${ex.message}" }
                }
            })
        }
        content.addView(createRow)
        content.addView(ThemeSystem.chipButton(ctx, "Refresh Licenses", pal.surfaceElevated, pal.textPrimary, 1f, 0) { loadAdminLicenses(listBox, status) })
        content.addView(listBox)
        content.addView(ThemeSystem.chipButton(ctx, "Logout", pal.danger, Color.WHITE, 1f, 0) { adminAccessToken = null; status.text = "Logged out" })
        val scroll = ScrollView(ctx).apply { addView(content) }
        AlertDialog.Builder(ctx).setTitle("oT gram Admin Panel").setView(scroll).setPositiveButton("Close", null).show()
        loadAdminLicenses(listBox, status)
    }

    private fun loadAdminLicenses(listBox: LinearLayout, status: TextView) {
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { adminApi("admin-list") }
                val items = result.optJSONArray("data") ?: JSONArray()
                listBox.removeAllViews()
                if (items.length() == 0) listBox.addView(TextView(ctx).apply { text = "No licenses found"; setTextColor(pal.textSecondary) })
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val token = item.optString("token")
                    val revoked = item.optBoolean("is_revoked")
                    val row = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; val p = ThemeSystem.dp(ctx, 9); setPadding(p, p, p, p); setBackground(ThemeSystem.roundedBg(pal.bg, 10, pal.stroke, ctx)) }
                    row.addView(TextView(ctx).apply {
                        text = "$token • ${item.optString("label")}\nDevice: ${item.optString("device_name", "Not linked")}\nExpires: ${item.optString("expires_at", "Not activated / Lifetime")}\nStatus: ${if (revoked) "Revoked" else "Active"}"
                        setTextColor(pal.textPrimary)
                    })
                    val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                    val ops = listOf("reset_device" to "Reset Device", (if (revoked) "unrevoke" else "revoke") to (if (revoked) "Unrevoke" else "Revoke"))
                    for ((op, label) in ops) actions.addView(ThemeSystem.chipButton(ctx, label, pal.surfaceElevated, pal.textPrimary, 1f, 3) {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { adminApi("admin-manage", JSONObject().put("token", token).put("op", op)) }
                                status.text = "$token updated"
                                loadAdminLicenses(listBox, status)
                            } catch (ex: Exception) { status.text = "Error: ${ex.message}" }
                        }
                    })
                    row.addView(actions); listBox.addView(row)
                }
                status.text = "Loaded ${items.length()} licenses"
            } catch (ex: Exception) { status.text = "Error: ${ex.message}" }
        }
    }

    fun bind(snap: UiStateSnapshot) {
        val d = snap.rawJson
        planDetailsTv.text =
            "Plan: ${snap.planLabel}\n" +
            "Status: ${snap.licenseStatus}\n" +
            "Offline Grace Remaining: ${snap.offlineGraceHours}h"

        logsTv.text = d.optString("logs", "No logs yet.")

        val mons = d.optJSONArray("monitors") ?: JSONArray()
        val sig = mons.toString()
        if (sig != lastMonsSig) {
            lastMonsSig = sig
            monitorsContainer.removeAllViews()
            if (mons.length() == 0) {
                monitorsContainer.addView(TextView(ctx).apply {
                    text = "No active monitors."
                    setTextColor(pal.textSecondary)
                })
            } else {
                for (i in 0 until mons.length()) {
                    val m = mons.getJSONObject(i)
                    val mkey = m.getString("mkey")
                    val paused = m.optBoolean("paused")
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = ThemeSystem.roundedBg(pal.bg, 10, pal.stroke, ctx)
                        val p = ThemeSystem.dp(ctx, 10)
                        setPadding(p, p, p, p)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, 0, 0, ThemeSystem.dp(ctx, 6)) }
                    }
                    row.addView(TextView(ctx).apply {
                        text = "${m.optString("dest_title")} (${if (paused) "Paused" else "Live"})"
                        setTextColor(pal.textPrimary)
                    })
                    val bRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                    bRow.addView(ThemeSystem.chipButton(ctx, if (paused) "Resume" else "Pause", pal.warning, Color.WHITE, 1f, 6) {
                        scope.launch {
                            vm.callStateApi("ui_monitor_control", mkey, if (paused) "resume" else "pause")
                            vm.refreshState()
                        }
                    })
                    bRow.addView(ThemeSystem.chipButton(ctx, "Stop", pal.danger, Color.WHITE, 1f, 0) {
                        scope.launch {
                            vm.callStateApi("ui_monitor_control", mkey, "stop")
                            vm.refreshState()
                        }
                    })
                    row.addView(bRow)
                    monitorsContainer.addView(row)
                }
            }
        }
    }
}
