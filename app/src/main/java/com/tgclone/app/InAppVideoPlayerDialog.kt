package com.tgclone.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.*

object InAppVideoPlayerDialog {

    private fun pill(hex: String): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = 18f
        }
    }

    private fun fmtTime(ms: Int): String {
        val totalSec = (ms.coerceAtLeast(0)) / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    fun show(
        activity: Activity,
        streamUrl: String,
        title: String,
        onSendTg: () -> Unit,
        onSavePhone: () -> Unit
    ) {
        val uiHandler = Handler(Looper.getMainLooper())
        var mediaPlayerRef: MediaPlayer? = null
        var isUserSeeking = false
        var isFillMode = false
        var isLandscape = false
        val speeds = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
        var speedIdx = 0

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(16, 12, 16, 16)
        }

        // Video Stage
        val stage = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                640
            )
        }

        val videoView = VideoView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }

        val bufferBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val spinner = ProgressBar(activity)
        val bufferLabel = TextView(activity).apply {
            text = "⚡ Buffering RAM stream..."
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            setPadding(0, 8, 0, 0)
        }
        bufferBox.addView(spinner)
        bufferBox.addView(bufferLabel)

        stage.addView(videoView)
        stage.addView(bufferBox)
        root.addView(stage)

        // SeekBar + Time Counter Row
        val seekRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4, 12, 4, 4)
        }
        val timeCurrView = TextView(activity).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        val seekBar = SeekBar(activity).apply {
            max = 1000
            progress = 0
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(10, 0, 10, 0)
            }
        }
        val timeTotalView = TextView(activity).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        seekRow.addView(timeCurrView)
        seekRow.addView(seekBar)
        seekRow.addView(timeTotalView)
        root.addView(seekRow)

        // Transport Controls Row: -10s | Play/Pause | +10s | Speed | Fit/Fill | Rotate
        fun ctrlBtn(label: String, bgHex: String, weight: Float = 1f, mr: Int = 6, onClick: (Button) -> Unit): Button {
            return Button(activity).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                background = pill(bgHex)
                setPadding(6, 12, 6, 12)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                    setMargins(0, 4, mr, 4)
                }
                setOnClickListener { onClick(this) }
            }
        }

        lateinit var playPauseBtn: Button
        val ctrlRow1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ctrlRow1.addView(ctrlBtn("⏪ -10s", "#1E293B", 1f, 6) {
            try {
                val target = (videoView.currentPosition - 10_000).coerceAtLeast(0)
                videoView.seekTo(target)
            } catch (_: Throwable) {
            }
        })
        playPauseBtn = ctrlBtn("⏸️ Pause", "#2563EB", 1.15f, 6) { btn ->
            try {
                if (videoView.isPlaying) {
                    videoView.pause()
                    btn.text = "▶️ Play"
                } else {
                    videoView.start()
                    btn.text = "⏸️ Pause"
                }
            } catch (_: Throwable) {
            }
        }
        ctrlRow1.addView(playPauseBtn)
        ctrlRow1.addView(ctrlBtn("⏩ +10s", "#1E293B", 1f, 6) {
            try {
                val dur = videoView.duration
                val target = if (dur > 0) (videoView.currentPosition + 10_000).coerceAtMost(dur) else videoView.currentPosition + 10_000
                videoView.seekTo(target)
            } catch (_: Throwable) {
            }
        })
        ctrlRow1.addView(ctrlBtn("⚡ 1.0x", "#7C3AED", 0.95f, 0) { btn ->
            speedIdx = (speedIdx + 1) % speeds.size
            val spd = speeds[speedIdx]
            btn.text = "⚡ ${spd}x"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    val mp = mediaPlayerRef
                    if (mp != null) {
                        val params: PlaybackParams = mp.playbackParams
                        params.speed = spd
                        mp.playbackParams = params
                    }
                } catch (_: Throwable) {
                    Toast.makeText(activity, "Speed ${spd}x not supported on this stream", Toast.LENGTH_SHORT).show()
                }
            }
        })
        root.addView(ctrlRow1)

        // Row 2: Fit/Fill | Fullscreen Rotate | External Player (MX/VLC) | Send TG | Save
        val ctrlRow2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ctrlRow2.addView(ctrlBtn("📐 Fit", "#334155", 0.85f, 6) { btn ->
            isFillMode = !isFillMode
            btn.text = if (isFillMode) "🔍 Fill" else "📐 Fit"
            try {
                mediaPlayerRef?.setVideoScalingMode(
                    if (isFillMode) MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                    else MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT
                )
            } catch (_: Throwable) {
            }
        })
        ctrlRow2.addView(ctrlBtn("🔄 Rotate", "#334155", 0.95f, 6) {
            isLandscape = !isLandscape
            activity.requestedOrientation = if (isLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        })
        ctrlRow2.addView(ctrlBtn("🎬 MX/VLC", "#0284C7", 1.05f, 6) {
            try {
                videoView.pause()
                playPauseBtn.text = "▶️ Play"
                val extIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(streamUrl), "video/*")
                    putExtra("title", title)
                }
                activity.startActivity(Intent.createChooser(extIntent, "Open Video With"))
            } catch (e: Exception) {
                Toast.makeText(activity, "No external video player found", Toast.LENGTH_SHORT).show()
            }
        })
        ctrlRow2.addView(ctrlBtn("⚡ TG", "#10B981", 0.85f, 6) {
            onSendTg()
        })
        ctrlRow2.addView(ctrlBtn("⬇️ Save", "#059669", 0.85f, 0) {
            onSavePhone()
        })
        root.addView(ctrlRow2)

        val progressTick = object : Runnable {
            override fun run() {
                try {
                    val dur = videoView.duration
                    val pos = videoView.currentPosition
                    if (dur > 0) {
                        timeTotalView.text = fmtTime(dur)
                        if (!isUserSeeking) {
                            timeCurrView.text = fmtTime(pos)
                            seekBar.progress = ((pos.toLong() * 1000L) / dur.toLong()).toInt().coerceIn(0, 1000)
                        }
                    }
                } catch (_: Throwable) {
                }
                uiHandler.postDelayed(this, 500)
            }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = videoView.duration
                    if (dur > 0) {
                        val targetMs = ((dur.toLong() * progress.toLong()) / 1000L).toInt()
                        timeCurrView.text = fmtTime(targetMs)
                    }
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isUserSeeking = false
                try {
                    val dur = videoView.duration
                    if (dur > 0 && sb != null) {
                        val targetMs = ((dur.toLong() * sb.progress.toLong()) / 1000L).toInt()
                        videoView.seekTo(targetMs)
                    }
                } catch (_: Throwable) {
                }
            }
        })

        videoView.setOnPreparedListener { mp ->
            mediaPlayerRef = mp
            bufferBox.visibility = View.GONE
            playPauseBtn.text = "⏸️ Pause"
            mp.start()
            uiHandler.post(progressTick)
        }

        videoView.setOnCompletionListener {
            playPauseBtn.text = "▶️ Replay"
        }

        videoView.setOnInfoListener { _, what, _ ->
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                bufferLabel.text = "⚡ Buffering..."
                bufferBox.visibility = View.VISIBLE
            } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                bufferBox.visibility = View.GONE
            }
            false
        }

        videoView.setOnErrorListener { _, what, extra ->
            bufferBox.visibility = View.GONE
            Toast.makeText(
                activity,
                "⚠️ Built-in codec issue ($what/$extra). Tap '🎬 MX/VLC' or '⬇️ Save'!",
                Toast.LENGTH_LONG
            ).show()
            true
        }

        fun cleanupPlayer() {
            uiHandler.removeCallbacks(progressTick)
            try {
                videoView.stopPlayback()
            } catch (_: Throwable) {
            }
            if (isLandscape) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }

        val dlg = AlertDialog.Builder(activity)
            .setTitle("🎬 $title")
            .setView(root)
            .setPositiveButton("Close") { d, _ ->
                cleanupPlayer()
                d.dismiss()
            }
            .setOnDismissListener {
                cleanupPlayer()
            }
            .create()
        dlg.show()
        videoView.setVideoURI(Uri.parse(streamUrl))
    }
}
