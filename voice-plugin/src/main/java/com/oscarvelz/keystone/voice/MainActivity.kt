// SPDX-License-Identifier: GPL-3.0-only
package com.oscarvelz.keystone.voice

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.leanbitlab.leantype.voice.ModelState
import java.io.InputStream

/**
 * Minimal face of the plugin: shows whether the Parakeet model is installed
 * and lets the user import a model bundle (.zip with encoder/decoder/joiner
 * .onnx files and tokens.txt). The keyboard itself needs no interaction here.
 */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var journal: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Journal.installCrashRecorder(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        val title = TextView(this).apply {
            text = "Keystone Voice"
            textSize = 22f
        }
        status = TextView(this).apply { textSize = 16f }
        val importButton = Button(this).apply {
            text = "Import Parakeet model (.zip)"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_IMPORT)
            }
        }
        journal = TextView(this).apply { textSize = 11f }
        layout.addView(title)
        layout.addView(status)
        layout.addView(importButton)
        layout.addView(journal)
        // The whole face scrolls: the journal grows to its cap and a plain
        // layout left the screen looking frozen, impossible to scroll
        // (Oscar's catch of 2026-12-21, twice mistaken for a hang).
        setContentView(ScrollView(this).apply { addView(layout) })
        // Background dictation records from THIS app, so the microphone
        // permission must be granted here, not only in the keyboard.
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        // The whole face refreshes on return, not only the journal: after
        // granting the microphone permission in Settings, the status line
        // kept saying it was missing until the app was recreated (Oscar's
        // catch of 2026-12-24).
        if (::journal.isInitialized) refreshStatus()
    }

    private fun refreshJournal() {
        // Only the tail is shown: the last steps are what a diagnosis reads,
        // and the file keeps the rest up to its own cap.
        val text = Journal.read(this)
        val tail = text.lines().takeLast(45).joinToString("\n")
        journal.text = if (text.isEmpty()) "" else "\nEngine journal (last steps):\n$tail"
    }

    private fun refreshStatus() {
        if (::journal.isInitialized) refreshJournal()
        val state = ModelStore.state(this)
        val micNote = if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            "\n\nMicrophone permission is not granted to this app yet: background dictation cannot record until it is."
        } else {
            ""
        }
        status.text = if (state == ModelState.STATE_READY) {
            "Model installed and ready: ${ModelStore.identity(this)}.\n\nDictation runs on this phone with Parakeet through sherpa-onnx. No network, no account.$micNote"
        } else {
            "Model not installed yet.\n\n${ModelStore.stateMessage(this) ?: ""}\n\nImport the Parakeet model bundle to enable dictation.$micNote"
        }
    }

    @Deprecated("Kept simple on purpose for this small utility screen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_IMPORT && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            // The bundle is ~670 MB uncompressed: extracting it on the UI
            // thread left the screen black and silent, with no word on
            // whether the model had landed (Oscar's report of 2026-12-24).
            // It runs on its own thread now, and the face says so.
            status.text = "Importing the model package. This takes a moment; keep this app open."
            val appContext = applicationContext
            kotlin.concurrent.thread(name = "keystone-model-import") {
                try {
                    val input: InputStream? = contentResolver.openInputStream(uri)
                    if (input != null) {
                        input.use { ModelStore.importStream(appContext, it) }
                    }
                } catch (e: Exception) {
                    Journal.log(appContext, "model import: FAILED ${e.message}")
                }
                runOnUiThread { refreshStatus() }
            }
        }
    }

    companion object {
        private const val REQUEST_IMPORT = 41
        private const val REQUEST_PERMISSIONS = 42
    }
}
