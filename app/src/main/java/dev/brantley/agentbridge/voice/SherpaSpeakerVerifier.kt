package dev.brantley.agentbridge.voice

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File

/**
 * Speaker verification with sherpa-onnx (Apache 2.0) + the CAM++
 * (3D-Speaker) embedding model — fully on-device, no account, no key.
 *
 * The model (`3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx`,
 * 28 MB, 192-dim, 0.65% EER on VoxCeleb1-O) ships in `assets/voice/`
 * and is loaded straight from assets by the sherpa extractor — no
 * extraction step, no download.
 *
 * Design (see V04-DESIGN.md §"Speaker verification"):
 *  - The verifier NEVER sees the 0.5 s wake word alone. The controller
 *    hands it the wake word PLUS the first ~2 s of the command
 *    (~2.5 s total) — the range the accuracy numbers are measured on.
 *  - Enrolment stores the embeddings of 7-9 utterances (3x "Arya" +
 *    varied commands) in the app's private files; the voiceprint is
 *    their mean, recomputed on load. Each utterance is persisted the
 *    moment it is recorded, so a killed app never loses enrolment
 *    progress. Raw audio is deleted after enrolment; the embeddings
 *    never leave the phone, never go in a log.
 *  - Verification is cosine similarity against the stored voiceprint,
 *    mapped by [VoiceprintMath] to PASS / UNCERTAIN / FAIL.
 *  - This is a convenience gate, NOT authentication: a recording of
 *    the owner passes. It must never guard payments.
 *
 * The extractor is created lazily on first use (it loads the 28 MB
 * model + native libs) and reused afterwards. All calls are
 * synchronous and fast (~50 ms for 2.5 s of audio on the reference
 * run) — well inside the 3-4 s action budget.
 */
