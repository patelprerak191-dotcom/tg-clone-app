package com.tgclone.app

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class CloneScreen(
    private val ctx: Context,
    private val pal: AppPalette,
    private val scope: CoroutineScope,
    private val vm: AppViewModel,
    private val vault: SecureVault
) {
    private lateinit var dashFilesTv: TextView
    private lateinit var dashDataTv: TextView
    private lateinit var dashMonitorsTv: TextView
    private lateinit var destLabelTv: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressLabelTv: TextView
    private lateinit var previewCard: LinearLayout
    private lateinit var previewBodyTv: TextView
    private lateinit var tasksContainer: LinearLayout
    private lateinit var monitorsContainer: LinearLayout

    private var selectedMode = "no_topics"
    private var selectedRange = "all"
    private var lastTasksSig = ""

    fun build(): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. P3 5: Home Dashboard Summary Card
        val dashCard = ThemeSystem.card(ctx, pal)
        dashCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Today's Activity Dashboard"))
        val statsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun statBox(title: String): Pair<LinearLayout, TextView> {
            val valTv = TextView(ctx).apply {
                text = "0"
                setTextColor(pal.primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = ThemeSystem.roundedBg(pal.bg, 12, pal.stroke, ctx)
                val p = ThemeSystem.dp(ctx, 10)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(ThemeSystem.dp(ctx, 4), 0, ThemeSystem.dp(ctx, 4), 0)
                }
                addView(valTv)
                addView(TextView(ctx).apply {
                    text = title
                    setTextColor(pal.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    gravity = Gravity.CENTER
                })
            }
            return Pair(box, valTv)
        }
        val (b1, t1) = statBox("Files Today")
        val (b2, t2) = statBox("Streamed MB")
        val (b3, t3) = statBox("24/7 Monitors")
        dashFilesTv = t1
        dashDataTv = t2
        dashMonitorsTv = t3
        statsRow.addView(b1)
        statsRow.addView(b2)
        statsRow.addView(b3)
        dashCard.addView(statsRow)
        root.addView(dashCard)

        // 2. Live Progress Card
        val progCard = ThemeSystem.card(ctx, pal)
        progCard.addView(
            ThemeSystem.titleWithHelp(
                ctx,
                pal,
                "RAM Stream Transfer Status",
                "Zero-Storage RAM Pipe",
                "Media chunks are streamed through a bounded RAM buffer directly to Telegram without saving temporary files to phone storage."
            )
        )
        progressLabelTv = TextView(ctx).apply {
            text = "Idle • 0 MB Disk Used"
            setTextColor(pal.success)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, ThemeSystem.dp(ctx, 8))
        }
        progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        progCard.addView(progressLabelTv)
        progCard.addView(progressBar)

        val ctrlRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        ctrlRow.addView(ThemeSystem.chipButton(ctx, "Pause", pal.warning, Color.WHITE, 1f, 6) {
            scope.launch {
                val res = vm.callStateApi("ui_task_control", "pause")
                ThemeSystem.showSnack(root, res.optString("message", "Paused"))
            }
        })
        ctrlRow.addView(ThemeSystem.chipButton(ctx, "Resume", pal.success, Color.WHITE, 1f, 6) {
            scope.launch {
                val res = vm.callStateApi("ui_task_control", "resume")
                ThemeSystem.showSnack(root, res.optString("message", "Resumed"))
            }
        })
        ctrlRow.addView(ThemeSystem.chipButton(ctx, "Stop", pal.danger, Color.WHITE, 1f, 0) {
            scope.launch {
                val res = vm.callStateApi("ui_task_control", "stop")
                ThemeSystem.showSnack(root, res.optString("message", "Stopped"))
            }
        })
        progCard.addView(ctrlRow)
        root.addView(progCard)

        // 3. Target Destination Group Card
        val destCard = ThemeSystem.card(ctx, pal)
        destCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Target Upload Group / Channel"))
        destLabelTv = TextView(ctx).apply {
            text = "Target: Auto-Create New Channel"
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, ThemeSystem.dp(ctx, 8))
        }
        destCard.addView(destLabelTv)

        val destInput = ThemeSystem.inputField(ctx, pal, "Target Group Link / ID / @username")
        destCard.addView(destInput)

        val destRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        destRow.addView(ThemeSystem.chipButton(ctx, "Pick Group", pal.primary, Color.WHITE, 1.2f, 6) {
            scope.launch {
                val res = vm.callChatApi("ui_get_dialogs")
                val arr = res.optJSONObject("data")?.optJSONArray("chats") ?: JSONArray()
                if (arr.length() == 0) {
                    ThemeSystem.showSnack(root, res.optString("message", "No groups found"))
                    return@launch
                }
                val names = Array<CharSequence>(arr.length()) { i -> arr.getJSONObject(i).optString("title") }
                val ids = Array(arr.length()) { i -> arr.getJSONObject(i).optString("id") }
                AlertDialog.Builder(ctx)
                    .setTitle("Select Target Group")
                    .setItems(names) { _, which ->
                        scope.launch {
                            val setRes = vm.callStateApi("ui_set_dest_group", ids[which])
                            ThemeSystem.showSnack(root, setRes.optString("message", "Target updated"))
                            vm.refreshState()
                        }
                    }
                    .show()
            }
        })
        destRow.addView(ThemeSystem.chipButton(ctx, "Set", pal.accent, Color.WHITE, 0.9f, 6) {
            scope.launch {
                val setRes = vm.callStateApi("ui_set_dest_group", destInput.text.toString())
                ThemeSystem.showSnack(root, setRes.optString("message", "Updated"))
                vm.refreshState()
            }
        })
        destRow.addView(ThemeSystem.chipButton(ctx, "Auto-Create", pal.surfaceElevated, pal.textPrimary, 1f, 0) {
            destInput.setText("")
            scope.launch {
                val setRes = vm.callStateApi("ui_set_dest_group", "")
                ThemeSystem.showSnack(root, setRes.optString("message", "Auto-create set"))
                vm.refreshState()
            }
        })
        destCard.addView(destRow)
        root.addView(destCard)

        // 4. Source Link, Mode, Range & Pre-Clone Preview
        val srcCard = ThemeSystem.card(ctx, pal)
        srcCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Clone & 24/7 Monitor Setup"))

        val modeGroup = RadioGroup(ctx).apply { orientation = RadioGroup.VERTICAL }
        val rNoTopic = RadioButton(ctx).apply { text = "Standard Group / Channel"; setTextColor(pal.textPrimary); isChecked = true; id = View.generateViewId() }
        val rOnlyTopic = RadioButton(ctx).apply { text = "Single Forum Topic Only"; setTextColor(pal.textPrimary); id = View.generateViewId() }
        val rAllTopics = RadioButton(ctx).apply { text = "Forum Group With All Topics"; setTextColor(pal.textPrimary); id = View.generateViewId() }
        modeGroup.addView(rNoTopic)
        modeGroup.addView(rOnlyTopic)
        modeGroup.addView(rAllTopics)
        modeGroup.setOnCheckedChangeListener { _, id ->
            selectedMode = when (id) {
                rOnlyTopic.id -> "only_topic"
                rAllTopics.id -> "all_topics"
                else -> "no_topics"
            }
        }
        srcCard.addView(modeGroup)

        val rangeGroup = RadioGroup(ctx).apply { orientation = RadioGroup.HORIZONTAL }
        val rAll = RadioButton(ctx).apply { text = "All"; setTextColor(pal.textPrimary); isChecked = true; id = View.generateViewId() }
        val rBelow = RadioButton(ctx).apply { text = "Link -> End"; setTextColor(pal.textPrimary); id = View.generateViewId() }
        val rAbove = RadioButton(ctx).apply { text = "Start -> Link"; setTextColor(pal.textPrimary); id = View.generateViewId() }
        rangeGroup.addView(rAll)
        rangeGroup.addView(rBelow)
        rangeGroup.addView(rAbove)
        rangeGroup.setOnCheckedChangeListener { _, id ->
            selectedRange = when (id) {
                rBelow.id -> "below"
                rAbove.id -> "above"
                else -> "all"
            }
        }
        srcCard.addView(rangeGroup)

        val linkInp = ThemeSystem.inputField(ctx, pal, "Paste Telegram Link: https://t.me/c/...")
        srcCard.addView(linkInp)

        // Pre-Clone Preview Box (Count, Total MB, ETA, Duplicates Skipped)
        previewCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeSystem.roundedBg(pal.bg, 12, pal.primary, ctx)
            val p = ThemeSystem.dp(ctx, 12)
            setPadding(p, p, p, p)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, ThemeSystem.dp(ctx, 8), 0, ThemeSystem.dp(ctx, 8)) }
        }
        previewBodyTv = TextView(ctx).apply {
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.2f)
        }
        previewCard.addView(previewBodyTv)
        previewCard.addView(ThemeSystem.primaryButton(ctx, "Confirm & Start Transfer", pal.success) {
            if (vault.getBoolean("wifi_only_transfers", false)) {
                ThemeSystem.showSnack(root, "Wi-Fi Only constraint active — ensure Wi-Fi is connected")
            }
            scope.launch {
                val res = vm.callTransferApi("ui_confirm_clone")
                previewCard.visibility = View.GONE
                ThemeSystem.showSnack(root, res.optString("message", "Started"))
                vm.refreshState()
            }
        })
        srcCard.addView(previewCard)

        srcCard.addView(ThemeSystem.primaryButton(ctx, "Scan & Preview Clone (Size & ETA)", pal.primary) {
            ThemeSystem.showSnack(root, "Scanning channel messages...")
            scope.launch {
                val res = vm.callChatApi("ui_scan_clone", selectedMode, selectedRange, linkInp.text.toString())
                if (res.optBoolean("ok")) {
                    val d = res.optJSONObject("data") ?: JSONObject()
                    previewBodyTv.text =
                        "Source: ${d.optString("source_title")}\n" +
                        "Target: ${d.optString("target_title")}\n" +
                        "Range: ${d.optString("range_label")}\n" +
                        "Items Ready: ${d.optInt("total")} (Videos: ${d.optInt("videos")}, Files: ${d.optInt("files")}, Photos: ${d.optInt("photos")})\n" +
                        "Total Size: ${d.optDouble("total_mb")} MB • Est. Time: ${d.optString("eta")}\n" +
                        "Duplicates Skipped: ${d.optInt("skipped")} • Phone Storage Used: 0 MB"
                    previewCard.visibility = View.VISIBLE
                } else {
                    ThemeSystem.showSnack(root, res.optString("message", "Scan failed"))
                }
            }
        })

        val singleRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        singleRow.addView(ThemeSystem.chipButton(ctx, "Single -> TG", pal.accent, Color.WHITE, 1f, 6) {
            scope.launch {
                val res = vm.callTransferApi("ui_single_to_group", linkInp.text.toString(), "")
                ThemeSystem.showSnack(root, res.optString("message", "Done"))
            }
        })
        singleRow.addView(ThemeSystem.chipButton(ctx, "Save Phone", pal.primary, Color.WHITE, 1f, 0) {
            scope.launch {
                val res = vm.callTransferApi("ui_single_download", linkInp.text.toString(), "")
                ThemeSystem.showSnack(root, res.optString("message", "Done"))
            }
        })
        srcCard.addView(singleRow)

        srcCard.addView(ThemeSystem.primaryButton(ctx, "Start 24/7 Live Monitor", Color.parseColor("#7C3AED")) {
            scope.launch {
                val res = vm.callStateApi("ui_add_monitor", selectedMode, selectedRange, linkInp.text.toString())
                ThemeSystem.showSnack(root, res.optString("message", "Monitor added"))
                vm.refreshState()
            }
        })
        root.addView(srcCard)

        // 5. Task Queue & History (with Retry Only Failed)
        val queueCard = ThemeSystem.card(ctx, pal)
        queueCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "Task Queue & History"))
        queueCard.addView(ThemeSystem.primaryButton(ctx, "Cancel All Processes", pal.danger) {
            ThemeSystem.confirmAction(ctx, "Cancel All Processes?", "All active clone tasks and 24/7 monitors will be cancelled.", "Cancel All") {
                scope.launch {
                    val r = vm.callStateApi("ui_cancel_all_processes")
                    ThemeSystem.showSnack(root, r.optString("message", "Cancelled"))
                    vm.refreshState()
                }
            }
        })
        tasksContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        queueCard.addView(tasksContainer)
        queueCard.addView(ThemeSystem.titleWithHelp(ctx, pal, "24/7 Group & Topic Monitors"))
        monitorsContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        queueCard.addView(monitorsContainer)
        root.addView(queueCard)

        return root
    }

    fun bind(snap: UiStateSnapshot) {
        val d = snap.rawJson
        val today = d.optJSONObject("today_stats") ?: JSONObject()
        dashFilesTv.text = today.optInt("files_count", 0).toString()
        dashDataTv.text = "${today.optDouble("total_mb", 0.0)} MB"
        dashMonitorsTv.text = today.optInt("active_monitors", 0).toString()

        progressBar.progress = snap.progressPct
        if (snap.progressDetail.isNotBlank()) {
            progressLabelTv.text = snap.progressDetail
        }

        val dest = d.optJSONObject("dest_chat")
        destLabelTv.text = if (dest != null) {
            "Target: ${dest.optString("title")}"
        } else {
            "Target: Auto-Create New Channel"
        }

        val tasksArr = d.optJSONArray("tasks") ?: JSONArray()
        val sig = tasksArr.toString()
        if (sig != lastTasksSig) {
            lastTasksSig = sig
            tasksContainer.removeAllViews()
            if (tasksArr.length() == 0) {
                tasksContainer.addView(TextView(ctx).apply {
                    text = "No clone tasks yet."
                    setTextColor(pal.textSecondary)
                })
            } else {
                for (i in 0 until tasksArr.length()) {
                    val t = tasksArr.getJSONObject(i)
                    val tid = t.getString("id")
                    val title = t.optString("title")
                    val st = t.optString("status")
                    val copied = t.optInt("copied_count", 0)
                    val total = t.optInt("total_count", 0)
                    val failedArr = t.optJSONArray("failed_ids") ?: JSONArray()

                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = ThemeSystem.roundedBg(pal.bg, 12, pal.stroke, ctx)
                        val p = ThemeSystem.dp(ctx, 12)
                        setPadding(p, p, p, p)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, 0, 0, ThemeSystem.dp(ctx, 8)) }
                    }
                    row.addView(TextView(ctx).apply {
                        text = "$title\nStatus: ${st.uppercase()} ($copied/$total) • Failed: ${failedArr.length()}"
                        setTextColor(pal.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    })
                    if (st == "running" || st == "queued" || st == "paused" || st == "stopped") {
                        row.addView(ThemeSystem.primaryButton(ctx, "Cancel Permanently", pal.danger) {
                            ThemeSystem.confirmAction(ctx, "Cancel This Task?", "This task will be permanently cancelled and will not auto-resume.", "Cancel Permanently") {
                                scope.launch {
                                    val r = vm.callStateApi("ui_cancel_process", "task", tid)
                                    ThemeSystem.showSnack(tasksContainer, r.optString("message", "Cancelled"))
                                    vm.refreshState()
                                }
                            }
                        })
                    }
                    if (failedArr.length() > 0) {
                        row.addView(ThemeSystem.primaryButton(ctx, "Retry Only Failed (${failedArr.length()})", pal.warning) {
                            scope.launch {
                                val r = vm.callTransferApi("ui_retry_failed_task", tid)
                                ThemeSystem.showSnack(tasksContainer, r.optString("message", "Retrying"))
                                vm.refreshState()
                            }
                        })
                    }
                    tasksContainer.addView(row)
                }
            }
        }
        val monitors = d.optJSONArray("monitors") ?: JSONArray()
        monitorsContainer.removeAllViews()
        if (monitors.length() == 0) {
            monitorsContainer.addView(TextView(ctx).apply {
                text = "No active 24/7 monitors."
                setTextColor(pal.textSecondary)
            })
        } else {
            for (i in 0 until monitors.length()) {
                val m = monitors.getJSONObject(i)
                val mkey = m.optString("mkey")
                val mode = m.optString("mode", "no_topics")
                val scopeLabel = when (mode) {
                    "only_topic" -> "TOPIC ONLY • ID " + m.optString("topic_id")
                    "all_topics" -> "GROUP • ALL FORUM TOPICS"
                    else -> "GROUP / CHANNEL • ALL MESSAGES"
                }
                val scanLabel = if (m.optBoolean("backfill_done")) "LIVE 24/7" else "INITIAL SCAN IN PROGRESS"
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ThemeSystem.roundedBg(pal.bg, 10, pal.stroke, ctx)
                    val pad = ThemeSystem.dp(ctx, 10)
                    setPadding(pad, pad, pad, pad)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, ThemeSystem.dp(ctx, 8)) }
                }
                row.addView(TextView(ctx).apply {
                    text = m.optString("source_title") + " -> " + m.optString("dest_title") +
                        "\n" + scopeLabel + "\n" + scanLabel +
                        "\nLast scanned message: " + m.optLong("last_msg_id")
                    setTextColor(pal.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                })
                row.addView(ThemeSystem.primaryButton(ctx, "Cancel Permanently", pal.danger) {
                    ThemeSystem.confirmAction(ctx, "Cancel This Monitor?", "This group/topic monitor will stop permanently.", "Cancel Permanently") {
                        scope.launch {
                            val r = vm.callStateApi("ui_cancel_process", "monitor", mkey)
                            ThemeSystem.showSnack(monitorsContainer, r.optString("message", "Cancelled"))
                            vm.refreshState()
                        }
                    }
                })
                monitorsContainer.addView(row)
            }
        }
    }
}
