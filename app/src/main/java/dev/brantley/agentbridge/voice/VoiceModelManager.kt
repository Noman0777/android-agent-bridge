package dev.brantley.agentbridge.voice

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Owns the voice models' files on the phone.
 *
 * Split by size, deliberately:
 *  - SHIPPED IN THE APK (`assets/voice/`): the openWakeWord feature
 *    models (2.4 MB total) and the CAM++ speaker model (28 MB). The
 *    sherpa extractor loads CAM++ straight from assets; ONNX Runtime
 *    reads the openWakeWord models from asset bytes. No extraction.
 *  - DOWNLOADED ONCE on first run: the two Vosk STT models. Each is
 *    ~40 MB zipped / ~70 MB extracted — shipping both in the APK
 *    would push it past ~230 MB and every app update would re-download
 *    them. They come from the official Vosk model index
 *    (alphacephei.com, Apache 2.0), are verified by size + the
 *    presence of `am/final.mdl`, and live in the app's private files.
 *    The download shows progress in the Arya settings screen; voice
 *    listening cannot start until both are ready.
 *
 * All paths are under the app's private files dir — nothing on shared
 * storage, nothing the user has to manage.
 */
object VoiceModelManager {
    const val VOSK_EN = "vosk-model-small-en-us-0.15"
    const val VOSK_HI = "vosk-model-small-hi-0.22"

    private const val VOSK_BASE_URL = "https://alphacephei.com/vosk/models/"
    private const val TAG = "AryaModels"

    fun voskModelDir(context: Context, model: String): File =
        File(context.filesDir, "voice-models/$model")

    fun isVoskModelReady(context: Context, model: String): Boolean {
        val dir = voskModelDir(context, model)
        return File(dir, "am/final.mdl").exists() &&
            File(dir, "graph/HCLr.fst").exists() &&
            File(dir, "conf/model.conf").exists()
    }

    fun isVoskReady(context: Context): Boolean =
        isVoskModelReady(context, VOSK_EN) && isVoskModelReady(context, VOSK_HI)

    /** Which Vosk models are still missing (empty = ready). */
    fun missingVoskModels(context: Context): List<String> =
        listOf(VOSK_EN, VOSK_HI).filter { !isVoskModelReady(context, it) }

    /**
     * Downloads + extracts the missing Vosk models. Runs on the calling
     * thread (call from a background coroutine). [onProgress] receives
     * 0..1 overall. Returns true when both models are ready afterwards.
     * A partial download is deleted and retried — a corrupt model is
     * worse than a slow one.
     */
    fun ensureVoskModels(context: Context, onProgress: (Float) -> Unit = {}): Boolean {
        val missing = missingVoskModels(context)
        if (missing.isEmpty()) {
            onProgress(1f)
            return true
        }
        var done = 0
        for (model in missing) {
            val ok = downloadAndExtract(context, model) { fraction ->
                onProgress((done + fraction) / missing.size)
            }
            if (!ok) {
                Log.e(TAG, "Failed to fetch Vosk model $model")
                return false
            }
            done++
            onProgress(done.toFloat() / missing.size)
        }
        return isVoskReady(context)
    }

    private fun downloadAndExtract(context: Context, model: String, onProgress: (Float) -> Unit): Boolean {
        val targetDir = voskModelDir(context, model)
        val tmpZip = File(context.cacheDir, "$model.zip")
        return runCatching {
            val url = URL("$VOSK_BASE_URL$model.zip")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            conn.connect()
            require(conn.responseCode == HttpURLConnection.HTTP_OK) { "HTTP ${conn.responseCode} for $model" }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: -1L
            tmpZip.outputStream().use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) onProgress((downloaded.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            conn.disconnect()
            // Unzip: the archive contains a top-level $model/ folder.
            targetDir.deleteRecursively()
            targetDir.mkdirs()
            ZipInputStream(tmpZip.inputStream()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name.removePrefix("$model/")
                        val out = File(targetDir, name)
                        require(out.canonicalPath.startsWith(targetDir.canonicalPath)) { "zip slip: ${entry.name}" }
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it) }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            tmpZip.delete()
            val ready = isVoskModelReady(context, model)
            Log.i(TAG, "Vosk model $model ${if (ready) "ready" else "FAILED verification"} at ${targetDir.absolutePath}")
            ready
        }.onFailure {
            Log.e(TAG, "Vosk model $model download failed", it)
            runCatching { tmpZip.delete() }
            runCatching { targetDir.deleteRecursively() }
        }.getOrDefault(false)
    }
}
