package com.dublive.live

import android.app.Application
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.0.55: crash-to-file logger. The v1.0.54 startup crash reached us
 * with no logcat, so diagnosis had to be static. Any uncaught
 * exception is now written to files/laglog/crash.txt (the folder the
 * FileProvider already exposes for the lag log) before the default
 * handler runs, so the next failure can be read off the phone.
 * Logging itself must never throw.
 */
class DubLiveApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val dir = File(filesDir, "laglog").apply { mkdirs() }
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                File(dir, "crash.txt").appendText(
                    "\n=== $stamp thread=${thread.name} ===\n$sw\n"
                )
            } catch (e: Exception) {
                Log.e("DubLiveApplication", "crash log write failed", e)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
