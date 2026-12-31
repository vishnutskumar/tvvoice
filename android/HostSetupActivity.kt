package local.tvvoice

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import java.net.URI

class HostSetupActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val request = intent.getStringExtra("request_id").orEmpty()
        val endpoints = intent.getStringExtra("host_urls").orEmpty().split(",").filter(::isHostOrigin)
        val pairingCode = intent.getStringExtra("pairing_code").orEmpty()
        val pin = intent.getStringExtra("certificate_pin").orEmpty()
        if (!request.matches(Regex("[0-9a-f]{32}")) ||
            !pairingCode.matches(Regex("[A-Z2-9]{3}-[A-Z2-9]{3}")) ||
            !pin.matches(Regex("[0-9a-f]{64}")) ||
            endpoints.isEmpty()
        ) {
            finish()
            return
        }
        pair(request, endpoints, pairingCode, pin)
    }

    private fun isHostOrigin(endpoint: String): Boolean {
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: return false
        return uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null
    }

    private fun pair(request: String, endpoints: List<String>, code: String, pin: String) {
        val progress = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage("Pairing with host…")
            .setCancelable(false)
            .show()
        Thread {
            val store = VoiceSettingsStore(this)
            var error: String? = "No matching TV Voice host responded"
            for (endpoint in endpoints) {
                when (val result = HostConfigClient.pairWithCode(endpoint, code, pin, request)) {
                    is HostPairResult.Paired -> {
                        error =
                            if (store.saveHostPairing(endpoint, result)) null else "Could not save the host connection"
                        break
                    }

                    is HostPairResult.Error -> error = result.message
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progress.dismiss()
                if (error == null) {
                    AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Finish TV Voice setup?")
                        .setMessage(
                            "Allow microphone and accessibility access and make TV Voice the default assistant for the remote’s Voice button?"
                        )
                        .setPositiveButton("Yes") { _, _ -> finishSetup(request, "paired_allow_permissions") }
                        .setNegativeButton("No") { _, _ -> finishSetup(request, "paired_skip_permissions") }
                        .setOnCancelListener { finishSetup(request, "paired_skip_permissions") }
                        .show()
                } else {
                    Log.i(TAG, "$request failed")
                    AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Pairing Failed")
                        .setMessage(error)
                        .setPositiveButton("OK") { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                        .show()
                }
            }
        }.start()
    }

    private fun finishSetup(request: String, status: String) {
        Log.i(TAG, "$request $status")
        startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    private companion object {
        const val TAG = "TVVoiceHostSetup"
    }
}
