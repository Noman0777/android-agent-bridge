package dev.brantley.agentbridge.voice

/**
 * Contracts for the voice engines.
 *
 * The concrete engines (wake word, speech-to-text, speaker verification)
 * are separate implementations behind these interfaces, so the service,
 * the state machine and the tests never depend on a specific library.
 * That is also what makes the engines swappable if research finds a
 * better one: only the implementation file changes.
 *
 * Audio format everywhere: 16 kHz, mono, 16-bit PCM — the format every
 * on-device engine in the design (openWakeWord, Vosk) expects.
 */

/** Always-on wake-word detector ("Arya"). */
interface WakeWordEngine {
    /**
     * Start listening. [onWakeWord] fires with ~1.5 s of 16 kHz mono
     * 16-bit PCM captured around the wake word — the verifier uses it to
     * check the speaker is the owner. Assume any thread.
     */
    fun start(onWakeWord: (wakeAudio: ShortArray) -> Unit)
    fun stop()
    /** True while the engine is actively listening. */
    val isListening: Boolean
    /** Last detection score 0..1, for tuning/debugging (0 if unknown). */
    val lastScore: Float
    fun release()
}

/** On-device speech-to-text for one command utterance. */
interface SpeechRecognizer {
    /**
     * Start listening. [onFinal] fires with the transcript AND the raw
     * 16 kHz mono 16-bit PCM of the utterance — the verifier needs the
     * audio (a transcript alone cannot prove who spoke).
     */
    fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (text: String, audio: ShortArray) -> Unit,
        onError: (String) -> Unit,
    )
    fun stopListening()
    val isListening: Boolean
    fun release()
}

/** Result of a speaker-verification check. */
enum class VerifyResult {
    /** It is the owner — act on the command. */
    PASS,
    /** It is not the owner — ignore silently. */
    FAIL,
    /** Score is in the grey zone — ask the owner to repeat. */
    UNCERTAIN,
}

data class VerifyOutcome(val result: VerifyResult, val score: Float)

/**
 * Speaker verification: is this the enrolled owner?
 *
 * Verifies the wake word PLUS the first ~2 s of the following command:
 * a 0.5 s "Arya" alone is too short to verify a speaker reliably
 * (headline accuracies are measured on 1.5-12 s of speech). The
 * controller concatenates the wake audio with the command audio and
 * verifies the whole utterance.
 *
 * Voiceprints never leave the phone: enrollment data lives in the app's
 * private files, never in the relay, never in a log. This is a
 * convenience gate, not authentication — a recording of the owner
 * passes, so it must never guard payments.
 */
interface SpeakerVerifier {
    /** True once the owner has enrolled his voice. */
    val isEnrolled: Boolean
    /**
     * Verify 16 kHz mono 16-bit PCM samples (wake word + command).
     * Returns PASS / FAIL / UNCERTAIN with the similarity score.
     * Must be fast (< 1 s) — it sits inside the 3-4 s action budget.
     * Thresholds are calibrated on-device (owner + household impostors),
     * never a tutorial constant.
     */
    fun verify(samples: ShortArray): VerifyOutcome
    /**
     * Enroll the owner from one or more recordings. Each recording is
     * 16 kHz mono 16-bit PCM of the owner saying the wake word or a
     * command. Returns true if enrollment now has enough data.
     */
    fun enroll(samples: ShortArray): Boolean
    /** Delete the enrolled voiceprint (owner can re-enroll). */
    fun clearEnrollment()
    fun release()
}

/**
 * Uplink for commands the phone cannot finish alone (multi-step tasks,
 * anything the router marks Unknown). The transcript goes up the relay
 * to Muse, which drives the phone through the normal agent path.
 *
 * Implemented by [VoiceUplinkRelay] on top of the existing relay socket.
 * Returns false when the relay is not connected — the service then tells
 * the user the phone is offline instead of pretending it worked.
 */
interface VoiceUplink {
    fun sendVoiceCommand(transcript: String, action: VoiceAction): Boolean
}

/** Mic audio level 0..1, for the JARVIS overlay animation. */
interface AudioLevelSource {
    /** Current mic level, 0 (silent) to 1 (loud). Called from the draw loop. */
    fun level(): Float
}
