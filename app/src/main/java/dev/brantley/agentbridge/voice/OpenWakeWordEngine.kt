package dev.brantley.agentbridge.voice

import android.content.Context
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlin.concurrent.thread

/**
 * Always-on wake-word detection for "Arya", built on openWakeWord
 * (Apache 2.0) running in ONNX Runtime (MIT) — fully on-device, no
 * account, no key, no network.
 *
 * Three ONNX models from `assets/voice/` (all verified on this machine
 * before this code was written — see V04-DESIGN.md):
 *  - `melspectrogram.onnx` (1.1 MB) — raw audio -> mel frames
 *  - `embedding_model.onnx` (1.3 MB) — mel frames -> 96-dim embeddings
 *  - the wake-word classifier — `arya.onnx` when it exists (trained
 *    from the owner's voice), otherwise the dev stand-in
 *    `hey_jarvis_v0.1.onnx` (see [WAKE_MODEL_DEV]).
 *
 * The streaming math lives in [OpenWakeWordPipeline] (pure, tested);
 * this class only owns the mic, the ORT sessions, and the thread.
 * Measured cost on the reference run: ~2 ms of CPU per 80 ms frame,
 * so the always-on loop is cheap even on a mid-range phone.
 *
 * The mic is opened with `VOICE_RECOGNITION` source: it applies the
 * platform's echo/noise suppression, which helps a far-field "Arya"
 * from across the room.
 */
