package dev.brantley.agentbridge.voice

/**
 * Pure openWakeWord streaming pipeline — no Android classes, no ONNX
 * Runtime, fully unit-testable on the JVM.
 *
 * This is a line-for-line port of openWakeWord's `AudioFeatures`
 * streaming path (utils.py `_streaming_features` /
 * `_streaming_melspectrogram` + `Model.predict`), validated against
 * the real ONNX models on this machine before it was written
 * (see V04-DESIGN.md §"Wake word — validation"):
 *
 *  - Audio arrives in 1280-sample (80 ms) chunks at 16 kHz, int16 PCM.
 *  - The mel model runs on the last (chunk + 480) samples — the 480
 *    (30 ms) overlap keeps mel frames continuous across chunks.
 *    Its input is the int16 values cast to float32 (NOT normalised to
 *    [-1, 1]); its output is (N, 32) mel frames, transformed x/10 + 2.
 *  - The mel buffer starts as 76 frames of ones (as in the reference)
 *    and is capped at 970 frames (~10 s).
 *  - After each chunk, the embedding model runs on the last 76 mel
 *    frames -> one 96-dim embedding, appended to the feature buffer
 *    (capped at 120, ~10 s).
 *  - The classifier runs on the last 16 embeddings -> a score 0..1.
 *    The first 5 classifier runs after the buffer fills are forced to
 *    0 (the reference's warm-up rule).
 *  - A detection fires only when the score is at or above the
 *    threshold AND 1.2 s have passed since the last fire (debounce).
 *
 * The three inference steps are injected lambdas so the engine can
 * supply ONNX Runtime sessions and the tests can supply fakes.
 * Shapes (verified against the shipped models):
 *  - mel: FloatArray(samples) -> Array<FloatArray>, each (32,) frame
 *  - emb: Array<FloatArray> of 76 x (32,) -> FloatArray(96)
 *  - cls: Array<FloatArray> of 16 x (96,) -> Float score 0..1
 */
class OpenWakeWordPipeline(
    private val mel: (FloatArray) -> Array<FloatArray>,
    private val emb: (Array<FloatArray>) -> FloatArray,
    private val cls: (Array<FloatArray>) -> Float,
    private val threshold: Float = 0.5f,
) {
    // Raw audio ring (10 s at 16 kHz) — the wake audio comes from here.
    private val rawBuffer = ArrayDeque<Short>(SAMPLE_RATE_HZ * 10)
    // Mel frames (32 bins each). Starts as 76 frames of ones, as in the
    // reference — the first embedding window is therefore well-defined
    // from the first chunk.
    private val melBuffer = ArrayDeque<FloatArray>(MEL_MAX_FRAMES).apply {
        repeat(MEL_WINDOW_FRAMES) { add(FloatArray(MEL_BINS) { 1f }) }
    }
    // 96-dim embeddings, one per 80 ms chunk.
    private val featureBuffer = ArrayDeque<FloatArray>(FEATURE_MAX_LEN)
    private var classifierRuns = 0
    private var lastFireMs = Long.MIN_VALUE / 2
    private var chunkCount = 0

    /** Last classifier score 0..1 (0 before the first run). */
    var lastScore: Float = 0f
        private set

    /**
     * Feed one 1280-sample chunk. Returns true when the wake word is
     * detected on this chunk (score >= threshold, warm-up passed,
     * debounce elapsed). [nowMs] is epoch ms for the debounce clock.
     */
    fun feed(samples: ShortArray, nowMs: Long): Boolean {
        require(samples.size == CHUNK_SAMPLES) { "OpenWakeWordPipeline.feed needs exactly $CHUNK_SAMPLES samples" }
        chunkCount++
        for (s in samples) {
            rawBuffer.addLast(s)
            if (rawBuffer.size > SAMPLE_RATE_HZ * 10) rawBuffer.removeFirst()
        }
        // Mel on the last (chunk + overlap) samples, int16 as float32.
        val windowSize = minOf(CHUNK_SAMPLES + MEL_OVERLAP_SAMPLES, rawBuffer.size)
        val window = FloatArray(windowSize)
        val windowStart = rawBuffer.size - windowSize
        for (i in window.indices) {
            window[i] = rawBuffer[windowStart + i].toFloat()
        }
        val frames = mel(window)
        for (frame in frames) {
            require(frame.size == MEL_BINS) { "mel model must return $MEL_BINS bins per frame" }
            // melspec transform from the reference: x/10 + 2.
            melBuffer.addLast(FloatArray(MEL_BINS) { frame[it] / 10f + 2f })
            if (melBuffer.size > MEL_MAX_FRAMES) melBuffer.removeFirst()
        }
        // One embedding per chunk: the last 76 mel frames.
        if (melBuffer.size >= MEL_WINDOW_FRAMES) {
            val embWindow = Array(MEL_WINDOW_FRAMES) { idx -> melBuffer[melBuffer.size - MEL_WINDOW_FRAMES + idx] }
            val embedding = emb(embWindow)
            require(embedding.size == EMBEDDING_DIM) { "embedding model must return $EMBEDDING_DIM dims" }
            featureBuffer.addLast(embedding)
            if (featureBuffer.size > FEATURE_MAX_LEN) featureBuffer.removeFirst()
        }
        // Classifier on the last 16 embeddings.
        if (featureBuffer.size >= CLASSIFIER_WINDOW) {
            classifierRuns++
            val clsWindow = Array(CLASSIFIER_WINDOW) { idx -> featureBuffer[featureBuffer.size - CLASSIFIER_WINDOW + idx] }
            val score = if (classifierRuns <= WARMUP_RUNS) 0f else cls(clsWindow)
            lastScore = score
            if (score >= threshold && nowMs - lastFireMs >= DEBOUNCE_MS) {
                lastFireMs = nowMs
                return true
            }
        }
        return false
    }

    /** The most recent [durationMs] of raw audio (for verification). */
    fun recentAudio(durationMs: Int): ShortArray {
        val want = (durationMs * SAMPLE_RATE_HZ / 1000).coerceAtMost(rawBuffer.size)
        val out = ShortArray(want)
        val start = rawBuffer.size - want
        for (i in out.indices) {
            out[i] = rawBuffer[start + i]
        }
        return out
    }

    fun reset() {
        rawBuffer.clear()
        melBuffer.clear()
        repeat(MEL_WINDOW_FRAMES) { melBuffer.add(FloatArray(MEL_BINS) { 1f }) }
        featureBuffer.clear()
        classifierRuns = 0
        lastScore = 0f
        lastFireMs = Long.MIN_VALUE / 2
        chunkCount = 0
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        /** One streaming chunk: 80 ms at 16 kHz. */
        const val CHUNK_SAMPLES = 1280
        /** Mel-model overlap: 30 ms of context from the previous chunk. */
        const val MEL_OVERLAP_SAMPLES = 480
        const val MEL_BINS = 32
        /** Embedding window: 76 mel frames (~1.2 s of audio). */
        const val MEL_WINDOW_FRAMES = 76
        const val MEL_MAX_FRAMES = 970
        const val EMBEDDING_DIM = 96
        /** Classifier window: 16 embeddings (~2 s of audio). */
        const val CLASSIFIER_WINDOW = 16
        const val FEATURE_MAX_LEN = 120
        /** First classifier runs forced to 0 (reference warm-up rule). */
        const val WARMUP_RUNS = 5
        /** Minimum gap between two wake-word fires. */
        const val DEBOUNCE_MS = 1_200L
        /** Wake audio handed to the verifier: ~1.5 s around the wake word. */
        const val WAKE_AUDIO_MS = 1_500
    }
}
