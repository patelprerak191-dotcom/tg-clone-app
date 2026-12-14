package com.tgclone.app

import android.app.Application
import android.media.MediaDrm
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

data class UiStateSnapshot(
    val initialized: Boolean = false,
    val licensed: Boolean = false,
    val licenseStatus: String = "Checking license...",
    val planLabel: String = "Free",
    val expiringSoon: Boolean = false,
    val offlineGraceHours: Int = 48,
    val hasApi: Boolean = false,
    val loggedIn: Boolean = false,
    val statusLine: String = "Starting engine...",
    val progressPct: Int = 0,
    val progressDetail: String = "",
    val streamPort: Int = 0,
    val streamToken: String = "",
    val rawJson: JSONObject = JSONObject()
)

class AppViewModel(application: Application) : AndroidViewModel(application), EngineEventListener {

    // P1 2.1: Separate thread pools so long chat loads or file transfers never block UI state or buttons
    val stateDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    val chatDispatcher = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
    val transferDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private val _state = MutableStateFlow(UiStateSnapshot())
    val state: StateFlow<UiStateSnapshot> = _state.asStateFlow()

    var activeTabIndex: Int = 1 // Open directly to Telegram-style Chats on app launch
    var activeChatAccId: String = ""
    var activeChatFilter: String = "all"
    var activeChatFolderId: Int = 0
    var activeOpenChatId: String = ""
    var activeOpenChatTitle: String = ""
    var activeTopicId: Int = 0
    var activeRoomMediaFilter: String = "all"
    var logLevelFilter: String = "ALL"
    private var engineReady = false

    fun getPersistentDeviceId(): String {
        val ctx = getApplication<Application>()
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
        val androidId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        val raw = "$androidId:${Build.BRAND}:${Build.MODEL}:${Build.HARDWARE}"
        val md = MessageDigest.getInstance("SHA-256")
        val hex = md.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
        return "DEV-" + hex.substring(0, 20).uppercase()
    }

    fun getDeviceModelName(): String {
        val brand = Build.BRAND.replaceFirstChar { it.uppercase() }
        return "$brand ${Build.MODEL}".trim()
    }

    fun ensureInitialized() {
        if (engineReady) return
        val ctx = getApplication<Application>()
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(ctx))
        }
        val dbPath = File(ctx.filesDir, "otgram.db").absolutePath
        val tempDir = File(ctx.cacheDir, "temp").absolutePath
        val pubDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "oTgram"
        ).absolutePath

        val apiMod = Python.getInstance().getModule("api")
        apiMod.callAttr(
            "init_engine",
            BuildConfig.TG_API_ID,
            BuildConfig.TG_API_HASH,
            BuildConfig.LICENSE_API_URL,
            BuildConfig.LICENSE_SIGNING_SECRET,
            getPersistentDeviceId(),
            getDeviceModelName(),
            dbPath,
            tempDir,
            pubDir
        )
        apiMod.callAttr("set_state_listener", PyObject.fromJava(this))
        engineReady = true
    }

    override fun onEngineEvent(eventType: String) {
        // Push event from Python engine -> refresh state immediately on stateDispatcher
        refreshState()
    }

    fun refreshState() {
        viewModelScope.launch(stateDispatcher) {
            try {
                ensureInitialized()
                val raw = Python.getInstance().getModule("api").callAttr("ui_get_state", logLevelFilter)?.toString() ?: return@launch
                val root = JSONObject(raw)
                if (!root.optBoolean("ok")) return@launch
                val d = root.optJSONObject("data") ?: return@launch
                val lic = d.optJSONObject("license") ?: JSONObject()

                _state.value = UiStateSnapshot(
                    initialized = true,
                    licensed = d.optBoolean("licensed", false),
                    licenseStatus = lic.optString("status_text", "Locked"),
                    planLabel = lic.optString("plan_label", "Unactivated"),
                    expiringSoon = lic.optBoolean("expiring_soon", false),
                    offlineGraceHours = lic.optInt("offline_grace_hours", 48),
                    hasApi = d.optBoolean("has_api", false),
                    loggedIn = d.optBoolean("logged_in", false),
                    statusLine = d.optString("status", "Ready"),
                    progressPct = d.optInt("progress_pct", 0),
                    progressDetail = d.optString("progress_detail", ""),
                    streamPort = d.optInt("stream_port", 0),
                    streamToken = d.optString("stream_token", ""),
                    rawJson = d
                )
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun callStateApi(func: String, vararg args: Any): JSONObject = withContext(stateDispatcher) {
        executePython(func, *args)
    }

    suspend fun callChatApi(func: String, vararg args: Any): JSONObject = withContext(chatDispatcher) {
        executePython(func, *args)
    }

    suspend fun callTransferApi(func: String, vararg args: Any): JSONObject = withContext(transferDispatcher) {
        executePython(func, *args)
    }

    private fun executePython(func: String, vararg args: Any): JSONObject {
        return try {
            ensureInitialized()
            val res = Python.getInstance().getModule("api").callAttr(func, *args)?.toString()
            if (res.isNullOrBlank()) {
                JSONObject().put("ok", true).put("message", "Done")
            } else {
                JSONObject(res)
            }
        } catch (t: Throwable) {
            JSONObject()
                .put("ok", false)
                .put("code", "BRIDGE_ERROR")
                .put("message", t.message ?: "Unexpected error")
        }
    }

    override fun onCleared() {
        try {
            if (Python.isStarted()) {
                Python.getInstance().getModule("api").callAttr("shutdown_engine")
            }
        } catch (_: Throwable) {
        }
        super.onCleared()
    }
}
