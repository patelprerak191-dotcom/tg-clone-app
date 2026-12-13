package com.tgclone.app

import android.content.Context
import android.os.Environment
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File

class CloneWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {
    override fun doWork(): Result {
        return try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(applicationContext))
            }
            val dbPath = File(applicationContext.filesDir, "otgram.db").absolutePath
            val tempDir = File(applicationContext.cacheDir, "temp").absolutePath
            val pubDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "oTgram"
            ).absolutePath

            val py = Python.getInstance().getModule("api")
            py.callAttr(
                "init_engine",
                BuildConfig.TG_API_ID,
                BuildConfig.TG_API_HASH,
                BuildConfig.LICENSE_API_URL,
                BuildConfig.LICENSE_SIGNING_SECRET,
                "BG-WORKER",
                "Android WorkManager",
                dbPath,
                tempDir,
                pubDir
            )
            py.callAttr("ui_task_control", "resume")
            Result.success()
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}
