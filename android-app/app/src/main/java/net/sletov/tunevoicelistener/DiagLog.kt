package net.sletov.tunevoicelistener

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * File-based diagnostics for devices where logcat is not available to adb
 * (e.g. Flyme 7 / Android 7, which filters all app logs). Breadcrumbs and
 * uncaught-exception traces are appended to <external files dir>/diag.log so
 * they can be pulled with `adb exec-out run-as <pkg> cat ...`.
 */
object DiagLog {
    private const val TAG = "TuneVoiceListener"
    private var file: File? = null
    private var debuggable = false
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        synchronized(lock) {
            if (file != null) return
            debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val f = context.getExternalFilesDir(null)?.let { File(it, "diag.log") }
            file = f
            try {
                f?.writeText("") // fresh log per launch
            } catch (_: Throwable) {
            }
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                log("UNCAUGHT on '${t.name}':\n${Log.getStackTraceString(e)}")
                try {
                    prev?.uncaughtException(t, e)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun log(msg: String) {
        val f = file ?: return
        val line = try {
            synchronized(lock) { fmt.format(Date()) + " " + msg }
        } catch (_: Throwable) {
            msg
        }
        Log.i(TAG, line)
        try {
            synchronized(lock) { f.appendText(line + "\n") }
        } catch (_: Throwable) {
        }
    }

    /** High-frequency breadcrumbs; only written in debuggable builds. */
    fun vlog(msg: String) {
        if (debuggable) log(msg)
    }
}

class GigaamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        DiagLog.log("app onCreate sdk=${Build.VERSION.SDK_INT} rel=${Build.VERSION.RELEASE} model=${Build.MODEL}")
    }
}
