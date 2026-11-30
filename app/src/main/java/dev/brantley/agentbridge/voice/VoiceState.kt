package dev.brantley.agentbridge.voice

/**
 * Phases of the Arya voice loop.
 *
 * The loop is: LISTENING (always-on wake word) -> COMMAND (listening
 * for the spoken command) -> VERIFYING (is it the owner's voice?) ->
 * EXECUTING -> RESPONDING -> FOLLOW_UP -> back to LISTENING.
 *
 * FOLLOW_UP is continued conversation (like Google Assistant): after
 * one verified "hey jarvis" activation the owner can speak the next
 * command WITHOUT the wake word for ~10 s ("next video", "10 second
 * aage karo"). Each executed follow-up extends the window; silence
 * lets it time out back to wake-word-only LISTENING. Follow-up
 * commands are NOT re-verified — the window only opens for ~10 s
 * right after a verified command, from the same continuous mic
 * session (the same trade-off Google Assistant makes).
 *
 * Verification runs on the COMMAND audio, not on the wake word alone:
 * a 0.5 s "Arya" is too short to verify a speaker reliably (research:
 * headline accuracies are measured on 1.5-12 s of speech). The
 * verifier gets the wake word PLUS the first ~2 s of the command.
 * A grey-zone score asks for a repeat; a fail stays silent.
 *
 * This is a pure reducer: no Android classes, no I/O, so it is fully
 * unit-testable on the JVM. The service owns the clock and feeds Tick
 * events; the reducer decides every timeout transition.
 */
enum class VoicePhase {
    /** Voice layer is off. */
    IDLE,
    /** Listening for the wake word "Arya". */
    LISTENING,
    /** Owner spoke; listening for the spoken command. */
    COMMAND,
    /** Command captured; verifying it is the owner's voice. */
    VERIFYING,
    /** A command was recognised and verified; it is being executed. */
    EXECUTING,
    /** The action finished (or a repeat was asked); showing the result. */
    RESPONDING,
    /** Continued conversation: the owner can speak the next command
     * WITHOUT the wake word for ~10 s. Times out to LISTENING. */
    FOLLOW_UP,
}

data class VoiceState(
    val phase: VoicePhase = VoicePhase.IDLE,
    /** Full transcript of the last recognised command. */
    val transcript: String = "",
    /** Live partial transcript while the command is being spoken. */
    val partialTranscript: String = "",
    /** Last engine error, if any (cleared on the next successful transition). */
    val error: String? = null,
    /** Non-error notice to show (e.g. "please say it again"). */
    val notice: String? = null,
    /** Epoch ms when the current phase started (0 = never). */
    val phaseStartedAtMs: Long = 0L,
    /** How many times the wake word has fired since the service started. */
    val wakeCount: Int = 0,
    /** How many commands have been executed since the service started. */
    val commandCount: Int = 0,
)

sealed interface VoiceEvent {
    data object Start : VoiceEvent
    data object Stop : VoiceEvent
    /** The wake-word engine heard "Arya". */
    data object WakeHeard : VoiceEvent
    /** Live partial transcript while the command is spoken. */
    data class CommandPartial(val text: String) : VoiceEvent
    /** Final transcript of the spoken command. */
    data class CommandFinal(val text: String) : VoiceEvent
    /** Speaker verification passed: it is the owner's voice. */
    data object VerifyPassed : VoiceEvent
    /** Speaker verification failed: ignore this command, stay silent. */
    data object VerifyFailed : VoiceEvent
    /** Verification score is in the grey zone: ask the owner to repeat. */
    data object VerifyUncertain : VoiceEvent
    /** The routed action finished OK. */
    data object Executed : VoiceEvent
    /** A routed action failed to run (launch denied, relay down, …) —
     * the overlay must show the real reason, never a fake "Done". */
    data class ExecutionFailed(val message: String) : VoiceEvent
    /** A follow-up command (no wake word) was captured in the
     * follow-up window — it executes without re-verification. */
    data class FollowUpFinal(val text: String) : VoiceEvent
    /** The result was shown/spoken; the loop opens the follow-up window. */
    data object Responded : VoiceEvent
    /** Clock tick from the service (drives timeouts). */
    data class Tick(val nowMs: Long) : VoiceEvent
    /** The user dismissed the overlay mid-command — abandon it. */
    data object Cancel : VoiceEvent
    /** An engine (wake word / STT / verifier) reported an error. */
    data class EngineError(val message: String) : VoiceEvent
}

/**
 * How long each phase may last before the loop gives up and returns to
 * LISTENING. Kept small on purpose: the whole voice-command-to-action
 * path must fit in 3-4 seconds, so a stuck phase must never hold the mic.
 */
object VoiceTimeouts {
    /** Verify the speaker within 3 s of the command, else ignore it. */
    const val VERIFY_MS = 3_000L
    /** Wait at most 10 s for the spoken command after the wake word. */
    const val COMMAND_MS = 10_000L
    /** Show the result for at most 4 s, then listen again. */
    const val RESPOND_MS = 4_000L
    /** Follow-up window after a command: the owner may speak the next
     * command without the wake word. Silence lets it time out. */
    const val FOLLOW_UP_MS = 10_000L
}

