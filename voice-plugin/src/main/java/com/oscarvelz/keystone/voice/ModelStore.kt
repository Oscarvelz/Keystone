// SPDX-License-Identifier: GPL-3.0-only
package com.oscarvelz.keystone.voice

import android.content.Context
import com.leanbitlab.leantype.voice.ModelState
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * The Parakeet model lives as plain files on disk, never inside the APK:
 * filesDir/models/parakeet/{encoder,decoder,joiner}(.int8).onnx + tokens.txt
 * A model bundle is imported as a .zip of those files (or a single file,
 * stored as model.bin for manual placement).
 */
object ModelStore {
    private val ONNX_GROUPS = listOf("encoder", "decoder", "joiner")
    const val TOKENS = "tokens.txt"

    fun modelDir(context: Context): File =
        File(context.filesDir, "models/parakeet").apply { mkdirs() }

    private fun findOnnx(dir: File, base: String): File? =
        listOf("$base.int8.onnx", "$base.onnx").map { File(dir, it) }.firstOrNull { it.exists() && it.length() > 0 }

    fun missingFiles(dir: File): List<String> {
        val missing = mutableListOf<String>()
        for (base in ONNX_GROUPS) if (findOnnx(dir, base) == null) missing.add("$base(.int8).onnx")
        if (!File(dir, TOKENS).exists()) missing.add(TOKENS)
        return missing
    }

    fun state(context: Context): Int {
        val missing = missingFiles(modelDir(context))
        return if (missing.isEmpty()) ModelState.STATE_READY else ModelState.STATE_MISSING
    }

    fun stateMessage(context: Context): String? {
        val missing = missingFiles(modelDir(context))
        return if (missing.isEmpty()) null else "Missing model files: ${missing.joinToString(", ")}"
    }

    data class ModelFiles(val encoder: File, val decoder: File, val joiner: File, val tokens: File)

    fun files(context: Context): ModelFiles? {
        val dir = modelDir(context)
        val enc = findOnnx(dir, "encoder") ?: return null
        val dec = findOnnx(dir, "decoder") ?: return null
        val joi = findOnnx(dir, "joiner") ?: return null
        val tok = File(dir, TOKENS)
        if (!tok.exists()) return null
        return ModelFiles(enc, dec, joi, tok)
    }

    /** Imports a bundle: a zip is extracted flat into the model dir; anything else is stored as model.bin. */
    fun importStream(context: Context, input: InputStream) {
        val dir = modelDir(context)
        val buffered = input.buffered()
        buffered.mark(4)
        val magic = ByteArray(2)
        val read = buffered.read(magic)
        buffered.reset()
        if (read == 2 && magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()) {
            Journal.log(context, "model import: started")
            ZipInputStream(buffered).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.substringAfterLast('/')
                    if (!entry.isDirectory && name.isNotEmpty()) {
                        val target = File(dir, name)
                        target.outputStream().use { out -> zip.copyTo(out) }
                        Journal.log(context, "model import: $name (${target.length()} bytes)")
                    }
                    entry = zip.nextEntry
                }
            }
            // A finished import stamps a new generation: a service that
            // already holds the previous model in memory sees the stamp and
            // reloads, instead of dictating with the old weights in silence.
            File(dir, GENERATION_FILE).writeText(System.currentTimeMillis().toString())
            Journal.log(context, "model import: done (${identity(context)})")
        } else {
            File(dir, "model.bin").outputStream().use { out -> buffered.copyTo(out) }
            Journal.log(context, "model import: stored as model.bin (not a zip)")
        }
    }

    private const val GENERATION_FILE = "model-generation.txt"

    /** The stamp of the last finished import, 0 when none was recorded. */
    fun generation(context: Context): Long {
        val file = File(modelDir(context), GENERATION_FILE)
        return try {
            if (file.exists()) file.readText().trim().toLongOrNull() ?: 0L else 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * Which model is on disk, named by its encoder's exact size: the two
     * packages in circulation differ there and nowhere else so plainly.
     */
    fun identity(context: Context): String {
        val encoder = files(context)?.encoder ?: return "no model"
        return when (encoder.length()) {
            652282395L -> "Parakeet Ultra"
            653312901L -> "Parakeet v3 (base)"
            else -> "encoder of ${encoder.length()} bytes"
        }
    }

    fun deleteAll(context: Context) {
        modelDir(context).listFiles()?.forEach { it.delete() }
    }
}
