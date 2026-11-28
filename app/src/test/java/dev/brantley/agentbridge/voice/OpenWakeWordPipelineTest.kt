package dev.brantley.agentbridge.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the pure openWakeWord streaming pipeline, with fake
 * inference lambdas standing in for the ONNX Runtime sessions.
 * The real models were validated separately against the reference
 * Python implementation (see V04-DESIGN.md); these tests pin the
 * buffer/warm-up/debounce behaviour of the port.
 */
class OpenWakeWordPipelineTest {
    private val chunk = ShortArray(OpenWakeWordPipeline.CHUNK_SAMPLES) { 1000 }

    /** Fake mel: 8 frames of 32 bins per chunk (as the real model returns for 1760 samples). */
    private val fakeMel: (FloatArray) -> Array<FloatArray> = { samples ->
        // The mel model sees the last (chunk + 480) samples.
        assertTrue(samples.size in 1280..1760)
        Array(8) { FloatArray(OpenWakeWordPipeline.MEL_BINS) { 0.5f } }
    }
    private val fakeEmb: (Array<FloatArray>) -> FloatArray = { window ->
        assertEquals(OpenWakeWordPipeline.MEL_WINDOW_FRAMES, window.size)
        FloatArray(OpenWakeWordPipeline.EMBEDDING_DIM) { 0.1f }
    }

    private fun pipeline(score: Float, threshold: Float = 0.5f): OpenWakeWordPipeline =
        OpenWakeWordPipeline(fakeMel, fakeEmb, { score }, threshold)

    @Test
    fun noDetectionBeforeWarmup() {
        // The first 5 classifier runs are forced to 0, even with a
        // perfect score — the reference's warm-up rule.
        val pipe = pipeline(score = 0.99f)
        var fired = false
        // 16 chunks fill the classifier window; runs 1-5 are warm-up,
        // so 20 chunks cover exactly the warm-up runs and no more.
        repeat(20) { i ->
            fired = fired || pipe.feed(chunk, 1_000_000L + i * 80L)
        }
        assertFalse("must not fire during warm-up", fired)
    }

    @Test
    fun firesAboveThresholdAfterWarmup() {
        val pipe = pipeline(score = 0.9f)
        var firedAt = -1
        for (i in 0 until 30) {
            if (pipe.feed(chunk, 1_000_000L + i * 80L)) {
                firedAt = i
                break
            }
        }
        assertTrue("must fire once warm", firedAt >= 0)
        assertEquals(0.9f, pipe.lastScore, 0.001f)
    }

    @Test
    fun staysSilentBelowThreshold() {
        val pipe = pipeline(score = 0.4f)
        var fired = false
        repeat(30) { i ->
            fired = fired || pipe.feed(chunk, 1_000_000L + i * 80L)
        }
        assertFalse(fired)
        assertEquals(0.4f, pipe.lastScore, 0.001f)
    }

    @Test
    fun debounceSuppressesImmediateRefire() {
        val pipe = pipeline(score = 0.9f)
        var fires = 0
        // 40 chunks = 3.2 s of audio: first fire, then silence for the
        // 1.2 s debounce, then a second fire is allowed.
        for (i in 0 until 40) {
            if (pipe.feed(chunk, 1_000_000L + i * 80L)) fires++
        }
        assertEquals(2, fires)
    }

    @Test
    fun recentAudioReturnsLastSamples() {
        val pipe = OpenWakeWordPipeline(fakeMel, fakeEmb, { 0f })
        val first = ShortArray(OpenWakeWordPipeline.CHUNK_SAMPLES) { 111 }
        val second = ShortArray(OpenWakeWordPipeline.CHUNK_SAMPLES) { 222 }
        pipe.feed(first, 1_000_000L)
        pipe.feed(second, 1_000_080L)
        val audio = pipe.recentAudio(80)
        assertEquals(OpenWakeWordPipeline.CHUNK_SAMPLES, audio.size)
        assertTrue(audio.all { it == 222.toShort() })
    }

    @Test
    fun resetClearsState() {
        val pipe = pipeline(score = 0.9f)
        repeat(25) { i -> pipe.feed(chunk, 1_000_000L + i * 80L) }
        assertTrue(pipe.lastScore > 0f)
        pipe.reset()
        assertEquals(0f, pipe.lastScore, 0.001f)
        var fired = false
        repeat(16) { i ->
            fired = fired || pipe.feed(chunk, 2_000_000L + i * 80L)
        }
        assertFalse("warm-up must apply again after reset", fired)
    }

    @Test
    fun melInputIsRawInt16AsFloat() {
        // The mel model takes int16 values cast to float32 — NOT
        // normalised to [-1, 1]. A chunk of 1000s must arrive as 1000f.
        var seen: FloatArray? = null
        val pipe = OpenWakeWordPipeline(
            mel = { samples ->
                seen = samples
                Array(8) { FloatArray(OpenWakeWordPipeline.MEL_BINS) { 0.5f } }
            },
            emb = fakeEmb,
            cls = { 0f },
        )
        pipe.feed(chunk, 1_000_000L)
        val input = seen!!
        assertTrue(input.all { it == 1000f })
        // First chunk: only 1280 samples exist, so no 480 overlap yet.
        assertEquals(1280, input.size)
    }
}
