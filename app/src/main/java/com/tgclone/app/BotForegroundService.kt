package com.tgclone.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaDrm
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.Settings
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

class BotForegroundService : Service() {

    private val bgExecutor = Executors.newSingleThreadExecutor()

    companion object {
        private const val CHANNEL_ID = "tgclone_24x7_channel"
        private const val NOTIF_ID = 1001
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannelSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val notif = buildForegroundNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            // Prevent crash if OEM restricts FGS start
        }

        bgExecutor.execute {
            initPythonEngineSafe()
        }

        return START_STICKY
    }

    private fun createNotificationChannelSafe() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "TG Clone 24/7 Background Service",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(ch)
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 100, openIntent, piFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("⚡ TG Clone 24/7 Active")
            .setContentText("Background cloning & live monitor running")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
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

    private fun initPythonEngineSafe() {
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
        } catch (_: Throwable) {
        }
    }
}