class SherpaSpeakerVerifier(
    context: Context,
    private val config: () -> VoiceConfig,
) : SpeakerVerifier {
    private val appContext = context.applicationContext
    private val voiceprintFile = File(appContext.filesDir, VOICEPRINT_FILE)
    private var extractor: SpeakerEmbeddingExtractor? = null
    private var cachedEmbeddings: List<FloatArray>? = null

    override val isEnrolled: Boolean
        get() = loadEmbeddings().size >= MIN_ENROLL_SAMPLES

    /** How many enrolment utterances are stored (0-9). */
    val enrollmentCount: Int
        get() = loadEmbeddings().size

    /** How many more utterances are needed before the voiceprint is final (0 = enrolled). */
    val enrollmentsRemaining: Int
        get() = (MIN_ENROLL_SAMPLES - enrollmentCount).coerceAtLeast(0)

    override fun verify(samples: ShortArray): VerifyOutcome {
        val embeddings = loadEmbeddings()
        if (embeddings.size < MIN_ENROLL_SAMPLES) return VerifyOutcome(VerifyResult.FAIL, 0f)
        val voiceprint = VoiceprintMath.meanEmbedding(embeddings)
        val embedding = extractEmbedding(samples) ?: return VerifyOutcome(VerifyResult.FAIL, 0f)
        val score = VoiceprintMath.cosineSimilarity(embedding, voiceprint)
        val result = VoiceprintMath.mapScore(score, config().voiceThreshold, GREY_THRESHOLD)
        Log.d(TAG, "verify score=%.3f -> %s".format(score, result))
        return VerifyOutcome(result, score)
    }

    override fun enroll(samples: ShortArray): Boolean {
        val embedding = extractEmbedding(samples) ?: return false
        val all = loadEmbeddings() + embedding
        // Keep the newest 9: extra utterances refine the voiceprint by
        // replacing the oldest ones.
        saveEmbeddings(all.takeLast(MAX_ENROLL_SAMPLES))
        val done = all.size >= MIN_ENROLL_SAMPLES
        Log.i(TAG, "Enrolment utterance ${minOf(all.size, MAX_ENROLL_SAMPLES)}/$MIN_ENROLL_SAMPLES stored${if (done) " — voiceprint final." else " (not final yet)."}")
        return done
    }

    /** Discard an unfinished enrolment (fewer than 7 utterances). A finished voiceprint is kept. */
    fun discardPendingEnrollments() {
        if (enrollmentCount < MIN_ENROLL_SAMPLES) {
            cachedEmbeddings = null
            runCatching { voiceprintFile.delete() }
        }
    }

    override fun clearEnrollment() {
        cachedEmbeddings = null
        runCatching { voiceprintFile.delete() }
        Log.i(TAG, "Voiceprint cleared.")
    }

    override fun release() {
        runCatching { extractor?.release() }
        extractor = null
    }

    /**
     * One embedding for 16 kHz mono int16 PCM. Returns null when the
     * audio is too short for the model to produce an embedding.
     */
    private fun extractEmbedding(samples: ShortArray): FloatArray? {
        if (samples.size < MIN_VERIFY_SAMPLES) {
            Log.w(TAG, "Audio too short for verification (${samples.size} samples < $MIN_VERIFY_SAMPLES).")
            return null
        }
        val ext = getExtractor() ?: return null
        val floats = FloatArray(samples.size) { samples[it] / 32768f }
        val stream = ext.createStream()
        try {
            stream.acceptWaveform(floats, SAMPLE_RATE_HZ)
            if (!ext.isReady(stream)) {
                Log.w(TAG, "Extractor not ready after ${samples.size} samples.")
                return null
            }
            return ext.compute(stream)
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun getExtractor(): SpeakerEmbeddingExtractor? {
        extractor?.let { return it }
        return runCatching {
            SpeakerEmbeddingExtractor(
                assetManager = appContext.assets,
                config = SpeakerEmbeddingExtractorConfig(
                    model = "voice/$CAMPP_MODEL",
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
            ).also { extractor = it }
        }.onFailure { Log.e(TAG, "Failed to load speaker model", it) }.getOrNull()
    }

    /** Stored enrolment embeddings (persisted per utterance, crash-safe). */
    private fun loadEmbeddings(): List<FloatArray> {
        cachedEmbeddings?.let { return it }
        if (!voiceprintFile.exists()) return emptyList()
        return runCatching {
            val bytes = voiceprintFile.readBytes()
            require(bytes.size >= 4) { "corrupt voiceprint file" }
            val count = readIntLE(bytes, 0)
            require(count in 0..MAX_ENROLL_SAMPLES) { "corrupt voiceprint count: $count" }
            require(bytes.size == 4 + count * VoiceprintMath.EMBEDDING_DIM * 4) { "corrupt voiceprint size" }
            val list = ArrayList<FloatArray>(count)
            for (n in 0 until count) {
                val emb = FloatArray(VoiceprintMath.EMBEDDING_DIM)
                for (i in emb.indices) {
                    emb[i] = Float.fromBits(readIntLE(bytes, 4 + (n * VoiceprintMath.EMBEDDING_DIM + i) * 4))
                }
                list.add(emb)
            }
            list.toList()
        }.onFailure { Log.e(TAG, "Failed to read voiceprint", it) }.getOrDefault(emptyList())
            .also { cachedEmbeddings = it }
    }

    private fun saveEmbeddings(embeddings: List<FloatArray>) {
        val bytes = ByteArray(4 + embeddings.size * VoiceprintMath.EMBEDDING_DIM * 4)
        writeIntLE(bytes, 0, embeddings.size)
        for ((n, emb) in embeddings.withIndex()) {
            for (i in emb.indices) {
                writeIntLE(bytes, 4 + (n * VoiceprintMath.EMBEDDING_DIM + i) * 4, emb[i].toBits())
            }
        }
        voiceprintFile.writeBytes(bytes)
        cachedEmbeddings = embeddings
    }

    private fun readIntLE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeIntLE(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value shr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    companion object {
        private const val TAG = "AryaVerifier"
        const val SAMPLE_RATE_HZ = 16_000
        const val CAMPP_MODEL = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
        private const val VOICEPRINT_FILE = "arya_voiceprint.bin"
        /** Minimum utterances to enrol (3x "Arya" + varied commands). */
        const val MIN_ENROLL_SAMPLES = 7
        /** Extra utterances allowed to refine the voiceprint. */
        const val MAX_ENROLL_SAMPLES = 9
        /** Grey-zone floor: below this the speaker is not the owner. */
        const val GREY_THRESHOLD = 0.35f
        /** Shortest audio the extractor accepts (~0.5 s). */
        const val MIN_VERIFY_SAMPLES = 8_000
    }
}
