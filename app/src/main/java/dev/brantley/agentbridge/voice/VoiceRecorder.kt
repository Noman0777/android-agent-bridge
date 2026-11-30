package dev.brantley.agentbridge.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Records a fixed-length 16 kHz mono int16 PCM clip for enrolment and
 * voice testing. Used by the Arya enrolment screen only — the
 * always-on path uses [OpenWakeWordEngine]'s own AudioRecord and the
 * command path uses [VoskRecognizer]'s.
 *
 * [record] runs on the calling coroutine (it blocks reading the mic)
 * and returns null when recording fails (mic busy / permission
 * missing). Callers should request RECORD_AUDIO first.
 */
object VoiceRecorder {
    private const val TAG = "AryaRecorder"
    const val SAMPLE_RATE_HZ = 16_000
    /** RMS floor for a usable recording: speech is ~0.02-0.3, a
     * silent/failed capture sits below ~0.005. Below this the clip is
     * rejected ("I couldn't hear you") instead of enrolling a garbage
     * voiceprint from silence. */
    const val MIN_AUDIBLE_RMS = 0.008f

    /** RMS level 0..1 of 16-bit PCM (normalised to [-1, 1]). */
    fun rms(samples: ShortArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) {
            val v = s / 32768.0
            sum += v * v
        }
        return kotlin.math.sqrt(sum / samples.size).toFloat()
    }

    /**
     * Record [durationMs] of audio. [onLevel] reports the live mic
     * level 0..1 for a recording meter. Returns the PCM samples, or
     * null on failure. Cancellation stops the recording early and
     * returns what was captured so far (empty = null).
     */
    suspend fun record(
        durationMs: Int,
        micLevel: MicLevel? = null,
        onLevel: ((Float) -> Unit)? = null,
    ): ShortArray? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.e(TAG, "AudioRecord.getMinBufferSize failed: $minBuf")
            return null
        }
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            (minBuf * 2).coerceAtLeast(2048),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialise")
            record.release()
            return null
        }
        val wantSamples = durationMs * SAMPLE_RATE_HZ / 1000
        val out = ArrayList<Short>(wantSamples)
        val chunk = ShortArray(1280)
        val context = currentCoroutineContext()
        try {
            record.startRecording()
            while (out.size < wantSamples && context.isActive) {
                val read = record.read(chunk, 0, minOf(chunk.size, wantSamples - out.size))
                if (read < 0) {
                    Log.w(TAG, "AudioRecord.read error: $read")
                    break
                }
                if (read == 0) continue
                for (i in 0 until read) out.add(chunk[i])
                micLevel?.updateFrom(chunk, read)
                onLevel?.invoke(micLevel?.level ?: 0f)
            }
        } catch (e: CancellationException) {
            Log.d(TAG, "Recording cancelled after ${out.size} samples.")
        } catch (e: Exception) {
            Log.e(TAG, "Recording failed", e)
            return null
        } finally {
            runCatching { record.stop() }
            record.release()
        }
        return out.toShortArray().takeIf { it.isNotEmpty() }
    }

    /** Writes 16 kHz mono int16 PCM as a WAV file (for the Arya wake-model training samples). */
    fun writeWav(file: java.io.File, samples: ShortArray) {
        val dataSize = samples.size * 2
        val header = ByteArray(44)
        fun str(offset: Int, s: String) {
            s.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
        }
        fun intLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            header[offset + 2] = ((value shr 16) and 0xFF).toByte()
            header[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun shortLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        str(0, "RIFF")
        intLE(4, 36 + dataSize)
        str(8, "WAVE")
        str(12, "fmt ")
        intLE(16, 16)
        shortLE(20, 1) // PCM
        shortLE(22, 1) // mono
        intLE(24, SAMPLE_RATE_HZ)
        intLE(28, SAMPLE_RATE_HZ * 2)
        shortLE(32, 2)
        shortLE(34, 16)
        str(36, "data")
        intLE(40, dataSize)
        file.outputStream().use { out ->
            out.write(header)
            val bytes = ByteArray(dataSize)
            for (i in samples.indices) {
                bytes[i * 2] = (samples[i].toInt() and 0xFF).toByte()
                bytes[i * 2 + 1] = ((samples[i].toInt() shr 8) and 0xFF).toByte()
            }
            out.write(bytes)
        }
    }
}
