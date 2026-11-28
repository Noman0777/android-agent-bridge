package dev.brantley.agentbridge.voice

import kotlin.math.sqrt

/**
 * Pure speaker-verification maths — no Android classes, no models,
 * fully unit-testable on the JVM.
 *
 * A voiceprint is the mean of the enrolled 192-dim CAM++ embeddings,
 * L2-normalised. Verification is the cosine similarity between a fresh
 * embedding and the stored voiceprint, mapped to PASS / UNCERTAIN /
 * FAIL by two thresholds:
 *
 *  - score >= passThreshold  -> PASS (it is the owner)
 *  - greyThreshold <= score < passThreshold -> UNCERTAIN (ask to repeat)
 *  - score < greyThreshold   -> FAIL (not the owner — stay silent)
 *
 * The defaults (pass 0.5, grey 0.35) are STARTING POINTS, not measured
 * constants: they must be calibrated on the owner's phone with his
 * voice and a few household impostors (see V04-DESIGN.md §"Speaker
 * verification — calibration"). On synthetic tones the same-speaker
 * pair scored 0.98 and a different "speaker" 0.87 — tones are far more
 * alike than real voices, so do not read a production threshold off
 * that run.
 */
object VoiceprintMath {
    /** CAM++ embedding dimension. */
    const val EMBEDDING_DIM = 192

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "embeddings must have the same dimension" }
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            normA += x * x
            normB += y * y
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom == 0.0) 0f else (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    /** Mean of several embeddings, L2-normalised — the stored voiceprint. */
    fun meanEmbedding(embeddings: List<FloatArray>): FloatArray {
        require(embeddings.isNotEmpty()) { "need at least one embedding to enrol" }
        val dim = embeddings.first().size
        val mean = FloatArray(dim)
        for (emb in embeddings) {
            require(emb.size == dim) { "all embeddings must have the same dimension" }
            for (i in 0 until dim) mean[i] += emb[i]
        }
        val inv = 1f / embeddings.size
        for (i in 0 until dim) mean[i] *= inv
        return normalise(mean)
    }

    fun normalise(embedding: FloatArray): FloatArray {
        var norm = 0.0
        for (v in embedding) norm += v.toDouble() * v.toDouble()
        val inv = if (norm == 0.0) 0.0 else 1.0 / sqrt(norm)
        return FloatArray(embedding.size) { (embedding[it] * inv).toFloat() }
    }

    fun mapScore(score: Float, passThreshold: Float, greyThreshold: Float): VerifyResult =
        when {
            score >= passThreshold -> VerifyResult.PASS
            score >= greyThreshold -> VerifyResult.UNCERTAIN
            else -> VerifyResult.FAIL
        }
}
