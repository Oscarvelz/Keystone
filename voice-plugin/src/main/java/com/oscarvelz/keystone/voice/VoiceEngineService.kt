// SPDX-License-Identifier: GPL-3.0-only
package com.oscarvelz.keystone.voice

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.leanbitlab.leantype.voice.IVoiceCallback
import com.leanbitlab.leantype.voice.IVoiceEngine
import com.leanbitlab.leantype.voice.ModelImportRequest
import com.leanbitlab.leantype.voice.ModelState
import com.leanbitlab.leantype.voice.VoiceConstants
import com.leanbitlab.leantype.voice.VoiceEngineInfo
import com.leanbitlab.leantype.voice.VoiceSessionConfig
import java.io.FileInputStream
import kotlin.concurrent.thread

/**
 * Keystone's voice engine: Parakeet (NeMo transducer, the Ultra/v3 family)
 * running on device through sherpa-onnx. The keyboard records and streams
 * PCM16 through a pipe; this service transcribes it. No network, no account.
 *
 * Engine slot: the keyboard asks for VoiceConstants.ENGINE_WHISPER (the base's
 * only offline slot). This plugin answers that slot with Parakeet inside;
 * getInfo() names the real engine so nothing is hidden.
 */
class VoiceEngineService : Service() {

    @Volatile private var recognizer: OfflineRecognizer? = null
    @Volatile private var lastError: String? = null
    @Volatile private var stopRequested = false
    @Volatile private var cancelRequested = false
    @Volatile private var sessionRunning = false

    private val binder = object : IVoiceEngine.Stub() {

        override fun getInfo(): VoiceEngineInfo = VoiceEngineInfo(
            VoiceConstants.VOICE_CONTRACT_VERSION,
            "keystone.voice.parakeet",
            "Keystone Voice - Parakeet (sherpa-onnx)",
            false, // supportsVosk
            true,  // supportsWhisper: fills the base's offline engine slot
            false  // supportsHybrid
        )

        override fun getModelState(engineType: String): ModelState {
            if (sessionRunning && recognizer == null) {
                return ModelState(engineType, ModelState.STATE_LOADING, null)
            }
            val state = ModelStore.state(this@VoiceEngineService)
            return if (state == ModelState.STATE_READY) {
                ModelState(engineType, ModelState.STATE_READY, null)
            } else if (lastError != null) {
                ModelState(engineType, ModelState.STATE_ERROR, lastError)
            } else {
                ModelState(engineType, state, ModelStore.stateMessage(this@VoiceEngineService))
            }
        }

        override fun importModel(request: ModelImportRequest) {
            try {
                releaseRecognizer()
                val pfd = request.file
                FileInputStream(pfd.fileDescriptor).use { input ->
                    ModelStore.importStream(this@VoiceEngineService, input)
                }
                pfd.close()
                lastError = null
            } catch (e: Exception) {
                Log.e(TAG, "importModel failed", e)
                lastError = "Import failed: ${e.message}"
            }
        }

        override fun unloadModel(engineType: String) = releaseRecognizer()

        override fun deleteModel(engineType: String) {
            releaseRecognizer()
            ModelStore.deleteAll(this@VoiceEngineService)
        }

        override fun startSession(config: VoiceSessionConfig, audioInput: ParcelFileDescriptor, callback: IVoiceCallback) {
            if (sessionRunning) {
                callback.onError(VoiceConstants.VOICE_ERROR_UNKNOWN, "A session is already running")
                return
            }
            stopRequested = false
            cancelRequested = false
            sessionRunning = true
            thread(name = "keystone-voice-session") {
                runSession(config, audioInput, callback)
            }
        }

        override fun stopSession() {
            stopRequested = true
        }

        override fun cancelSession() {
            cancelRequested = true
            stopRequested = true
        }

        override fun release() = releaseRecognizer()
    }

    override fun onCreate() {
        super.onCreate()
        Journal.installCrashRecorder(this)
        Journal.log(this, "service created")
    }

    override fun onBind(intent: Intent?): IBinder {
        Journal.log(this, "service bound")
        return binder
    }

