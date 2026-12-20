// SPDX-License-Identifier: GPL-3.0-only
package com.oscarvelz.keystone.voice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        layout.addView(title)
        layout.addView(status)
        layout.addView(importButton)
        setContentView(layout)
        refreshStatus()
    }

    private fun refreshStatus() {
        val state = ModelStore.state(this)
        status.text = if (state == ModelState.STATE_READY) {
            "Model installed and ready.\n\nDictation runs on this phone with Parakeet through sherpa-onnx. No network, no account."
        } else {
            "Model not installed yet.\n\n${ModelStore.stateMessage(this) ?: ""}\n\nImport the Parakeet model bundle to enable dictation."
        }
    }

    @Deprecated("Kept simple on purpose for this small utility screen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_IMPORT && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val input: InputStream? = contentResolver.openInputStream(uri)
            if (input != null) {
                input.use { ModelStore.importStream(this, it) }
            }
            refreshStatus()
        }
    }

    companion object {
        private const val REQUEST_IMPORT = 41
    }
}
