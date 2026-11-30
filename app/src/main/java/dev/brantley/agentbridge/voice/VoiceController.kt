package dev.brantley.agentbridge.voice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.brantley.agentbridge.safety.Outcome
import dev.brantley.agentbridge.safety.PhoneCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Owns the Arya voice loop: wake word -> speaker verification -> command
 * -> execution -> response -> back to listening.
 *
 * Lives in [dev.brantley.agentbridge.BridgeApp] (like PhoneCore), so the
 * overlay activity, the service and the settings screens all read the
 * same state. The engines come from a [VoiceEngineFactory] so the real
 * implementations (openWakeWord / Vosk / verifier) plug in without
 * touching this file.
 *
 * Latency budget (the whole voice-command-to-action path must be 3-4 s):
 * wake-word detection is streaming (~0 ms extra), verification < 1 s,
 * STT ~1 s for a short command, local execution ~0.3-1 s. Anything
 * slower is a bug, not a tuning knob.
 */
class VoiceController(
    private val context: Context,
    private val core: PhoneCore,
    private val uplink: VoiceUplink,
    private val factory: VoiceEngineFactory,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private var wakeEngine: WakeWordEngine? = null
    private var recognizer: SpeechRecognizer? = null
    private var verifier: SpeakerVerifier? = null
    private var levelSource: AudioLevelSource? = null
    private var tickJob: Job? = null
    private var pendingWakeAudio: ShortArray? = null
    /** Consecutive ticks the wake engine has been dead while LISTENING. */
    private var deadEngineTicks = 0
    /** A listening restart is already scheduled — do not stack retries. */
    private var listeningRetryPending = false

    /** True once [start] has been called and the loop is running. */
    val isRunning: Boolean get() = _state.value.phase != VoicePhase.IDLE

    fun start() {
        if (isRunning) return
        levelSource = factory.createAudioLevelSource()
        apply(VoiceEvent.Start, clock())
        tickJob = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                apply(VoiceEvent.Tick(clock()), clock())
                checkWakeEngineHealth()
            }
        }
        startListening()
    }

    fun stop() {
        tickJob?.cancel()
        tickJob = null
        stopEngines()
        levelSource = null
        apply(VoiceEvent.Stop, clock())
    }

    /** Current mic level 0..1 for the JARVIS overlay waveform. */
    fun audioLevel(): Float = levelSource?.level() ?: 0f

    /** The user dismissed the overlay mid-command — abandon it and listen again. */
    fun cancelCommand() {
        recognizer?.stopListening()
        apply(VoiceEvent.Cancel, clock())
        restartListening()
    }

    /** Re-enroll the owner: records the wake word and stores the voiceprint. Called from the enrollment screen. */
    fun enrollOwner(samples: ShortArray): Boolean {
        val v = verifier ?: factory.createSpeakerVerifier().also { verifier = it }
        return v.enroll(samples)
    }

    fun clearEnrollment() {
        verifier?.clearEnrollment()
    }

    val isOwnerEnrolled: Boolean get() = verifier?.isEnrolled == true

    private fun apply(event: VoiceEvent, nowMs: Long) {
        _state.value = reduce(_state.value, event, nowMs)
    }

    private fun startListening() {
        if (!isRunning) return
        // Engine creation can fail (models not downloaded yet, native
        // lib missing). That must never crash the service: report it
        // once and retry quietly — the moment the models appear in
        // Settings, listening starts on its own.
        val engine = try {
            factory.createWakeWordEngine()
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word engine failed to start", e)
            onListeningFailed(e)
            return
        }
        wakeEngine = engine
        try {
            engine.start { wakeAudio ->
                scope.launch { onWakeWord(wakeAudio) }
            }
            listenFailures = 0
            listeningRetryPending = false
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word engine failed to start", e)
            wakeEngine = null
            onListeningFailed(e)
        }
    }

    private var listenFailures = 0

    private fun onListeningFailed(e: Exception) {
        listenFailures++
        if (listenFailures == 1) {
            apply(
                VoiceEvent.EngineError("Voice engine failed to start (${e.message}). Open Arya settings to check the voice models."),
                clock(),
            )
        }
        if (listeningRetryPending) return
        listeningRetryPending = true
        scope.launch {
            delay(LISTEN_RETRY_MS)
            listeningRetryPending = false
            if (isRunning && _state.value.phase == VoicePhase.LISTENING) {
                startListening()
            }
        }
    }

    /**
     * The wake-word engine can die mid-run (an ONNX/mic error kills its
     * loop) while the phase still says LISTENING — nothing used to
     * notice, so one error killed voice forever with no message. If
     * the engine has been dead for ~2 s of ticks, surface the error in
     * state and restart it fast (a mid-run death is not a
     * missing-models case, so no 30 s retry gap). The 2 s grace covers
     * the stop()/join window inside restartListening(), so a normal
     * restart is never mistaken for a death.
     */
    private fun checkWakeEngineHealth() {
        if (_state.value.phase != VoicePhase.LISTENING || !isRunning) {
            deadEngineTicks = 0
            return
        }
        if (wakeEngine?.isListening == true) {
            deadEngineTicks = 0
            return
        }
        if (++deadEngineTicks < HEALTH_DEAD_TICKS) return
        deadEngineTicks = 0
        if (listeningRetryPending) return
        Log.w(TAG, "Wake-word engine dead while LISTENING — restarting.")
        apply(
            VoiceEvent.EngineError("Wake-word engine stopped — restarting listening…"),
            clock(),
        )
        restartWakeListening()
    }

    /** Back to wake-word listening, releasing the mic first: a timed-out
     * command recogniser may still hold its AudioRecord. */
    private fun restartWakeListening() {
        recognizer?.stopListening()
        recognizer?.release()
        recognizer = null
        restartListening()
    }

    private fun stopEngines() {
        wakeEngine?.stop()
        wakeEngine?.release()
        wakeEngine = null
        recognizer?.stopListening()
        recognizer?.release()
        recognizer = null
        verifier?.release()
        verifier = null
    }

    private suspend fun onWakeWord(wakeAudio: ShortArray) {
        if (_state.value.phase != VoicePhase.LISTENING) return
        apply(VoiceEvent.WakeHeard, clock())
        wakeEngine?.stop()
        // The wake word opens the command window immediately. Verification
        // happens AFTER the command is captured (see onCommand): a 0.5 s
        // "Arya" alone is too short to verify a speaker reliably.
        pendingWakeAudio = wakeAudio
        showOverlay()
        startCommandListening()
    }

    private fun startCommandListening() {
        recognizer?.release()
        val rec = factory.createSpeechRecognizer().also { recognizer = it }
        rec.startListening(
            onPartial = { text -> apply(VoiceEvent.CommandPartial(text), clock()) },
            onFinal = { text, audio -> scope.launch { onCommand(text, audio) } },
            onError = { message ->
                apply(VoiceEvent.EngineError(message), clock())
                restartListening()
            },
        )
    }

    /** Follow-up window (continued conversation): the Vosk recogniser
     * listens for the next command WITHOUT the wake word. */
    private fun startFollowUpListening() {
        if (_state.value.phase != VoicePhase.FOLLOW_UP) return
        recognizer?.release()
        val rec = factory.createSpeechRecognizer().also { recognizer = it }
        rec.startListening(
            onPartial = { text -> apply(VoiceEvent.CommandPartial(text), clock()) },
            onFinal = { text, audio -> scope.launch { onFollowUpCommand(text, audio) } },
            onError = { message ->
                apply(VoiceEvent.EngineError(message), clock())
                restartListening()
            },
        )
    }

    /** A follow-up command captured in the window: no wake word, no
     * re-verification (the window only opens for ~10 s right after a
     * verified command, same continuous mic session). Blank means
     * silence — close the window and go back to wake-word listening. */
    private suspend fun onFollowUpCommand(transcript: String, commandAudio: ShortArray) {
        if (_state.value.phase != VoicePhase.FOLLOW_UP) return
        recognizer?.stopListening()
        if (transcript.isBlank()) {
            apply(VoiceEvent.Cancel, clock())
            restartListening()
            return
        }
        apply(VoiceEvent.FollowUpFinal(transcript), clock())
        val action = CommandRouter.route(transcript, appResolver)
        val error = execute(action)
        if (error != null) {
            apply(VoiceEvent.ExecutionFailed(error), clock())
            afterResponse(FAILURE_SHOW_MS)
        } else {
            apply(VoiceEvent.Executed, clock())
            afterResponse()
        }
    }

    /** After a response is shown, open the follow-up window (or fall
     * back to wake-word listening if the loop moved on meanwhile). */
    private fun afterResponse(delayMs: Long = RESPOND_DELAY_MS) {
        scope.launch {
            delay(delayMs)
            if (_state.value.phase != VoicePhase.RESPONDING) return@launch
            apply(VoiceEvent.Responded, clock())
            if (_state.value.phase == VoicePhase.FOLLOW_UP) {
                startFollowUpListening()
            }
        }
    }

    private suspend fun onCommand(transcript: String, commandAudio: ShortArray) {
        if (_state.value.phase != VoicePhase.COMMAND) return
        recognizer?.stopListening()
        apply(VoiceEvent.CommandFinal(transcript), clock())
        // Verify on the wake word PLUS the first ~2 s of the command.
        // Short verification windows degrade sharply; the combined
        // utterance is what the accuracy numbers are measured on.
        val v = verifier ?: factory.createSpeakerVerifier().also { verifier = it }
        if (!v.isEnrolled) {
            apply(VoiceEvent.EngineError("Voice not enrolled yet — open Arya settings and record your voice first."), clock())
            restartListening()
            return
        }
        val combined = combineForVerification(pendingWakeAudio, commandAudio)
        val outcome = runCatching { v.verify(combined) }.getOrDefault(VerifyOutcome(VerifyResult.FAIL, 0f))
        // The 3 s VERIFYING timeout may have fired while verify() ran.
        // If so the loop already moved on — do not act on a stale result.
        if (_state.value.phase != VoicePhase.VERIFYING) {
            restartListening()
            return
        }
        when (outcome.result) {
            VerifyResult.PASS -> {
                apply(VoiceEvent.VerifyPassed, clock())
                val action = CommandRouter.route(transcript, appResolver)
                val error = execute(action)
                if (error != null) {
                    apply(VoiceEvent.ExecutionFailed(error), clock())
                    afterResponse(FAILURE_SHOW_MS)
                } else {
                    apply(VoiceEvent.Executed, clock())
                    afterResponse()
                }
            }
            VerifyResult.UNCERTAIN -> {
                Log.d(TAG, "Speaker score in the grey zone (${outcome.score}) — asking for a repeat.")
                apply(VoiceEvent.VerifyUncertain, clock())
                // The repeat needs no wake word either: the follow-up
                // window opens, so he just says the command again.
                afterResponse()
            }
            VerifyResult.FAIL -> {
                // Silent: a non-owner voice must not even learn it was heard.
                Log.d(TAG, "Command from a non-owner voice (score ${outcome.score}) — ignoring.")
                apply(VoiceEvent.VerifyFailed, clock())
                restartListening()
            }
        }
    }

    /**
     * Wake audio (~0.5 s) + the first [VERIFY_AUDIO_MS] of the command.
     * Longer windows do not help verification much past ~3 s and would
     * eat the action budget.
     */
    private fun combineForVerification(wakeAudio: ShortArray?, commandAudio: ShortArray): ShortArray {
        val wake = wakeAudio ?: ShortArray(0)
        val commandSamples = (VERIFY_AUDIO_MS * SAMPLE_RATE_HZ / 1000).coerceAtMost(commandAudio.size)
        val out = ShortArray(wake.size + commandSamples)
        wake.copyInto(out, 0)
        commandAudio.copyInto(out, wake.size, 0, commandSamples)
        return out
    }

    private fun restartListening() {
        if (_state.value.phase != VoicePhase.LISTENING) return
        if (!isRunning) return
        // The command recogniser may still hold the mic (timeout path):
        // release it before the wake engine opens its own AudioRecord.
        recognizer?.stopListening()
        recognizer?.release()
        recognizer = null
        wakeEngine?.stop()
        wakeEngine?.release()
        wakeEngine = null
        startListening()
    }

    private fun showOverlay() {
        val intent = Intent(context, VoiceActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(intent)
    }

    /**
     * Executes a routed action. Returns null on success, or a short
     * error message for the overlay on failure — never a silent fake
     * "Done".
     *
     * Local actions (launch / key / volume / URL) run through PhoneCore
     * on the phone — no relay round-trip, so they fit the 3-4 s budget.
     * Relay actions (WhatsApp send, scheduling, anything Unknown) send
     * the transcript up the relay; Muse drives the phone from there.
     * If the relay is down, the user is told the phone is offline —
     * never a silent fake success.
     */
    private suspend fun execute(action: VoiceAction): String? {
        return when (action) {
            is VoiceAction.Launch ->
                outcomeError(core.handle("launch", buildJsonObject { put("package", action.packageName) }))
            is VoiceAction.OpenUrl -> {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(action.url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val err = runCatching { context.startActivity(intent) }.exceptionOrNull()
                if (err != null) "Couldn't open that link (${err.message})." else null
            }
            is VoiceAction.PressKey -> {
                val name = if (action.key == VoiceAction.PressKey.Key.BACK) "back" else "home"
                outcomeError(core.handle("key", buildJsonObject { put("name", name) }))
            }
            is VoiceAction.Volume -> {
                val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val percent = (current * 100 / max).coerceIn(0, 100)
                val next = (percent + if (action.up) 10 else -10).coerceIn(0, 100)
                outcomeError(core.handle("volume", buildJsonObject { put("percent", next) }))
            }
            is VoiceAction.WhatsAppMessage,
            is VoiceAction.ScheduleMessage,
            is VoiceAction.Unknown -> {
                val sent = runCatching { uplink.sendVoiceCommand(_state.value.transcript, action) }.getOrDefault(false)
                if (!sent) {
                    Log.w(TAG, "Relay uplink down — voice command could not reach Muse.")
                    "Couldn't reach Muse — phone offline. The message was not sent."
                } else {
                    null
                }
            }
        }
    }

    /** A failed PhoneCore outcome as a short overlay message (null = ok). */
    private fun outcomeError(outcome: Outcome): String? =
        when (outcome) {
            is Outcome.Ok -> null
            is Outcome.Fail -> outcome.error.message.ifBlank { "That didn't work (${outcome.error.code})." }
        }

    /** Resolves an app alias to a package for the router, preferring
     * YouTube ReVanced (the owner watches there, not in main YouTube).
     * The ReVanced package is checked live on the phone — if it is not
     * installed the router falls back to main YouTube, so a wrong
     * guess never breaks "YouTube kholo". */
    private val appResolver: (String) -> String? = { name ->
        if (name == "youtube") resolveYouTubePackage() else CommandRouter.appAliases[name]
    }

    private fun resolveYouTubePackage(): String {
        val pm = context.packageManager
        val revancedInstalled = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(REVANCED_YOUTUBE_PKG, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(REVANCED_YOUTUBE_PKG, 0)
            }
        }.isSuccess
        return if (revancedInstalled) REVANCED_YOUTUBE_PKG else CommandRouter.appAliases.getValue("youtube")
    }

    companion object {
        private const val TAG = "AryaVoice"
        private const val TICK_MS = 250L
        private const val RESPOND_DELAY_MS = 1_200L
        /** How long a failed result stays on the overlay so it can be read. */
        private const val FAILURE_SHOW_MS = 3_000L
        /** Quiet retry gap after a failed engine start (models may appear later). */
        private const val LISTEN_RETRY_MS = 30_000L
        /** Dead-engine ticks before a restart (8 x 250 ms = ~2 s grace). */
        private const val HEALTH_DEAD_TICKS = 8
        /** Audio sample rate everywhere in the voice layer. */
        const val SAMPLE_RATE_HZ = 16_000
        /** How much of the command audio joins the wake word for verification. */
        const val VERIFY_AUDIO_MS = 2_000
        /** YouTube ReVanced (checked live; falls back to main YouTube). */
        const val REVANCED_YOUTUBE_PKG = "app.revanced.android.youtube"
    }
}

/** Creates the engines. Swapping libraries means swapping this factory. */
interface VoiceEngineFactory {
    fun createWakeWordEngine(): WakeWordEngine
    fun createSpeechRecognizer(): SpeechRecognizer
    fun createSpeakerVerifier(): SpeakerVerifier
    fun createAudioLevelSource(): AudioLevelSource
}
