// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.utils.Log
import java.io.FileOutputStream
import kotlin.concurrent.thread

/**
 * Keystone's own capture service: a microphone foreground service in the
 * KEYBOARD app. The plugin app cannot do this job: Android only lets an
 * app start a microphone foreground service from an eligible state, and
 * the plugin, sitting in the background when the keyboard calls it, is
 * never eligible (its start died with a SecurityException on
 * 2026-12-24, journaled by the plugin itself). The keyboard app, as the
 * current input method with its view on screen, is eligible.
 *
 * Once this service is in the foreground, the recording keeps the
 * microphone and the process alive while the keyboard view is closed.
 * The audio goes into the same pipe the classic session uses; the plugin
 * only transcribes, as it already did for every working dictation.
 */
class BackgroundCaptureService : Service() {

    @Volatile private var capturing = false
    private var record: AudioRecord? = null
    private var heldWriteEnd: ParcelFileDescriptor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val writeEnd = pendingWriteEnd
        if (writeEnd == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        pendingWriteEnd = null
        heldWriteEnd = writeEnd
        startForegroundRecording()
        capturing = true
        running = true
        thread(name = "keystone-bg-capture") { captureLoop(writeEnd) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        capturing = false
        try { record?.stop() } catch (_: Exception) { }
        try { record?.release() } catch (_: Exception) { }
        record = null
        // Closing the write end is the plugin's end-of-audio signal.
        try { heldWriteEnd?.close() } catch (_: Exception) { }
        heldWriteEnd = null
        running = false
        super.onDestroy()
    }

    private fun captureLoop(writeEnd: ParcelFileDescriptor) {
        val startedAt = System.currentTimeMillis()
        var rec: AudioRecord? = null
        try {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuffer, SAMPLE_RATE * 2)
            for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
                try {
                    val candidate = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize)
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        rec = candidate
                        break
                    }
                    candidate.release()
                } catch (_: Exception) {
                }
            }
            if (rec == null) {
                Log.e(TAG, "Background capture: the microphone could not be opened")
                return
            }
            record = rec
            rec.startRecording()
            val out = FileOutputStream(writeEnd.fileDescriptor)
            val chunk = ByteArray(4096)
            while (capturing && System.currentTimeMillis() - startedAt < MAX_MS) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n > 0) {
                    out.write(chunk, 0, n)
                } else if (n < 0) {
                    break
                }
            }
            try { out.flush() } catch (_: Exception) { }
        } catch (e: Exception) {
            Log.e(TAG, "Background capture failed", e)
        } finally {
            try { rec?.stop() } catch (_: Exception) { }
            try { rec?.release() } catch (_: Exception) { }
            if (record === rec) record = null
            // End of audio for the plugin, then the service leaves the
            // foreground; the manager closes the session on its side.
            try { writeEnd.close() } catch (_: Exception) { }
            if (heldWriteEnd === writeEnd) heldWriteEnd = null
            running = false
            @Suppress("DEPRECATION")
            stopForeground(true)
            stopSelf()
        }
    }

    private fun startForegroundRecording() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Background recording", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("Keystone")
            .setContentText("Recording in the background…")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "BgCaptureService"
        private const val CHANNEL_ID = "keystone_background_recording"
        private const val NOTIFICATION_ID = 4211
        private const val SAMPLE_RATE = 16000
        private const val MAX_MS = 600_000L

        @Volatile private var pendingWriteEnd: ParcelFileDescriptor? = null

        @Volatile
        var running = false
            private set

        /**
         * Hands the pipe's write end to the service and starts it in the
         * foreground. Returns false when the system refused the start, so
         * the caller can keep the dictation alive on the classic path.
         * The service owns the write end from here and closes it.
         */
        fun start(context: Context, writeEnd: ParcelFileDescriptor): Boolean {
            pendingWriteEnd = writeEnd
            return try {
                ContextCompat.startForegroundService(context, Intent(context, BackgroundCaptureService::class.java))
                true
            } catch (e: Exception) {
                Log.e(TAG, "The system refused the background capture service", e)
                pendingWriteEnd = null
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BackgroundCaptureService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