/** Pure reducer: current state + event (+ clock) -> next state. */
fun reduce(state: VoiceState, event: VoiceEvent, nowMs: Long = 0L): VoiceState {
    return when (event) {
        VoiceEvent.Start ->
            if (state.phase == VoicePhase.IDLE) {
                state.copy(phase = VoicePhase.LISTENING, error = null, notice = null, phaseStartedAtMs = nowMs)
            } else {
                state
            }
        VoiceEvent.Stop ->
            VoiceState(phase = VoicePhase.IDLE, wakeCount = state.wakeCount, commandCount = state.commandCount)
        VoiceEvent.WakeHeard ->
            if (state.phase == VoicePhase.LISTENING) {
                state.copy(
                    phase = VoicePhase.COMMAND,
                    error = null,
                    notice = null,
                    partialTranscript = "",
                    transcript = "",
                    phaseStartedAtMs = nowMs,
                    wakeCount = state.wakeCount + 1,
                )
            } else {
                state
            }
        is VoiceEvent.CommandPartial ->
            if (state.phase == VoicePhase.COMMAND || state.phase == VoicePhase.FOLLOW_UP) {
                state.copy(partialTranscript = event.text)
            } else {
                state
            }
        is VoiceEvent.CommandFinal ->
            if (state.phase == VoicePhase.COMMAND) {
                state.copy(
                    phase = VoicePhase.VERIFYING,
                    transcript = event.text,
                    partialTranscript = "",
                    phaseStartedAtMs = nowMs,
                )
            } else {
                state
            }
        VoiceEvent.VerifyPassed ->
            if (state.phase == VoicePhase.VERIFYING) {
                state.copy(
                    phase = VoicePhase.EXECUTING,
                    phaseStartedAtMs = nowMs,
                    commandCount = state.commandCount + 1,
                )
            } else {
                state
            }
        VoiceEvent.VerifyFailed ->
            if (state.phase == VoicePhase.VERIFYING) {
                // Silent: a non-owner voice must not even learn it was heard.
                state.copy(phase = VoicePhase.LISTENING, transcript = "", phaseStartedAtMs = nowMs)
            } else {
                state
            }
        VoiceEvent.VerifyUncertain ->
            if (state.phase == VoicePhase.VERIFYING) {
                state.copy(
                    phase = VoicePhase.RESPONDING,
                    notice = "I didn't quite catch that — please say it again.",
                    phaseStartedAtMs = nowMs,
                )
            } else {
                state
            }
        VoiceEvent.Executed ->
            if (state.phase == VoicePhase.EXECUTING) {
                state.copy(phase = VoicePhase.RESPONDING, notice = null, phaseStartedAtMs = nowMs)
            } else {
                state
            }
        is VoiceEvent.ExecutionFailed ->
            if (state.phase == VoicePhase.EXECUTING) {
                state.copy(phase = VoicePhase.RESPONDING, notice = event.message, phaseStartedAtMs = nowMs)
            } else {
                state
            }
        is VoiceEvent.FollowUpFinal ->
            if (state.phase == VoicePhase.FOLLOW_UP) {
                state.copy(
                    phase = VoicePhase.EXECUTING,
                    transcript = event.text,
                    partialTranscript = "",
                    phaseStartedAtMs = nowMs,
                    commandCount = state.commandCount + 1,
                )
            } else {
                state
            }
        VoiceEvent.Responded ->
            if (state.phase == VoicePhase.RESPONDING) {
                // Continued conversation: the next command needs no wake
                // word. The window times out back to LISTENING (tick()).
                state.copy(phase = VoicePhase.FOLLOW_UP, transcript = "", notice = null, phaseStartedAtMs = nowMs)
            } else {
                state
            }
        is VoiceEvent.Tick -> tick(state, event.nowMs)
        VoiceEvent.Cancel ->
            when (state.phase) {
                VoicePhase.VERIFYING, VoicePhase.COMMAND, VoicePhase.EXECUTING, VoicePhase.RESPONDING, VoicePhase.FOLLOW_UP ->
                    state.copy(phase = VoicePhase.LISTENING, transcript = "", partialTranscript = "", notice = null, phaseStartedAtMs = nowMs)
                else -> state
            }
        is VoiceEvent.EngineError ->
            // A broken engine must never wedge the loop: fall back to
            // listening (the service restarts the engine) and keep the
            // error visible so the UI can show it.
            state.copy(phase = VoicePhase.LISTENING, error = event.message, phaseStartedAtMs = nowMs)
    }
}

private fun tick(state: VoiceState, nowMs: Long): VoiceState {
    if (state.phaseStartedAtMs == 0L) return state
    val elapsed = nowMs - state.phaseStartedAtMs
    return when (state.phase) {
        VoicePhase.VERIFYING ->
            if (elapsed > VoiceTimeouts.VERIFY_MS) {
                state.copy(phase = VoicePhase.LISTENING, transcript = "", phaseStartedAtMs = nowMs)
            } else {
                state
            }
        VoicePhase.COMMAND ->
            if (elapsed > VoiceTimeouts.COMMAND_MS) {
                state.copy(phase = VoicePhase.LISTENING, transcript = "", partialTranscript = "", phaseStartedAtMs = nowMs)
            } else {
                state
            }
        VoicePhase.RESPONDING ->
            if (elapsed > VoiceTimeouts.RESPOND_MS) {
                state.copy(phase = VoicePhase.LISTENING, transcript = "", notice = null, phaseStartedAtMs = nowMs)
            } else {
                state
            }
        VoicePhase.FOLLOW_UP ->
            if (elapsed > VoiceTimeouts.FOLLOW_UP_MS) {
                state.copy(phase = VoicePhase.LISTENING, transcript = "", partialTranscript = "", notice = null, phaseStartedAtMs = nowMs)
            } else {
                state
            }
        else -> state
    }
}