class OpenWakeWordEngine(
    context: Context,
    private val config: () -> VoiceConfig,
    private val micLevel: MicLevel,
    private val pipelineFactory: ((Float) -> OpenWakeWordPipeline)? = null,
) : WakeWordEngine {
    private val appContext = context.applicationContext
    private var listenThread: Thread? = null
    @Volatile
    private var running = false
    @Volatile
    private var _lastScore: Float = 0f
    override val lastScore: Float get() = _lastScore
    override val isListening: Boolean get() = running
    /** True when the dev stand-in model is in use (no Arya model yet). */
    val usingDevModel: Boolean get() = wakeModelName == WAKE_MODEL_DEV

    @Volatile
    private var wakeModelName: String = WAKE_MODEL_DEV
    private var pipeline: OpenWakeWordPipeline? = null
    private var melSession: OrtSession? = null
    private var embSession: OrtSession? = null
    private var clsSession: OrtSession? = null

    override fun start(onWakeWord: (ShortArray) -> Unit) {
        if (running) return
        val threshold = config().wakeSensitivity
        // The default factory builds the pipeline around real ORT
        // sessions; a test can inject a fake. If model loading fails
        // the exception propagates and the controller reports it —
        // never a silent dead mic.
        pipeline = (pipelineFactory ?: ::createPipeline)(threshold).also { it.reset() }
        running = true
        listenThread = thread(name = "arya-wakeword", isDaemon = true) {
            runLoop(onWakeWord)
        }
    }

    override fun stop() {
        running = false
        listenThread?.join(1000)
        listenThread = null
    }

    override fun release() {
        stop()
        runCatching { melSession?.close() }
        runCatching { embSession?.close() }
        runCatching { clsSession?.close() }
        melSession = null
        embSession = null
        clsSession = null
        pipeline = null
    }

    /**
     * Builds the pipeline around real ORT sessions, owned by this
     * engine (closed in [release]). Prefers `arya.onnx`; falls back
     * to the dev stand-in with a loud log line so nobody mistakes a
     * dev build for the real wake word.
     */
    private fun createPipeline(threshold: Float): OpenWakeWordPipeline {
        val assets = appContext.assets
        val env = OrtEnvironment.getEnvironment()
        val melBytes = assets.open("voice/melspectrogram.onnx").use { it.readBytes() }
        val embBytes = assets.open("voice/embedding_model.onnx").use { it.readBytes() }
        wakeModelName = if (assetExists(assets, "voice/$WAKE_MODEL_REAL")) WAKE_MODEL_REAL else WAKE_MODEL_DEV
        if (wakeModelName == WAKE_MODEL_DEV) {
            Log.w(TAG, "No arya.onnx yet — using dev stand-in $WAKE_MODEL_DEV (wake word is 'hey jarvis'). Train the Arya model to replace it.")
        }
        val clsBytes = assets.open("voice/$wakeModelName").use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
        melSession = env.createSession(melBytes, opts)
        embSession = env.createSession(embBytes, opts)
        clsSession = env.createSession(clsBytes, opts)
        val mel: (FloatArray) -> Array<FloatArray> = { samples ->
            val input = OnnxTensor.createTensor(env, arrayOf(samples))
            val result = melSession!!.run(mapOf("input" to input))
            @Suppress("UNCHECKED_CAST")
            // Output shape [1, 1, N, 32] -> (N, 32) mel frames.
            val raw = result[0].value as Array<Array<Array<FloatArray>>>
            val frames = Array(raw[0][0].size) { i -> raw[0][0][i] }
            input.close()
            result.close()
            frames
        }
        val emb: (Array<FloatArray>) -> FloatArray = { window ->
            // Input [1, 76, 32, 1]; output [1, 1, 1, 96].
            // BUG FIX (2026-11-30): the old code built [1, 76, 1, 32]
            // (dims 32 and 1 swapped), so ORT threw a shape error on the
            // first chunk and the wake-word loop died silently — mic
            // showed briefly on Start listening, then nothing. The model
            // really wants [batch, 76 frames, 32 mel bins, 1 channel].
            val input = OnnxTensor.createTensor(env, Array(1) { Array(window.size) { i -> Array(32) { j -> floatArrayOf(window[i][j]) } } })
            val result = embSession!!.run(mapOf("input_1" to input))
            @Suppress("UNCHECKED_CAST")
            val raw = result[0].value as Array<Array<Array<FloatArray>>>
            val vec = FloatArray(OpenWakeWordPipeline.EMBEDDING_DIM) { i -> raw[0][0][0][i] }
            input.close()
            result.close()
            vec
        }
        val cls: (Array<FloatArray>) -> Float = { window ->
            // Input [1, 16, 96]; output [1, 1].
            val input = OnnxTensor.createTensor(env, arrayOf(window))
            val result = clsSession!!.run(mapOf("x.1" to input))
            @Suppress("UNCHECKED_CAST")
            val raw = result[0].value as Array<FloatArray>
            val score = raw[0][0]
            input.close()
            result.close()
            score
        }
        return OpenWakeWordPipeline(mel, emb, cls, threshold)
    }

    private fun runLoop(onWakeWord: (ShortArray) -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.e(TAG, "AudioRecord.getMinBufferSize failed: $minBuf")
            running = false
            return
        }
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            (minBuf * 2).coerceAtLeast(CHUNK * 4),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialise")
            record.release()
            running = false
            return
        }
        val pipe = pipeline ?: return
        try {
            record.startRecording()
            val chunk = ShortArray(CHUNK)
            // Partial reads (read < CHUNK) used to be dropped — if the
            // device returns them often, detection starves. Accumulate
            // into complete 1280-sample chunks and feed those.
            val pending = ShortArray(CHUNK)
            var pendingCount = 0
            while (running) {
                val read = record.read(chunk, 0, CHUNK)
                if (read < 0) {
                    Log.w(TAG, "AudioRecord.read error: $read")
                    continue
                }
                if (read == 0) continue
                micLevel.updateFrom(chunk, read)
                var offset = 0
                var remaining = read
                while (remaining > 0) {
                    val take = minOf(CHUNK - pendingCount, remaining)
                    chunk.copyInto(pending, pendingCount, offset, offset + take)
                    pendingCount += take
                    offset += take
                    remaining -= take
                    if (pendingCount == CHUNK) {
                        pendingCount = 0
                        if (pipe.feed(pending, System.currentTimeMillis())) {
                            _lastScore = pipe.lastScore
                            onWakeWord(pipe.recentAudio(OpenWakeWordPipeline.WAKE_AUDIO_MS))
                        } else {
                            _lastScore = pipe.lastScore
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word loop died", e)
        } finally {
            runCatching { record.stop() }
            record.release()
            running = false
        }
    }

    companion object {
        private const val TAG = "AryaWakeWord"
        const val SAMPLE_RATE = 16_000
        private const val CHUNK = OpenWakeWordPipeline.CHUNK_SAMPLES
        /** Dev stand-in classifier: responds to "hey jarvis", not "Arya". */
        const val WAKE_MODEL_DEV = "hey_jarvis_v0.1.onnx"
        /** Real classifier, trained from the owner's voice (see V04-DESIGN.md §"Arya model"). */
        const val WAKE_MODEL_REAL = "arya.onnx"

        private fun assetExists(assets: AssetManager, path: String): Boolean =
            runCatching { assets.open(path).use { true } }.getOrDefault(false)
    }
}
