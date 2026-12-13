package com.tgclone.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class OnboardingView(
    private val ctx: Context,
    private val pal: AppPalette,
    private val scope: CoroutineScope,
    private val vm: AppViewModel,
    private val vault: SecureVault,
    private val onFinishOnboarding: () -> Unit
) {
    private var stepIndex = 0
    private lateinit var stepIndicator: TextView
    private lateinit var stepContainer: LinearLayout

    fun build(): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = ThemeSystem.dp(ctx, 16)
            setPadding(pad, pad, pad, pad)
        }

        val headerCard = ThemeSystem.card(ctx, pal)
        stepIndicator = TextView(ctx).apply {
            text = "Step 1 of 4 • Welcome to oT gram"
            setTextColor(pal.primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        headerCard.addView(stepIndicator)
        root.addView(headerCard)

        stepContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(stepContainer)

        renderStep()
        return root
    }

    private fun renderStep() {
        stepContainer.removeAllViews()
        val snap = vm.state.value
        if (stepIndex == 1 && snap.licensed) stepIndex = 2
        if (stepIndex == 2 && snap.loggedIn) stepIndex = 3

        when (stepIndex) {
            0 -> renderWelcomeStep()
            1 -> renderLicenseStep()
            2 -> renderLoginStep()
            else -> renderDestinationStep()
        }
    }

    private fun renderWelcomeStep() {
        stepIndicator.text = "Step 1 of 4 • Welcome & Privacy"
        val card = ThemeSystem.card(ctx, pal)
        card.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.onboarding_title_1)
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, ThemeSystem.dp(ctx, 8))
        })
        card.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.onboarding_desc_1) + "\n\n" +
                   "• Zero-Storage RAM Pipe: Stream and transfer files without filling phone storage.\n" +
                   "• Encrypted Vault: Sessions stay encrypted locally via Android Keystore.\n" +
                   "• On-Demand Permissions: We only ask permissions when you turn on a feature."
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.25f)
            setPadding(0, 0, 0, ThemeSystem.dp(ctx, 16))
        })
        card.addView(ThemeSystem.primaryButton(ctx, "Get Started ->", pal.primary) {
            stepIndex = if (vm.state.value.licensed) (if (vm.state.value.loggedIn) 3 else 2) else 1
            renderStep()
        })
        stepContainer.addView(card)
    }

    private fun renderLicenseStep() {
        stepIndicator.text = "Step 2 of 4 • Activate Device License"
        val card = ThemeSystem.card(ctx, pal)
        val devId = vm.getPersistentDeviceId()

        card.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.onboarding_title_2)
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(ctx).apply {
            text = "Device: ${vm.getDeviceModelName()}\nDevice ID: $devId\n\n" +
                   "• Each license key locks to one device.\n" +
                   "• Includes 48-hour offline grace window so temporary network drops never lock you out."
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, ThemeSystem.dp(ctx, 8), 0, ThemeSystem.dp(ctx, 12))
        })

        val keyInput = ThemeSystem.inputField(ctx, pal, "Enter License Key (e.g. OTG-XXXXXXXX)")
        val errorTv = TextView(ctx).apply {
            setTextColor(pal.danger)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
        }
        card.addView(keyInput)
        card.addView(errorTv)

        card.addView(ThemeSystem.primaryButton(ctx, "Verify & Activate License", pal.success) {
            val tok = keyInput.text.toString().trim()
            if (tok.isBlank()) {
                errorTv.text = "Please enter your license key"
                errorTv.visibility = View.VISIBLE
                return@primaryButton
            }
            errorTv.visibility = View.GONE
            scope.launch {
                val res = vm.callStateApi("verify_and_activate_key", tok)
                if (res.optBoolean("ok")) {
                    vm.refreshState()
                    stepIndex = 2
                    renderStep()
                } else {
                    errorTv.text = res.optString("message", "Activation failed")
                    errorTv.visibility = View.VISIBLE
                }
            }
        })

        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(ThemeSystem.chipButton(ctx, "Request Key", pal.primary, Color.WHITE, 1f, 6) {
            val msg = "Hello Admin! I need an oT gram license key.\nDevice: ${vm.getDeviceModelName()}\nDevice ID: $devId"
            val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("DeviceID", msg))
            ThemeSystem.showSnack(card, "Device ID copied to clipboard!")
            val contact = BuildConfig.ADMIN_CONTACT.trim()
            if (contact.isNotBlank()) {
                try {
                    val url = if (contact.startsWith("http")) contact else "https://t.me/${contact.removePrefix("@")}"
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                }
            }
        })
        row.addView(ThemeSystem.chipButton(ctx, "Reset Device", pal.warning, Color.WHITE, 1f, 0) {
            val tok = keyInput.text.toString().trim()
            scope.launch {
                val res = vm.callStateApi("ui_request_device_reset", tok)
                ThemeSystem.showSnack(card, res.optString("message", "Request sent"))
            }
        })
        card.addView(row)
        stepContainer.addView(card)
    }

    private fun renderLoginStep() {
        stepIndicator.text = "Step 3 of 4 • Connect Telegram Account"
        val card = ThemeSystem.card(ctx, pal)
        card.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.onboarding_title_3)
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(ctx).apply {
            text = "Enter your my.telegram.org API credentials (if not built in) and your phone number with country code."
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, ThemeSystem.dp(ctx, 4), 0, ThemeSystem.dp(ctx, 10))
        })

        val needsApi = !vm.state.value.hasApi
        val apiIdInp = ThemeSystem.inputField(ctx, pal, "API ID from my.telegram.org (numbers)", InputType.TYPE_CLASS_NUMBER).apply {
            visibility = if (needsApi) View.VISIBLE else View.GONE
        }
        val apiHashInp = ThemeSystem.inputField(ctx, pal, "API Hash (32-char hex)", InputType.TYPE_CLASS_TEXT).apply {
            visibility = if (needsApi) View.VISIBLE else View.GONE
        }
        val phoneInp = ThemeSystem.inputField(ctx, pal, "Phone Number (+919876543210)", InputType.TYPE_CLASS_PHONE)
        val otpInp = ThemeSystem.inputField(ctx, pal, "5-Digit OTP Code", InputType.TYPE_CLASS_NUMBER).apply {
            visibility = View.GONE
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val twoFaInp = ThemeSystem.inputField(
            ctx,
            pal,
            "2FA Cloud Password",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply { visibility = View.GONE }

        val errTv = TextView(ctx).apply {
            setTextColor(pal.danger)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
        }

        lateinit var verifyOtpBtn: Button
        lateinit var verify2faBtn: Button
        lateinit var wrongNumBtn: Button

        val sendBtn = ThemeSystem.primaryButton(ctx, "Send Verification Code", pal.primary) {
            errTv.visibility = View.GONE
            val ph = phoneInp.text.toString().trim()
            val aid = apiIdInp.text.toString().trim()
            val ahash = apiHashInp.text.toString().trim()
            scope.launch {
                val res = vm.callStateApi("ui_send_code", ph, aid, ahash)
                if (res.optBoolean("ok")) {
                    otpInp.visibility = View.VISIBLE
                    verifyOtpBtn.visibility = View.VISIBLE
                    wrongNumBtn.visibility = View.VISIBLE
                    ThemeSystem.showSnack(card, res.optString("message", "OTP sent"))
                } else {
                    if (res.optJSONObject("data")?.optBoolean("need_api") == true) {
                        apiIdInp.visibility = View.VISIBLE
                        apiHashInp.visibility = View.VISIBLE
                    }
                    errTv.text = res.optString("message", "Could not send code")
                    errTv.visibility = View.VISIBLE
                }
            }
        }

        verifyOtpBtn = ThemeSystem.primaryButton(ctx, "Verify OTP", pal.success) {
            errTv.visibility = View.GONE
            scope.launch {
                val res = vm.callStateApi("ui_verify_otp", otpInp.text.toString().trim())
                if (res.optBoolean("ok")) {
                    if (res.optJSONObject("data")?.optBoolean("need_2fa") == true) {
                        twoFaInp.visibility = View.VISIBLE
                        verify2faBtn.visibility = View.VISIBLE
                        ThemeSystem.showSnack(card, "Enter your Two-Step Verification password")
                    } else {
                        vm.refreshState()
                        stepIndex = 3
                        renderStep()
                    }
                } else {
                    errTv.text = res.optString("message", "Invalid OTP")
                    errTv.visibility = View.VISIBLE
                }
            }
        }.apply { visibility = View.GONE }

        verify2faBtn = ThemeSystem.primaryButton(ctx, "Verify 2FA Password", pal.success) {
            errTv.visibility = View.GONE
            scope.launch {
                val res = vm.callStateApi("ui_verify_2fa", twoFaInp.text.toString())
                if (res.optBoolean("ok")) {
                    vm.refreshState()
                    stepIndex = 3
                    renderStep()
                } else {
                    errTv.text = res.optString("message", "Incorrect 2FA password")
                    errTv.visibility = View.VISIBLE
                }
            }
        }.apply { visibility = View.GONE }

        wrongNumBtn = ThemeSystem.primaryButton(ctx, "Wrong Number? Edit Phone", pal.surfaceElevated) {
            otpInp.visibility = View.GONE
            verifyOtpBtn.visibility = View.GONE
            twoFaInp.visibility = View.GONE
            verify2faBtn.visibility = View.GONE
            wrongNumBtn.visibility = View.GONE
        }.apply { visibility = View.GONE }

        card.addView(apiIdInp)
        card.addView(apiHashInp)
        card.addView(phoneInp)
        card.addView(errTv)
        card.addView(sendBtn)
        card.addView(otpInp)
        card.addView(verifyOtpBtn)
        card.addView(twoFaInp)
        card.addView(verify2faBtn)
        card.addView(wrongNumBtn)
        stepContainer.addView(card)
    }

    private fun renderDestinationStep() {
        stepIndicator.text = "Step 4 of 4 • Default Destination"
        val card = ThemeSystem.card(ctx, pal)
        card.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.onboarding_title_4)
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.onboarding_desc_4)
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, ThemeSystem.dp(ctx, 4), 0, ThemeSystem.dp(ctx, 12))
        })

        val destInp = ThemeSystem.inputField(ctx, pal, "Optional: Target Group @username or Link")
        card.addView(destInp)

        card.addView(ThemeSystem.primaryButton(ctx, "Save & Finish Setup", pal.success) {
            val raw = destInp.text.toString().trim()
            scope.launch {
                if (raw.isNotBlank()) {
                    vm.callStateApi("ui_set_dest_group", raw)
                }
                vault.putBoolean("onboarding_done", true)
                vm.refreshState()
                onFinishOnboarding()
            }
        })
        stepContainer.addView(card)
    }
}
