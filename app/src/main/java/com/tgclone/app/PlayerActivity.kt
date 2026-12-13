package com.tgclone.app

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.chaquo.python.Python

class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var topOverlay: LinearLayout
    private lateinit var errorCard: LinearLayout
    private lateinit var errorText: TextView

    private var streamUrl = ""
    private var streamToken = ""
    private var videoTitle = ""
    private var mediaKey = ""
    private var resumePosMs = 0L
    private val speeds = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 0.5f, 0.75f)
    private var speedIndex = 0
    private var isLandscape = false

    private val saveHandler = Handler(Looper.getMainLooper())
    private val savePositionTick = object : Runnable {
        override fun run() {
            saveCurrentPosition()
            saveHandler.postDelayed(this, 4000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        streamUrl = intent.getStringExtra("stream_url") ?: ""
        streamToken = intent.getStringExtra("stream_token") ?: ""
        videoTitle = intent.getStringExtra("title") ?: "Video Stream"
        mediaKey = intent.getStringExtra("media_key") ?: ""
        resumePosMs = intent.getLongExtra("resume_ms", 0L)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        }
        root.addView(playerView)

        // Double-tap left/right for -10s / +10s seek
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val p = player ?: return false
                val halfWidth = playerView.width / 2f
                if (e.x < halfWidth) {
                    p.seekTo((p.currentPosition - 10_000).coerceAtLeast(0))
                    Toast.makeText(this@PlayerActivity, "-10s", Toast.LENGTH_SHORT).show()
                } else {
                    p.seekTo(p.currentPosition + 10_000)
                    Toast.makeText(this@PlayerActivity, "+10s", Toast.LENGTH_SHORT).show()
                }
                return true
            }
        })
        playerView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            false
        }

        // Top Bar Overlay: Back | Title | Speed (0.5x..2.0x) | Rotate | PiP
        topOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#99000000"))
            val p = ThemeSystem.dp(this@PlayerActivity, 10)
            setPadding(p, ThemeSystem.dp(this@PlayerActivity, 28), p, p)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val backBtn = Button(this).apply {
            text = "Back"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = ThemeSystem.roundedBg(Color.parseColor("#334155"), 10, null, this@PlayerActivity)
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = videoTitle
            setTextColor(Color.WHITE)
            maxLines = 1
            setPadding(ThemeSystem.dp(this@PlayerActivity, 12), 0, ThemeSystem.dp(this@PlayerActivity, 8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val speedBtn = Button(this).apply {
            text = "1.0x"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = ThemeSystem.roundedBg(Color.parseColor("#7C3AED"), 10, null, this@PlayerActivity)
            setOnClickListener {
                speedIndex = (speedIndex + 1) % speeds.size
                val spd = speeds[speedIndex]
                text = "${spd}x"
                player?.playbackParameters = PlaybackParameters(spd)
            }
        }
        val rotateBtn = Button(this).apply {
            text = "Rotate"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = ThemeSystem.roundedBg(Color.parseColor("#1E293B"), 10, null, this@PlayerActivity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(ThemeSystem.dp(this@PlayerActivity, 6), 0, 0, 0) }
            setOnClickListener {
                isLandscape = !isLandscape
                requestedOrientation = if (isLandscape) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
            }
        }
        val pipBtn = Button(this).apply {
            text = "PiP"
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = ThemeSystem.roundedBg(Color.parseColor("#0284C7"), 10, null, this@PlayerActivity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(ThemeSystem.dp(this@PlayerActivity, 6), 0, 0, 0) }
            setOnClickListener { enterPipIfSupported() }
        }

        topOverlay.addView(backBtn)
        topOverlay.addView(titleTv)
        topOverlay.addView(speedBtn)
        topOverlay.addView(rotateBtn)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            topOverlay.addView(pipBtn)
        }
        root.addView(topOverlay)

        // Error Card with Retry Button
        errorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC0B1120"))
            val pad = ThemeSystem.dp(this@PlayerActivity, 24)
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        errorText = TextView(this).apply {
            text = "Stream interrupted"
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, ThemeSystem.dp(this@PlayerActivity, 12))
        }
        val retryBtn = Button(this).apply {
            text = "Retry Stream"
            setTextColor(Color.WHITE)
            background = ThemeSystem.roundedBg(Color.parseColor("#2563EB"), 10, null, this@PlayerActivity)
            setOnClickListener {
                errorCard.visibility = View.GONE
                initExoPlayer()
            }
        }
        errorCard.addView(errorText)
        errorCard.addView(retryBtn)
        root.addView(errorCard)

        setContentView(root)
        initExoPlayer()
    }

    private fun initExoPlayer() {
        releasePlayer()
        // P0 1.5: Pass authenticated X-Stream-Token header on every HTTP Range request
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(mapOf("X-Stream-Token" to streamToken))

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()

        player = exo
        playerView.player = exo

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                errorText.text = "Playback error: ${error.errorCodeName}"
                errorCard.visibility = View.VISIBLE
            }
        })

        val item = MediaItem.fromUri(Uri.parse(streamUrl))
        exo.setMediaItem(item)
        if (resumePosMs > 2000L) {
            exo.seekTo(resumePosMs)
        }
        exo.prepare()
        exo.playWhenReady = true
        saveHandler.post(savePositionTick)
    }

    private fun enterPipIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        topOverlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        playerView.useController = !isInPictureInPictureMode
    }

    private fun saveCurrentPosition() {
        val p = player ?: return
        if (mediaKey.isBlank()) return
        val pos = p.currentPosition
        val dur = p.duration
        if (pos > 0 && dur > 0) {
            Thread {
                try {
                    if (Python.isStarted()) {
                        Python.getInstance().getModule("api").callAttr("ui_save_playback_pos", mediaKey, pos, dur)
                    }
                } catch (_: Throwable) {
                }
            }.start()
        }
    }

    private fun releasePlayer() {
        saveHandler.removeCallbacks(savePositionTick)
        saveCurrentPosition()
        player?.release()
        player = null
    }

    override fun onStop() {
        super.onStop()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) {
            player?.pause()
            saveCurrentPosition()
        }
    }

    override fun onDestroy() {
        releasePlayer()
        super.onDestroy()
    }
}