    private fun releaseRecognizer() {
        synchronized(this) {
            try { recognizer?.release() } catch (_: Exception) { }
            recognizer = null
        }
    }

    private fun ensureRecognizer(threads: Int): OfflineRecognizer? {
        recognizer?.let { return it }
        synchronized(this) {
            recognizer?.let { return it }
            val files = ModelStore.files(this) ?: run {
                lastError = ModelStore.stateMessage(this)
                return null
            }
            Journal.log(this, "engine init: start (threads=$threads)")
            return try {
                val config = OfflineRecognizerConfig(
                    // Parakeet (NeMo FastConformer) reads 128-dim log-mel
                    // features; 80 is Whisper's size and crashes the encoder.
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 128),
                    modelConfig = OfflineModelConfig(
                        transducer = OfflineTransducerModelConfig(
                            encoder = files.encoder.absolutePath,
                            decoder = files.decoder.absolutePath,
                            joiner = files.joiner.absolutePath
                        ),
                        tokens = files.tokens.absolutePath,
                        numThreads = threads.coerceIn(1, 8),
                        debug = false,
                        modelType = "nemo_transducer"
                    ),
                    decodingMethod = "greedy_search"
                )
                OfflineRecognizer(config = config).also {
                    recognizer = it
                    lastError = null
                    Journal.log(this, "engine init: ready")
                }
            } catch (e: Exception) {
                Log.e(TAG, "recognizer init failed", e)
                lastError = "Engine init failed: ${e.message}"
                Journal.log(this, "engine init: FAILED ${e.message}")
                null
            }
        }
    }

    private fun decode(rec: OfflineRecognizer, samples: FloatArray, sampleRate: Int): String {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            rec.decode(stream)
            return rec.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    private fun runSession(config: VoiceSessionConfig, audioInput: ParcelFileDescriptor, callback: IVoiceCallback) {
        val sampleRate = if (config.sampleRate > 0) config.sampleRate else 16000
        try {
            val rec = ensureRecognizer(config.cpuThreads)
            if (rec == null) {
                callback.onError(VoiceConstants.VOICE_ERROR_MODEL_MISSING, lastError ?: "Parakeet model is not installed")
                return
            }
            callback.onSessionStarted()
            Journal.log(this, "session: started (rate=$sampleRate)")
            val samples = ArrayList<Float>(sampleRate * 30)
            val buffer = ByteArray(8192)
            var lastPartialAt = 0
            ParcelFileDescriptor.AutoCloseInputStream(audioInput).use { input ->
                while (!stopRequested) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    var i = 0
                    while (i + 1 < n) {
                        val v = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
                        samples.add(v.toShort() / 32768f)
                        i += 2
                    }
                    if (config.enablePartial && samples.size - lastPartialAt >= sampleRate * 3 / 2) {
                        lastPartialAt = samples.size
                        val snapshot = samples.toFloatArray()
                        val partial = decode(rec, snapshot, sampleRate)
                        if (partial.isNotEmpty()) callback.onPartial(partial)
                    }
                }
            }
            if (!cancelRequested) {
                val arr = samples.toFloatArray()
                val text = if (arr.isEmpty()) "" else decode(rec, arr, sampleRate)
                Journal.log(this, "session: final decode ok (${arr.size} samples, ${text.length} chars)")
                callback.onFinal(text)
            }
        } catch (e: Exception) {
            Log.e(TAG, "session failed", e)
            Journal.log(this, "session: FAILED ${e.message}")
            try { callback.onError(VoiceConstants.VOICE_ERROR_UNKNOWN, e.message ?: "session failed") } catch (_: Exception) { }
        } finally {
            sessionRunning = false
            try { callback.onSessionEnded() } catch (_: Exception) { }
        }
    }

    private fun ArrayList<Float>.toFloatArray(): FloatArray {
        val out = FloatArray(size)
        for (i in indices) out[i] = this[i]
        return out
    }

    companion object {
        private const val TAG = "KeystoneVoice"
    }
}
