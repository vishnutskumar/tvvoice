package local.tvvoice

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/** Launches the translucent [Voice] overlay from system voice-interaction requests. */
class Sessions : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = object : VoiceInteractionSession(this) {
        override fun onCreate() {
            super.onCreate()
            setUiEnabled(false)
        }

        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
            val fromWake = args?.getBoolean("from_wake", false) == true
            val intent = Intent(this@Sessions, Voice::class.java)
                .setAction(Intent.ACTION_ASSIST)
                .putExtra("native", true)
                .putExtra("from_wake", fromWake)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startAssistantActivity(intent)
            hide()
        }
    }
}
