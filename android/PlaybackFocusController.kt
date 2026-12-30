package local.tvvoice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SOLID owner of temporary post-wake TV playback suppression via standard Android AudioFocus.
 * Acquires AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE immediately upon verified wake so cooperative
 * players pause or duck during command capture, and releases cleanly on every exit path.
 */
internal object PlaybackFocusController {
    class FocusLease(
        private val audioManager: AudioManager?,
        private val request: AudioFocusRequest?,
        val isGranted: Boolean
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val am = audioManager
            val req = request
            if (am != null && req != null) {
                runCatching {
                    am.abandonAudioFocusRequest(req)
                    Log.i("TVVoice", "AudioFocus released")
                }.onFailure { err ->
                    Log.w("TVVoice", "Failed to abandon AudioFocus", err)
                }
            }
        }
    }

    fun acquireForCommand(context: Context): FocusLease {
        val am = context.applicationContext.getSystemService(AudioManager::class.java)
            ?: return FocusLease(null, null, isGranted = false)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { }
            .build()
        val result = runCatching { am.requestAudioFocus(req) }
            .onFailure { err -> Log.w("TVVoice", "AudioFocus request threw", err) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        Log.i("TVVoice", "AudioFocus transient-exclusive granted=$granted (code=$result)")
        return FocusLease(am, if (granted) req else null, isGranted = granted)
    }
}
