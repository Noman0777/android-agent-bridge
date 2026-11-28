package dev.brantley.agentbridge.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceprintMathTest {
    @Test
    fun cosineIdenticalIsOne() {
        val a = floatArrayOf(1f, 2f, 3f, 4f)
        assertEquals(1f, VoiceprintMath.cosineSimilarity(a, a.copyOf()), 0.0001f)
    }

    @Test
    fun cosineOrthogonalIsZero() {
        val a = floatArrayOf(1f, 0f, 0f)
        val b = floatArrayOf(0f, 1f, 0f)
        assertEquals(0f, VoiceprintMath.cosineSimilarity(a, b), 0.0001f)
    }

    @Test
    fun cosineOppositeIsMinusOne() {
        val a = floatArrayOf(1f, 2f)
        val b = floatArrayOf(-1f, -2f)
        assertEquals(-1f, VoiceprintMath.cosineSimilarity(a, b), 0.0001f)
    }

    @Test
    fun cosineIsScaleInvariant() {
        val a = floatArrayOf(1f, 2f, 3f)
        val b = floatArrayOf(10f, 20f, 30f)
        assertEquals(1f, VoiceprintMath.cosineSimilarity(a, b), 0.0001f)
    }

    @Test
    fun meanEmbeddingIsNormalised() {
        val mean = VoiceprintMath.meanEmbedding(
            listOf(
                floatArrayOf(3f, 0f, 0f),
                floatArrayOf(0f, 4f, 0f),
            ),
        )
        // Mean (1.5, 2, 0), normalised -> (0.6, 0.8, 0).
        assertEquals(0.6f, mean[0], 0.0001f)
        assertEquals(0.8f, mean[1], 0.0001f)
        assertEquals(0f, mean[2], 0.0001f)
        var norm = 0.0
        for (v in mean) norm += v.toDouble() * v.toDouble()
        assertEquals(1.0, norm, 0.0001)
    }

    @Test
    fun mapScoreBands() {
        assertEquals(VerifyResult.PASS, VoiceprintMath.mapScore(0.9f, 0.5f, 0.35f))
        assertEquals(VerifyResult.PASS, VoiceprintMath.mapScore(0.5f, 0.5f, 0.35f))
        assertEquals(VerifyResult.UNCERTAIN, VoiceprintMath.mapScore(0.49f, 0.5f, 0.35f))
        assertEquals(VerifyResult.UNCERTAIN, VoiceprintMath.mapScore(0.35f, 0.5f, 0.35f))
        assertEquals(VerifyResult.FAIL, VoiceprintMath.mapScore(0.34f, 0.5f, 0.35f))
        assertEquals(VerifyResult.FAIL, VoiceprintMath.mapScore(-0.2f, 0.5f, 0.35f))
    }

    @Test
    fun meanEmbeddingRejectsMismatchedDims() {
        var threw = false
        try {
            VoiceprintMath.meanEmbedding(listOf(floatArrayOf(1f, 2f), floatArrayOf(1f, 2f, 3f)))
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }
}
