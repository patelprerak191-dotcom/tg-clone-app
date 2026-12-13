package com.tgclone.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray

class AccountsScreen(
    private val ctx: Context,
    private val pal: AppPalette,
    private val scope: CoroutineScope,
    private val vm: AppViewModel
) {
    private lateinit var accountsListContainer: LinearLayout
    private lateinit var crossLinkBadge: TextView
    private var lastAccSig = ""

    fun build(): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Linked Accounts & Multi-Account Switcher Card
        val listCard = ThemeSystem.card(ctx, pal)
        listCard.addView(
            ThemeSystem.titleWithHelp(
                ctx,
                pal,
                "Connected Telegram Accounts",
                "Cross-Account RAM Pipe",
                "Set one account as Reader (source channel) and link a second account as Target Uploader to stream media directly across accounts via RAM."
            )
        )
        crossLinkBadge = TextView(ctx).apply {
            text = "Single Account Mode"
            setTextColor(pal.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, ThemeSystem.dp(ctx, 8))
        }
        listCard.addView(crossLinkBadge)

        accountsListContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        listCard.addView(accountsListContainer)
        root.addView(listCard)

        // 2. Add Another Telegram Account Card
        val addCard = ThemeSystem.card(ctx, pal)
        addCard.addView(
            ThemeSystem.titleWithHelp(
                ctx,
                pal,
                "Add Telegram Account",
                "API ID & Hash (my.telegram.org)",
                "Log in at https://my.telegram.org -> API development tools to obtain your personal API ID and API Hash for reliable, compliant MTProto access."
            )
        )

        val countryCodes = arrayOf("+91 (India)", "+1 (USA/Canada)", "+44 (UK)", "+971 (UAE)", "+62 (Indonesia)", "+7 (Russia)", "Custom")
        val codeValues = arrayOf("+91", "+1", "+44", "+971", "+62", "+7", "")
        val countrySpinner = Spinner(ctx).apply {
            adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, countryCodes)
        }
        addCard.addView(countrySpinner)

        val apiIdInp = ThemeSystem.inputField(ctx, pal, "API ID from my.telegram.org (Optional if built-in)", InputType.TYPE_CLASS_NUMBER)
        val apiHashInp = ThemeSystem.inputField(ctx, pal, "API Hash from my.telegram.org (Optional if built-in)")
        val phoneInp = ThemeSystem.inputField(ctx, pal, "Phone Number (e.g. 9876543210)", InputType.TYPE_CLASS_PHONE)
        val otpInp = ThemeSystem.inputField(ctx, pal, "OTP Code", InputType.TYPE_CLASS_NUMBER).apply { visibility = View.GONE }
        val twoFaInp = ThemeSystem.inputField(
            ctx,
            pal,
            "2FA Password",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply { visibility = View.GONE }

        lateinit var verifyOtpBtn: Button
        lateinit var verify2faBtn: Button

        val sendOtpBtn = ThemeSystem.primaryButton(ctx, "Send OTP", pal.primary) {
            val prefix = codeValues[countrySpinner.selectedItemPosition]
            val rawPh = phoneInp.text.toString().trim()
            val fullPhone = if (rawPh.startsWith("+")) rawPh else "$prefix$rawPh"
            scope.launch {
                val res = vm.callStateApi("ui_send_code", fullPhone, apiIdInp.text.toString(), apiHashInp.text.toString())
                ThemeSystem.showSnack(addCard, res.optString("message", "Done"))
                if (res.optBoolean("ok")) {
                    otpInp.visibility = View.VISIBLE
                    verifyOtpBtn.visibility = View.VISIBLE
                }
            }
        }

        verifyOtpBtn = ThemeSystem.primaryButton(ctx, "Verify OTP", pal.success) {
            scope.launch {
                val res = vm.callStateApi("ui_verify_otp", otpInp.text.toString())
                ThemeSystem.showSnack(addCard, res.optString("message", "Done"))
                if (res.optBoolean("ok")) {
                    if (res.optJSONObject("data")?.optBoolean("need_2fa") == true) {
                        twoFaInp.visibility = View.VISIBLE
                        verify2faBtn.visibility = View.VISIBLE
                    } else {
                        phoneInp.setText("")
                        otpInp.setText("")
                        otpInp.visibility = View.GONE
                        verifyOtpBtn.visibility = View.GONE
                        vm.refreshState()
                    }
                }
            }
        }.apply { visibility = View.GONE }

        verify2faBtn = ThemeSystem.primaryButton(ctx, "Verify 2FA Password", pal.success) {
            scope.launch {
                val res = vm.callStateApi("ui_verify_2fa", twoFaInp.text.toString())
                ThemeSystem.showSnack(addCard, res.optString("message", "Done"))
                if (res.optBoolean("ok")) {
                    phoneInp.setText("")
                    otpInp.setText("")
                    twoFaInp.setText("")
                    otpInp.visibility = View.GONE
                    verifyOtpBtn.visibility = View.GONE
                    twoFaInp.visibility = View.GONE
                    verify2faBtn.visibility = View.GONE
                    vm.refreshState()
                }
            }
        }.apply { visibility = View.GONE }

        addCard.addView(apiIdInp)
        addCard.addView(apiHashInp)
        addCard.addView(phoneInp)
        addCard.addView(sendOtpBtn)
        addCard.addView(otpInp)
        addCard.addView(verifyOtpBtn)
        addCard.addView(twoFaInp)
        addCard.addView(verify2faBtn)
        root.addView(addCard)

        return root
    }

    fun bind(snap: UiStateSnapshot) {
        val d = snap.rawJson
        val cross = d.optJSONObject("cross_link")
        if (cross != null && cross.optBoolean("active")) {
            crossLinkBadge.text = "Linked Pipe: ${cross.optString("reader")} (Reader) -> ${cross.optString("uploader")} (Uploader)"
        } else {
            crossLinkBadge.text = "Single Account Mode (Add 2nd ID to link cross-account upload)"
        }

        val accs = d.optJSONArray("accounts") ?: JSONArray()
        val sig = accs.toString()
        if (sig == lastAccSig) return
        lastAccSig = sig
        accountsListContainer.removeAllViews()

        if (accs.length() == 0) {
            accountsListContainer.addView(TextView(ctx).apply {
                text = "No Telegram accounts connected."
                setTextColor(pal.textSecondary)
            })
            return
        }

        for (i in 0 until accs.length()) {
            val a = accs.getJSONObject(i)
            val aid = a.getString("id")
            val name = a.optString("name")
            val phone = a.optString("phone")
            val isAct = a.optBoolean("active")
            val isUp = a.optBoolean("is_uploader")

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ThemeSystem.roundedBg(
                    pal.bg,
                    12,
                    when {
                        isAct -> pal.success
                        isUp -> pal.primary
                        else -> pal.stroke
                    },
                    ctx
                )
                val p = ThemeSystem.dp(ctx, 12)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, ThemeSystem.dp(ctx, 8)) }
            }
            val roleLabel = when {
                isAct -> "ACTIVE READER"
                isUp -> "LINKED UPLOADER"
                else -> "STANDBY ACCOUNT"
            }
            row.addView(TextView(ctx).apply {
                text = "$roleLabel\n$name ($phone)"
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })

            val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            if (!isAct) {
                if (isUp) {
                    btnRow.addView(ThemeSystem.chipButton(ctx, "Unlink", pal.warning, Color.WHITE, 1f, 6) {
                        scope.launch {
                            val r = vm.callStateApi("ui_clear_upload_account")
                            ThemeSystem.showSnack(accountsListContainer, r.optString("message", "Unlinked"))
                            vm.refreshState()
                        }
                    })
                } else {
                    btnRow.addView(ThemeSystem.chipButton(ctx, "Link Uploader", pal.primary, Color.WHITE, 1.2f, 6) {
                        scope.launch {
                            val r = vm.callStateApi("ui_set_upload_account", aid)
                            ThemeSystem.showSnack(accountsListContainer, r.optString("message", "Linked"))
                            vm.refreshState()
                        }
                    })
                }
                btnRow.addView(ThemeSystem.chipButton(ctx, "Set Reader", pal.accent, Color.WHITE, 1f, 6) {
                    scope.launch {
                        val r = vm.callStateApi("ui_switch_account", aid)
                        ThemeSystem.showSnack(accountsListContainer, r.optString("message", "Switched"))
                        vm.refreshState()
                    }
                })
            }
            btnRow.addView(ThemeSystem.chipButton(ctx, "Logout", pal.danger, Color.WHITE, 0.9f, 0) {
                ThemeSystem.confirmAction(
                    ctx,
                    "Logout Account?",
                    "This will terminate the Telegram session on the server and remove it from this device.",
                    "Logout"
                ) {
                    scope.launch {
                        val r = vm.callStateApi("ui_remove_account", aid)
                        ThemeSystem.showSnack(accountsListContainer, r.optString("message", "Logged out"))
                        vm.refreshState()
                    }
                }
            })
            row.addView(btnRow)
            accountsListContainer.addView(row)
        }
    }
}
