package dev.brantley.agentbridge.voice

/**
 * Live voice configuration, read from [dev.brantley.agentbridge.data.AppSettings].
 *
 * The factory receives a provider for this (not a snapshot) so a
 * sensitivity/threshold change in Settings applies the next time an
 * engine is created — no app restart needed.
 */
data class VoiceConfig(
    /** Wake-word score threshold 0..1 (default 0.25). Higher = fewer false wakes. */
    val wakeSensitivity: Float = 0.5f,
    /** Speaker-verification PASS threshold 0..1 (default 0.5). */
    val voiceThreshold: Float = 0.5f,
)

/**
 * Shared mic level 0..1, written by whichever voice engine currently
 * owns the microphone and read by the JARVIS overlay animation.
 *
 * One object is shared by the wake engine, the recogniser and the
 * overlay so no engine needs its own AudioRecord just for a level
 * meter — Android allows several AudioRecords, but each one costs CPU
 * and battery on an always-on path.
 */
class MicLevel {
    @Volatile
    var level: Float = 0f
        private set

    /** Feed raw 16-bit PCM; the level is the RMS, smoothed. */
    fun updateFrom(samples: ShortArray, length: Int = samples.size) {
        if (length <= 0) return
        var sum = 0.0
        for (i in 0 until length) {
            val v = samples[i] / 32768.0
            sum += v * v
        }
        val rms = kotlin.math.sqrt(sum / length).toFloat().coerceIn(0f, 1f)
        // Fast attack, slow release: the waveform ring should jump with
        // speech and fall back gently instead of flickering.
        level = if (rms > level) rms else level * 0.92f + rms * 0.08f
    }

    fun reset() {
        level = 0f
    }
}
