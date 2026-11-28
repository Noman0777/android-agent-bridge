package dev.brantley.agentbridge.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import org.vosk.Model
import org.vosk.Recognizer
import kotlin.concurrent.thread

/**
 * On-device speech-to-text for one command utterance, built on Vosk
 * (Apache 2.0) — fully offline, no account, no key.
 *
 * TWO models run in parallel over the same mic stream, because no
 * free Hinglish model exists and one model = one language:
 *  - English: `vosk-model-small-en-us-0.15` (9.85% WER on LibriSpeech)
 *  - Hindi: `vosk-model-small-hi-0.22` (20.89% WER; outputs Devanagari)
 * The models are downloaded once from alphacephei.com by
 * [VoiceModelManager] (they are ~70 MB extracted each — too big to
 * ship in the APK) and live in the app's private files.
 *
 * A single AudioRecord feeds both recognisers the same 1280-sample
 * chunks. Partials come from whichever model currently has the longer
 * transcript; the final result is the longer of the two transcripts
 * (ties prefer English — see [VoskResult]). The Devanagari output of
 * the Hindi model is transliterated by [CommandRouter]'s word map,
 * so "यूट्यूब खोलो" routes the same as "youtube kholo".
 *
 * Endpoint: Vosk's `acceptWaveForm` returns true when it hears the
 * end of an utterance. A 10 s cap (the COMMAND phase timeout) and
 * [stopListening] end the capture the same way. The full utterance
 * PCM is returned with the transcript — the verifier needs the audio,
 * a transcript alone cannot prove who spoke.
 */
class VoskRecognizer(
    context: Context,
    private val micLevel: MicLevel,
) : SpeechRecognizer {
    private val appContext = context.applicationContext
    private var listenThread: Thread? = null
    @Volatile
    private var running = false
    @Volatile
    private var _isListening = false
    override val isListening: Boolean get() = _isListening

    private var modelEn: Model? = null
    private var modelHi: Model? = null
    private var recognizerEn: Recognizer? = null
    private var recognizerHi: Recognizer? = null

    override fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (text: String, audio: ShortArray) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (running) return
        val enDir = VoiceModelManager.voskModelDir(appContext, VoiceModelManager.VOSK_EN)
        val hiDir = VoiceModelManager.voskModelDir(appContext, VoiceModelManager.VOSK_HI)
        if (!VoiceModelManager.isVoskReady(appContext)) {
            onError("Voice models are still downloading — open Arya settings and wait for the download to finish.")
            return
        }
        try {
            modelEn = Model(enDir.absolutePath)
            recognizerEn = Recognizer(modelEn, SAMPLE_RATE.toFloat())
            // The Hindi model is best-effort: if it fails to load, the
            // English model still serves the command alone.
            runCatching {
                modelHi = Model(hiDir.absolutePath)
                recognizerHi = Recognizer(modelHi, SAMPLE_RATE.toFloat())
            }.onFailure { Log.w(TAG, "Hindi Vosk model failed to load — English only.", it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load Vosk models", e)
            onError("Voice engine failed to start (${e.message}).")
            release()
            return
        }
        running = true
        _isListening = true
        listenThread = thread(name = "arya-stt", isDaemon = true) {
            runLoop(onPartial, onFinal, onError)
        }
    }

    override fun stopListening() {
        running = false
        listenThread?.join(1000)
        listenThread = null
        _isListening = false
    }

    override fun release() {
        stopListening()
        runCatching { recognizerEn?.close() }
        runCatching { recognizerHi?.close() }
        runCatching { modelEn?.close() }
        runCatching { modelHi?.close() }
        recognizerEn = null
        recognizerHi = null
        modelEn = null
        modelHi = null
    }

    private fun runLoop(
        onPartial: (String) -> Unit,
        onFinal: (text: String, audio: ShortArray) -> Unit,
        onError: (String) -> Unit,
    ) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onError("Microphone unavailable.")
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
            record.release()
            onError("Microphone unavailable.")
            return
        }
        val recEn = recognizerEn ?: return
        val audio = ArrayList<Short>(SAMPLE_RATE * MAX_SECONDS)
        try {
            record.startRecording()
            val chunk = ShortArray(CHUNK)
            val startedAt = System.currentTimeMillis()
            var utteranceDone = false
            while (running && !utteranceDone) {
                val read = record.read(chunk, 0, CHUNK)
                if (read < 0) continue
                if (read == 0) continue
                micLevel.updateFrom(chunk, read)
                for (i in 0 until read) audio.add(chunk[i])
                val doneEn = recEn.acceptWaveForm(chunk, read)
                var doneHi = false
                recognizerHi?.let { doneHi = it.acceptWaveForm(chunk, read) }
                // Live partial: the longer transcript wins.
                val partial = VoskResult.pickBest(
                    VoskResult.partialText(recEn.partialResult),
                    recognizerHi?.let { VoskResult.partialText(it.partialResult) } ?: "",
                )
                if (partial.isNotBlank()) onPartial(partial)
                utteranceDone = doneEn || doneHi
                if (System.currentTimeMillis() - startedAt > MAX_SECONDS * 1000L) {
                    Log.d(TAG, "Command capture hit the ${MAX_SECONDS}s cap.")
                    utteranceDone = true
                }
            }
            val text = VoskResult.pickBest(
                VoskResult.finalText(recEn.finalResult),
                recognizerHi?.let { VoskResult.finalText(it.finalResult) } ?: "",
            )
            Log.d(TAG, "STT final: \"$text\" (${audio.size} samples)")
            onFinal(text, audio.toShortArray())
        } catch (e: Exception) {
            Log.e(TAG, "STT loop died", e)
            onError("Voice engine failed (${e.message}).")
        } finally {
            runCatching { record.stop() }
            record.release()
            _isListening = false
        }
    }

    companion object {
        private const val TAG = "AryaStt"
        const val SAMPLE_RATE = 16_000
        private const val CHUNK = 1280
        /** Longest single command capture (matches the COMMAND timeout). */
        const val MAX_SECONDS = 10
    }
}
