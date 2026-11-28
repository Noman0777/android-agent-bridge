package dev.brantley.agentbridge.voice

import android.content.Context

/**
 * The real voice engines for v0.4.0 "Arya" — replaces
 * [StubVoiceEngines], which must never ship.
 *
 *  - Wake word: [OpenWakeWordEngine] (openWakeWord + ONNX Runtime)
 *  - Speech-to-text: [VoskRecognizer] (dual Vosk models)
 *  - Speaker verification: [SherpaSpeakerVerifier] (sherpa-onnx + CAM++)
 *  - Mic level: one shared [MicLevel], written by whichever engine
 *    currently owns the mic and read by the JARVIS overlay.
 *
 * The verifier is cached: it lazily loads the 28 MB CAM++ model on
 * first use, and creating a second one would load the model twice.
 * The wake engine and the recogniser are created fresh per use (the
 * controller releases them when the phase changes) — that is by
 * design, they own their AudioRecord for exactly one phase.
 */
class RealVoiceEngines(
    context: Context,
    private val config: () -> VoiceConfig,
) : VoiceEngineFactory {
    private val appContext = context.applicationContext
    private val micLevel = MicLevel()
    private var verifier: SherpaSpeakerVerifier? = null

    override fun createWakeWordEngine(): WakeWordEngine =
        OpenWakeWordEngine(appContext, config, micLevel)

    override fun createSpeechRecognizer(): SpeechRecognizer =
        VoskRecognizer(appContext, micLevel)

    override fun createSpeakerVerifier(): SpeakerVerifier {
        verifier?.let { return it }
        return SherpaSpeakerVerifier(appContext, config).also { verifier = it }
    }

    /** The cached verifier, for the enrolment screen (null until first use). */
    fun cachedVerifier(): SherpaSpeakerVerifier? = verifier

    override fun createAudioLevelSource(): AudioLevelSource =
        object : AudioLevelSource {
            override fun level(): Float = micLevel.level
        }

    /** The shared mic level (the enrolment screen's recording meter uses it). */
    fun sharedMicLevel(): MicLevel = micLevel
}
