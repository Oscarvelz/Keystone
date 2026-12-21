// SPDX-License-Identifier: GPL-3.0-only
package com.oscarvelz.keystone.voice

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A tiny on-device journal for the voice plugin: engine steps and uncaught
 * exceptions land in a file the plugin's own screen shows, so a failure on
 * the phone can be read (and photographed) instead of guessed at.
 */
object Journal {
    private const val FILE = "voice-journal.txt"
    private const val MAX_CHARS = 6000

    @Synchronized
    fun log(context: Context, message: String) {
        try {
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val file = File(context.filesDir, FILE)
            file.appendText("$stamp  $message\n")
            val text = file.readText()
            if (text.length > MAX_CHARS) {
                file.writeText(text.takeLast(MAX_CHARS))
            }
        } catch (_: Exception) {
        }
    }

    fun read(context: Context): String = try {
        File(context.filesDir, FILE).takeIf { it.exists() }?.readText()?.trim().orEmpty()
    } catch (_: Exception) {
        ""
    }

    /** Records uncaught exceptions in the journal before the process dies. */
    fun installCrashRecorder(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val trace = error.stackTraceToString().take(1800)
                log(app, "UNCAUGHT in ${thread.name}: $trace")
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
