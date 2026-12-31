package local.tvvoice

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldCheck
import com.composables.ui.components.AlertDialog
import com.composables.ui.components.Button
import com.composables.ui.components.ButtonSize
import com.composables.ui.components.ButtonStyle
import com.composables.ui.components.Icon
import com.composables.ui.components.IndeterminateProgressIndicator
import com.composables.ui.components.Text
import com.composables.ui.theme.ColorScheme
import com.composables.ui.theme.ComposablesTheme
import com.composables.ui.theme.LocalColorScheme
import com.composables.ui.theme.colors
import com.composables.ui.theme.mutedColor
import com.composables.ui.theme.onPanelColor
import com.composeunstyled.theme.Theme
import java.net.URI

class HostSetupActivity : ComponentActivity() {
    private sealed interface SetupUiState {
        data object Pairing : SetupUiState

        data class ConfirmPermissions(val requestId: String) : SetupUiState

        data class Failed(val message: String) : SetupUiState
    }

    private var uiState by mutableStateOf<SetupUiState>(SetupUiState.Pairing)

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

        setContent {
            CompositionLocalProvider(LocalColorScheme provides ColorScheme.Dark) {
                ComposablesTheme {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xB3090A0D)),
                        contentAlignment = Alignment.Center
                    ) {
                        when (val state = uiState) {
                            SetupUiState.Pairing -> {
                                AlertDialog(
                                    visible = true,
                                    onDismissRequest = {}
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(16.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Text(
                                            text = "Pairing with Docker Host",
                                            fontSize = 18.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Theme[colors][onPanelColor]
                                        )
                                        IndeterminateProgressIndicator(
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        Text(
                                            text = "Verifying host certificate and saving encrypted credentials…",
                                            fontSize = 14.sp,
                                            color = Theme[colors][mutedColor],
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }

                            is SetupUiState.ConfirmPermissions -> {
                                AlertDialog(
                                    visible = true,
                                    onDismissRequest = { finishSetup(state.requestId, "paired_skip_permissions") },
                                    icon = {
                                        Icon(
                                            imageVector = Lucide.ShieldCheck,
                                            contentDescription = null,
                                            modifier = Modifier.size(28.dp),
                                            tint = Color(0xFF34D399)
                                        )
                                    },
                                    title = {
                                        Text(
                                            text = "Finish TV Voice setup?",
                                            fontSize = 20.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            textAlign = TextAlign.Center
                                        )
                                    },
                                    text = {
                                        Text(
                                            text = "Allow microphone and accessibility access and make TV Voice the " +
                                                "default assistant for the remote’s Voice button?",
                                            fontSize = 14.sp,
                                            textAlign = TextAlign.Center
                                        )
                                    },
                                    positiveButton = {
                                        Button(
                                            onClick = { finishSetup(state.requestId, "paired_allow_permissions") },
                                            modifier = Modifier.fillMaxWidth(),
                                            style = ButtonStyle.Primary,
                                            buttonSize = ButtonSize.Large
                                        ) {
                                            Text("Yes, enable permissions")
                                        }
                                    },
                                    negativeButton = {
                                        Button(
                                            onClick = { finishSetup(state.requestId, "paired_skip_permissions") },
                                            modifier = Modifier.fillMaxWidth(),
                                            style = ButtonStyle.Secondary,
                                            buttonSize = ButtonSize.Large
                                        ) {
                                            Text("Not now")
                                        }
                                    }
                                )
                            }

                            is SetupUiState.Failed -> {
                                AlertDialog(
                                    visible = true,
                                    onDismissRequest = { finish() },
                                    title = {
                                        Text(
                                            text = "Pairing Failed",
                                            fontSize = 20.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            textAlign = TextAlign.Center
                                        )
                                    },
                                    text = {
                                        Text(
                                            text = state.message,
                                            fontSize = 14.sp,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(top = 4.dp)
                                        )
                                    },
                                    positiveButton = {
                                        Button(
                                            onClick = { finish() },
                                            modifier = Modifier.fillMaxWidth(),
                                            style = ButtonStyle.Primary
                                        ) {
                                            Text("OK")
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        pair(request, endpoints, pairingCode, pin)
    }

    private fun isHostOrigin(endpoint: String): Boolean {
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: return false
        return uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null
    }

    private fun pair(request: String, endpoints: List<String>, code: String, pin: String) {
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
                if (error == null) {
                    uiState = SetupUiState.ConfirmPermissions(request)
                } else {
                    Log.i(TAG, "$request failed")
                    uiState = SetupUiState.Failed(error)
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
