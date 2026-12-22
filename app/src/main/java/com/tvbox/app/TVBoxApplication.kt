package com.tvbox.app

import android.app.Application
import android.content.Context
import android.util.Log
import com.tvbox.app.data.PosterImageNetwork
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class TVBoxApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        installCrashHandler(base)
        writeStartupStage(base, "Application.attachBaseContext completed")
    }

    override fun onCreate() {
        writeStartupStage(this, "Application.onCreate entered")
        super.onCreate()
        PosterImageNetwork.install(this)
        writeStartupStage(this, "Application.onCreate completed")
    }

    private fun installCrashHandler(context: Context) {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val stack = StringWriter().also { writer ->
                    error.printStackTrace(PrintWriter(writer))
                }.toString()
                val stage = runCatching {
                    File(context.filesDir, STARTUP_STAGE_FILE).takeIf { it.isFile }?.readText()
                }.getOrNull().orEmpty()
                File(context.filesDir, CRASH_REPORT_FILE).writeText(
                    "Diagnostic build: API 24 startup investigation\n" +
                        "Last startup stage: $stage\n" +
                        "Thread: ${thread.name}\n" +
                        "Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\n" +
                        "App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n\n" +
                        stack,
                )
            }.onFailure { Log.e("TVBoxCrash", "Unable to save crash report", it) }
            if (previousHandler != null) previousHandler.uncaughtException(thread, error)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    companion object {
        private const val CRASH_REPORT_FILE = "tvbox_last_crash.txt"
        private const val STARTUP_STAGE_FILE = "tvbox_startup_stage.txt"

        private fun writeStartupStage(context: Context, stage: String) {
            runCatching { File(context.filesDir, STARTUP_STAGE_FILE).writeText(stage) }
                .onFailure { Log.e("TVBoxCrash", "Unable to save startup stage", it) }
        }
    }
}
