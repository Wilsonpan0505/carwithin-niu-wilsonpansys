package com.example.carwithin

import android.app.Application
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CarWithinApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.ROOT).format(Date())
                crashFile(this).writeText(
                    buildString {
                        appendLine("CarWithin ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        appendLine(timestamp)
                        appendLine("Thread: ${thread.name}")
                        appendLine()
                        append(error.stackTraceToString())
                    },
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    companion object {
        private fun crashFile(context: android.content.Context): File =
            File(context.filesDir, "last-crash.txt")

        fun readCrash(context: android.content.Context): String? =
            crashFile(context).takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }

        fun clearCrash(context: android.content.Context) {
            crashFile(context).delete()
        }
    }
}
