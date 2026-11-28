package dev.brantley.agentbridge.voice

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import dev.brantley.agentbridge.BridgeApp
import dev.brantley.agentbridge.ui.AgentBridgeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Full-screen JARVIS overlay, shown the moment the owner is verified
 * after "Arya" — including over the lock screen.
 *
 * It shows over the lock screen (showWhenLocked + turnScreenOn) so the
 * owner can speak a command without unlocking. It finishes itself when
 * the voice loop returns to LISTENING; the activity never holds the mic
 * — the service/controller owns the engines.
 *
 * NOTE: this activity does NOT unlock the phone. Visual actions (open an
 * app, tap inside WhatsApp) run through the AccessibilityService and
 * become visible when the owner unlocks; the voice layer only starts
 * them. See V04-DESIGN.md for the lock-screen limits.
 */
class VoiceActivity : ComponentActivity() {
    private var amplitude by mutableFloatStateOf(0f)
    private var levelJob: Job? = null
    private val levelScope = CoroutineScope(Dispatchers.Default)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val app = application as BridgeApp
        setContent {
            AgentBridgeTheme {
                val state by app.voice.state.collectAsState()
                // The loop is done: the overlay closes itself.
                if (state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.IDLE) {
                    finish()
                }
                JarvisOverlay(
                    state = state,
                    amplitude = amplitude,
                    onDismiss = { app.voice.cancelCommand(); finish() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val app = application as BridgeApp
        // Poll the mic level ~30x/s for the waveform ring. Cheap: one
        // float read, no recomposition beyond the Canvas draw.
        levelJob = levelScope.launch {
            while (isActive) {
                amplitude = app.voice.audioLevel()
                delay(33)
            }
        }
    }

    override fun onPause() {
        levelJob?.cancel()
        levelJob = null
        super.onPause()
    }
}
