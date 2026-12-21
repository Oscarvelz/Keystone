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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Keystone's voice engine: Parakeet (NeMo transducer) running on device
 * through sherpa-onnx. The keyboard records and streams PCM16 through a
 * pipe; this service transcribes it IN SEGMENTS: a reader thread only
 * captures, a worker thread cuts the stream at quiet pauses (never longer
 * than a hard cap) and commits each segment with onFinal while the user
 * keeps speaking, which is the contract VoiceInputManager expects
 * ("Segment refined & committed. Continuing continuous recording.").
 * No network, no account.
 *
 * Engine slot: the keyboard asks for VoiceConstants.ENGINE_WHISPER (the
 * base's only offline slot). This plugin answers that slot with Parakeet
 * inside; getInfo() names the real engine so nothing is hidden.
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

    /** Growable PCM16 buffer shared by the reader thread and the worker. */
    private class PcmBuffer {
        private var data = ByteArray(1 shl 16)
        private var size = 0

        @Synchronized fun append(chunk: ByteArray, n: Int) {
            if (size + n > data.size) {
                var cap = data.size
                while (cap < size + n) cap = cap shl 1
                data = data.copyOf(cap)
            }
            System.arraycopy(chunk, 0, data, size, n)
            size += n
        }

        @Synchronized fun size(): Int = size

        /** A copy of the first [bytes] without removing them. */
        @Synchronized fun peek(bytes: Int): ByteArray = data.copyOf(minOf(bytes, size))

        /** Removes and returns the first [bytes]. */
        @Synchronized fun take(bytes: Int): ByteArray {
            val n = minOf(bytes, size)
            val out = data.copyOf(n)
            System.arraycopy(data, n, data, 0, size - n)
            size -= n
            return out
        }
    }

    private fun ByteArray.toFloatSamples(): FloatArray {
        val out = FloatArray(size / 2)
        var i = 0
        var j = 0
        while (i + 1 < size) {
            val v = (this[i].toInt() and 0xFF) or (this[i + 1].toInt() shl 8)
            out[j++] = v.toShort() / 32768f
            i += 2
        }
        return out
    }

    /**
     * Where to cut the pending audio, in bytes, or -1 to keep waiting.
     * Frames of 100 ms: a cut is offered at the middle of the first quiet
     * run of at least [QUIET_MS] once [MIN_SEGMENT_MS] of audio exists;
     * [MAX_SEGMENT_MS] always cuts. Quiet = mean absolute amplitude below
     * [QUIET_LEVEL] (PCM16 scale), a plain energy gate standing in for a
     * VAD until the measured engine work replaces it.
     */
    private fun findCut(pcm: ByteArray, sampleRate: Int, flushing: Boolean): Int {
        val bytesPerFrame = sampleRate / 10 * 2
        val frames = pcm.size / bytesPerFrame
        if (frames == 0) return -1
        val maxBytes = MAX_SEGMENT_MS / 100 * bytesPerFrame
        if (pcm.size >= maxBytes) return maxBytes
        if (flushing) return pcm.size - (pcm.size % 2)
        val minFrames = MIN_SEGMENT_MS / 100
        if (frames < minFrames) return -1
        val quietFramesNeeded = QUIET_MS / 100
        var quietRun = 0
        var f = 0
        while (f < frames) {
            var sum = 0L
            var i = f * bytesPerFrame
            val end = i + bytesPerFrame
            while (i + 1 < end) {
                val v = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
                sum += abs(v.toShort().toInt())
                i += 2
            }
            val mean = sum / (bytesPerFrame / 2)
            if (mean < QUIET_LEVEL) {
                quietRun++
                if (quietRun >= quietFramesNeeded && f + 1 >= minFrames) {
                    // cut in the middle of the quiet run
                    val cutFrame = f + 1 - quietRun / 2
                    return cutFrame * bytesPerFrame
                }
            } else {
                quietRun = 0
            }
            f++
        }
        return -1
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

            val buffer = PcmBuffer()
            val inputClosed = AtomicBoolean(false)
            val reader = thread(name = "keystone-voice-reader") {
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(audioInput).use { input ->
                        val chunk = ByteArray(8192)
                        while (true) {
                            val n = input.read(chunk)
                            if (n < 0) break
                            buffer.append(chunk, n)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    inputClosed.set(true)
                }
            }

            var segments = 0
            var lastPartialAt = 0L
            var lastPartialSize = 0
            var lastPartialDecodeMs = 0L
            while (true) {
                val flushing = stopRequested || inputClosed.get()
                val pending = buffer.peek(buffer.size())
                val cut = findCut(pending, sampleRate, flushing)
                if (cut > 0) {
                    val segment = buffer.take(cut)
                    lastPartialSize = 0
                    lastPartialAt = System.currentTimeMillis()
                    val started = System.currentTimeMillis()
                    val text = decode(rec, segment.toFloatSamples(), sampleRate)
                    val tookMs = System.currentTimeMillis() - started
                    segments++
                    Journal.log(this, "session: segment $segments (${segment.size / 2 / sampleRate}s audio, ${tookMs}ms decode, ${text.length} chars)")
                    if (!cancelRequested && text.isNotEmpty()) {
                        try { callback.onFinal(text) } catch (_: Exception) { }
                    }
                    continue
                }
                if (flushing) break
                // Provisional text for the segment still being spoken. The
                // wait before the next one adapts to what the last one cost:
                // a provisional that takes 2 s pushes the next to 4 s, so the
                // engine never works back-to-back and starves the phone
                // (the freeze of 2026-12-20 came from this loop running hot).
                if (config.enablePartial && pending.size >= sampleRate * 2) { // >= 1 s of audio
                    val now = System.currentTimeMillis()
                    val waitMs = maxOf(PARTIAL_EVERY_MS, lastPartialDecodeMs * 2)
                    if (now - lastPartialAt >= waitMs && pending.size != lastPartialSize) {
                        lastPartialAt = now
                        lastPartialSize = pending.size
                        val started = System.currentTimeMillis()
                        val text = decode(rec, pending.toFloatSamples(), sampleRate)
                        lastPartialDecodeMs = System.currentTimeMillis() - started
                        if (!cancelRequested && text.isNotEmpty()) {
                            try { callback.onPartial(text) } catch (_: Exception) { }
                        }
                        continue
                    }
                }
                Thread.sleep(60)
            }
            reader.join(1500)
            Journal.log(this, "session: ended ($segments segments)")
        } catch (e: Exception) {
            Log.e(TAG, "session failed", e)
            Journal.log(this, "session: FAILED ${e.message}")
            try { callback.onError(VoiceConstants.VOICE_ERROR_UNKNOWN, e.message ?: "session failed") } catch (_: Exception) { }
        } finally {
            sessionRunning = false
            try { callback.onSessionEnded() } catch (_: Exception) { }
        }
    }

    companion object {
        private const val TAG = "KeystoneVoice"
        private const val MIN_SEGMENT_MS = 2500
        private const val MAX_SEGMENT_MS = 12000
        private const val QUIET_MS = 500
        private const val QUIET_LEVEL = 350
        private const val PARTIAL_EVERY_MS = 1500L
    }
}
