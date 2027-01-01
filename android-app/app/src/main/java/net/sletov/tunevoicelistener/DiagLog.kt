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
    // Cap for diag.log: a long session must not inflate the file to hundreds
    // of MB (observed in the field: 364 MB / 23 h of per-chunk breadcrumbs).
    // Once the cap is passed the file is rotated once to diag.log.1 and a
    // fresh one is started; both are removed on the next launch.
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val ROTATED = "diag.log.1"
    private var file: File? = null
    private var debuggable = false

    // Debug logging switch (Settings → "Debug logging", Prefs.getDebug). When
    // off, log()/vlog() write nothing: neither the file nor logcat. Toggled at
    // runtime from the settings screen; enabling starts a fresh log.
    @Volatile
    private var enabled = false
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        synchronized(lock) {
            if (file != null) return
            debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            enabled = Prefs.getDebug(context)
            val dir = context.getExternalFilesDir(null)
            val f = dir?.let { File(it, "diag.log") }
            file = f
            if (enabled) truncateLocked(dir, f)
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

    /** Called from the settings screen when the debug checkbox is toggled.
     * Enabling starts a fresh log (same semantics as a fresh launch). */
    fun setEnabled(value: Boolean) {
        synchronized(lock) {
            if (enabled == value) return
            enabled = value
            if (value) truncateLocked(file?.parentFile, file)
        }
    }

    /** Caller must hold [lock]: fresh diag.log (and drop the rotated one). */
    private fun truncateLocked(dir: File?, f: File?) {
        try {
            f?.writeText("") // fresh log per launch / per enable
            dir?.let { File(it, ROTATED) }?.delete()
        } catch (_: Throwable) {
        }
    }

    fun log(msg: String) {
        if (!enabled) return // debug logging off: write nothing
        val f = file ?: return
        val line = try {
            synchronized(lock) { fmt.format(Date()) + " " + msg }
        } catch (_: Throwable) {
            msg
        }
        Log.i(TAG, line)
        try {
            synchronized(lock) {
                if (f.length() > MAX_BYTES) rotateLocked(f)
                f.appendText(line + "\n")
            }
        } catch (_: Throwable) {
        }
    }

    /** Caller must hold [lock]: move the full log to diag.log.1, start fresh. */
    private fun rotateLocked(f: File) {
        try {
            val old = File(f.parentFile, ROTATED)
            old.delete()
            if (f.renameTo(old)) return // appendText() below creates a fresh file
        } catch (_: Throwable) {
        }
        // rotation failed (odd filesystem): truncate instead of growing past the cap
        f.writeText("")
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
