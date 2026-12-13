package com.tgclone.app

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class BotsScreen(
    private val ctx: Context,
    private val pal: AppPalette,
    private val scope: CoroutineScope,
    private val vm: AppViewModel
) {
    private lateinit var botsContainer: LinearLayout
    private lateinit var safeModeSwitch: CheckBox
    private lateinit var stripMentionsCb: CheckBox
    private lateinit var stripLinksCb: CheckBox
    private lateinit var findInp: EditText
    private lateinit var replaceInp: EditText
    private lateinit var footerInp: EditText
    private lateinit var templateInp: EditText
    private lateinit var livePreviewTv: TextView
    private lateinit var onlyVideosCb: CheckBox
    private lateinit var skipDupsCb: CheckBox
    private lateinit var minSizeInp: EditText
    private lateinit var seenCountTv: TextView

    private var lastBotsSig = ""
    private var hydratedOnce = false

    fun build(): View {
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // 1. Multi-Bot Upload Pool
        val botCard = ThemeSystem.card(ctx, pal)
        botCard.addView(
            ThemeSystem.titleWithHelp(
                ctx,
                pal,
                "Multi-Bot Upload Pool",
                "Bot Pool Round-Robin",
                "Add multiple @BotFather bot tokens and make them admins in your target group. oT gram rotates uploads across them to distribute rate limits."
            )
        )
        botsContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        botCard.addView(botsContainer)

        val tokInp = ThemeSystem.inputField(ctx, pal, "Bot Token from @BotFather (123456:ABC...)")
        botCard.addView(tokInp)

        val bRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        bRow.addView(ThemeSystem.chipButton(ctx, "Add Bot", pal.success, Color.WHITE, 1.3f, 6) {
            scope.launch {
                val res = vm.callStateApi("ui_set_bot_token", tokInp.text.toString())
                ThemeSystem.showSnack(root, res.optString("message", "Done"))
                if (res.optBoolean("ok")) tokInp.setText("")
                vm.refreshState()
            }
        })
        bRow.addView(ThemeSystem.chipButton(ctx, "Clear All", pal.danger, Color.WHITE, 0.9f, 0) {
            ThemeSystem.confirmAction(ctx, "Clear All Bots?", "Remove all bot tokens from pool?", "Clear") {
                scope.launch {
                    val res = vm.callStateApi("ui_clear_bot_token")
                    ThemeSystem.showSnack(root, res.optString("message", "Cleared"))
                    vm.refreshState()
                }
            }
        })
        botCard.addView(bRow)

        safeModeSwitch = CheckBox(ctx).apply {
            text = "Safe Mode (3 parallel connections + 5m auto-rest per 25 videos)"
            setTextColor(pal.textPrimary)
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                scope.launch {
                    vm.callStateApi("ui_set_safe_mode", checked.toString())
                }
            }
        }
        botCard.addView(safeModeSwitch)
        root.addView(botCard)

        // 2. Caption Cleaner & Filename Template with Live Preview
        val capCard = ThemeSystem.card(ctx, pal)
        capCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Caption Cleaner & Filename Template"))
        stripMentionsCb = CheckBox(ctx).apply { text = "Remove @usernames"; setTextColor(pal.textPrimary) }
        stripLinksCb = CheckBox(ctx).apply { text = "Remove http/t.me links"; setTextColor(pal.textPrimary) }
        findInp = ThemeSystem.inputField(ctx, pal, "Find word/tag")
        replaceInp = ThemeSystem.inputField(ctx, pal, "Replace with")
        footerInp = ThemeSystem.inputField(ctx, pal, "Footer branding (e.g. @MyChannel)")
        templateInp = ThemeSystem.inputField(ctx, pal, "Filename template: {chat}_{date}_{id}_{name}")

        livePreviewTv = TextView(ctx).apply {
            text = "Live Preview: Save rules to see before/after sample"
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = ThemeSystem.roundedBg(pal.bg, 10, pal.stroke, ctx)
            val p = ThemeSystem.dp(ctx, 10)
            setPadding(p, p, p, p)
        }

        capCard.addView(stripMentionsCb)
        capCard.addView(stripLinksCb)
        capCard.addView(findInp)
        capCard.addView(replaceInp)
        capCard.addView(footerInp)
        capCard.addView(templateInp)
        capCard.addView(livePreviewTv)

        capCard.addView(ThemeSystem.primaryButton(ctx, "Save & Preview Rules", pal.primary) {
            scope.launch {
                val res = vm.callStateApi(
                    "ui_set_caption_rules",
                    stripLinksCb.isChecked.toString(),
                    stripMentionsCb.isChecked.toString(),
                    findInp.text.toString(),
                    replaceInp.text.toString(),
                    footerInp.text.toString(),
                    templateInp.text.toString()
                )
                val data = res.optJSONObject("data") ?: JSONObject()
                livePreviewTv.text =
                    "Before: ${data.optString("preview_before")}\n" +
                    "After:  ${data.optString("preview_after")}"
                ThemeSystem.showSnack(root, res.optString("message", "Saved"))
            }
        })
        root.addView(capCard)

        // 3. Media Filters & Duplicate Manager
        val fltCard = ThemeSystem.card(ctx, pal)
        fltCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Media Filters & Duplicate Manager"))
        onlyVideosCb = CheckBox(ctx).apply { text = "Only Videos Mode"; setTextColor(pal.textPrimary) }
        skipDupsCb = CheckBox(ctx).apply { text = "Skip Duplicate Media (Indexed O(1) Dedupe)"; setTextColor(pal.textPrimary); isChecked = true }
        minSizeInp = ThemeSystem.inputField(ctx, pal, "Min File Size in MB (e.g. 5)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        seenCountTv = TextView(ctx).apply {
            text = "Tracked Unique Media IDs: 0"
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        fltCard.addView(onlyVideosCb)
        fltCard.addView(skipDupsCb)
        fltCard.addView(minSizeInp)
        fltCard.addView(seenCountTv)

        val fRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fRow.addView(ThemeSystem.chipButton(ctx, "Save Filters", pal.success, Color.WHITE, 1.2f, 6) {
            scope.launch {
                val res = vm.callStateApi(
                    "ui_set_filters",
                    onlyVideosCb.isChecked.toString(),
                    minSizeInp.text.toString(),
                    skipDupsCb.isChecked.toString()
                )
                ThemeSystem.showSnack(root, res.optString("message", "Saved"))
            }
        })
        fRow.addView(ThemeSystem.chipButton(ctx, "Clear History", pal.danger, Color.WHITE, 1f, 0) {
            ThemeSystem.confirmAction(ctx, "Clear Duplicate History?", "All tracked media IDs will be reset.", "Clear") {
                scope.launch {
                    val res = vm.callStateApi("ui_clear_duplicate_history", "")
                    ThemeSystem.showSnack(root, res.optString("message", "Cleared"))
                    vm.refreshState()
                }
            }
        })
        fltCard.addView(fRow)
        root.addView(fltCard)

        return root
    }

    fun bind(snap: UiStateSnapshot) {
        val d = snap.rawJson
        seenCountTv.text = "Tracked Unique Media IDs: ${d.optInt("seen_count", 0)}"

        if (!hydratedOnce && snap.initialized) {
            hydratedOnce = true
            safeModeSwitch.isChecked = d.optBoolean("safe_mode", true)
            val cr = d.optJSONObject("caption_rules")
            if (cr != null) {
                stripMentionsCb.isChecked = cr.optBoolean("strip_mentions", false)
                stripLinksCb.isChecked = cr.optBoolean("strip_links", false)
                findInp.setText(cr.optString("find_text", ""))
                replaceInp.setText(cr.optString("replace_text", ""))
                footerInp.setText(cr.optString("footer", ""))
            }
            templateInp.setText(d.optString("filename_template", ""))
            val fl = d.optJSONObject("filters")
            if (fl != null) {
                onlyVideosCb.isChecked = fl.optBoolean("only_videos", false)
                skipDupsCb.isChecked = fl.optBoolean("skip_duplicates", true)
                val ms = fl.optDouble("min_size_mb", 0.0)
                if (ms > 0) minSizeInp.setText(ms.toInt().toString())
            }
        }

        val bots = d.optJSONArray("bots") ?: JSONArray()
        val sig = bots.toString()
        if (sig != lastBotsSig) {
            lastBotsSig = sig
            botsContainer.removeAllViews()
            for (i in 0 until bots.length()) {
                val uname = bots.getString(i)
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = ThemeSystem.roundedBg(pal.bg, 10, pal.stroke, ctx)
                    val p = ThemeSystem.dp(ctx, 10)
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, ThemeSystem.dp(ctx, 6)) }
                }
                row.addView(TextView(ctx).apply {
                    text = "@$uname"
                    setTextColor(pal.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(ThemeSystem.chipButton(ctx, "Remove", pal.danger, Color.WHITE, 0.45f, 0) {
                    scope.launch {
                        vm.callStateApi("ui_remove_bot_token", uname)
                        vm.refreshState()
                    }
                })
                botsContainer.addView(row)
            }
        }
    }
}
