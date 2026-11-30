package dev.brantley.agentbridge.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.brantley.agentbridge.BridgeApp
import dev.brantley.agentbridge.data.AppSettings
import dev.brantley.agentbridge.voice.SherpaSpeakerVerifier
import dev.brantley.agentbridge.voice.VerifyResult
import dev.brantley.agentbridge.voice.VoiceModelManager
import dev.brantley.agentbridge.voice.VoiceRecorder
import dev.brantley.agentbridge.voice.VoiceService
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Arya setup: voice models, enrolment, and testing — the one screen
 * the owner uses to go from "installed" to "say Arya and it works".
 *
 * Order of operations:
 *  1. RECORD_AUDIO permission.
 *  2. Vosk STT models download (once, ~80 MB, with progress).
 *  3. Enrolment: 7 utterances (3x "Arya" + 4 commands, ~30 s). The
 *     three "Arya" clips are also saved as WAV files — they are the
 *     training material for the real "Arya" wake-word model (phase 2);
 *     until that model is trained the wake word is the dev stand-in
 *     "hey jarvis" (the screen says so plainly).
 *  4. "Test my voice": records 3 s and shows the verification score
 *     (PASS / grey zone / FAIL) so a bad enrolment is caught here,
 *     not at 2am when a command is ignored.
 *  5. "Start listening" flips the microphone foreground service on.
 *
 * Enrolment embeddings are persisted per utterance — killing the app
 * mid-enrolment loses nothing.
 */
@Composable
fun VoiceEnrollScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as BridgeApp
    val settings by app.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> micGranted = granted }
    // System-granted permissions (overlay, battery) are re-checked
    // whenever the screen comes back from the system settings.
    val lifecycleOwner = LocalLifecycleOwner.current
    var permTick by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val overlayGranted = remember(permTick) { Settings.canDrawOverlays(context) }
    val batteryOk = remember(permTick) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }
    var notifGranted by remember(permTick) {
        mutableStateOf(
            Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> notifGranted = granted }

    // Enrolment/test recording needs the mic to itself: while Arya is
    // listening, the wake-word engine holds its own AudioRecord and a
    // second record fails or captures silence on Samsung. Stop the
    // service first, run the recording, then restart it if it was on.
    suspend fun <T> withMicReleased(block: suspend () -> T): T {
        val wasListening = settings.voiceEnabled
        if (wasListening) {
            VoiceService.stop(context)
            app.settings.update { it.copy(voiceEnabled = false) }
            delay(1_200) // let the wake engine release its AudioRecord
        }
        return try {
            block()
        } finally {
            if (wasListening) {
                VoiceService.start(context)
                app.settings.update { it.copy(voiceEnabled = true) }
            }
        }
    }

    var downloadProgress by remember { mutableFloatStateOf(-1f) }
    var downloading by remember { mutableStateOf(false) }
    var downloadError by remember { mutableStateOf<String?>(null) }
    var recordingPrompt by remember { mutableStateOf<Int?>(null) }
    var enrollMessage by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    val verifier = remember { app.voiceEngines.createSpeakerVerifier() as SherpaSpeakerVerifier }
    var enrolledCount by remember { mutableStateOf(verifier.enrollmentCount) }
    val voskReady = VoiceModelManager.isVoskReady(context)
    val enrolled = enrolledCount >= SherpaSpeakerVerifier.MIN_ENROLL_SAMPLES

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    ) {
        TextButton(onClick = onBack) { Text("Back") }
        Text("Arya voice setup", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Say \"Arya\" and the phone listens — no app to open. Only your voice wakes it. " +
                "This screen gets you from installed to working in about two minutes.",
        )

        Text("1. Permissions Arya needs", style = MaterialTheme.typography.titleMedium)
        Text("Arya needs these to work — tap Allow for each one. You approve them yourself; nothing is granted silently.")
        if (micGranted) {
            Text("Microphone: granted.")
        } else {
            Text("Arya cannot hear anything without the microphone.")
            Button(onClick = { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }) {
                Text("Allow microphone")
            }
        }
        if (overlayGranted) {
            Text("Show over other apps: granted — the JARVIS screen can appear over the lock screen.")
        } else {
            Text("Show over other apps: needed so the JARVIS screen appears when Arya wakes.")
            Button(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }) { Text("Allow overlay") }
        }
        if (notifGranted) {
            Text("Notifications: granted.")
        } else if (Build.VERSION.SDK_INT >= 33) {
            Text("Notifications: needed so Arya's listening status stays visible.")
            Button(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                Text("Allow notifications")
            }
        }
        if (batteryOk) {
            Text("Battery: unrestricted — Android won't silence Arya after a few days.")
        } else {
            Text("Battery: Android may silence Arya after a few days unless this is allowed.")
            Button(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }) { Text("Allow unrestricted battery") }
        }

        Text("2. Voice models", style = MaterialTheme.typography.titleMedium)
        if (voskReady) {
            Text("Speech models: downloaded and ready.")
        } else {
            Text("The speech models (~80 MB) download once, then everything runs offline.")
            if (downloading) {
                if (downloadProgress >= 0f) LinearProgressIndicator(progress = { downloadProgress })
                Text("Downloading… ${(downloadProgress * 100).toInt()}%")
            } else {
                Button(onClick = {
                    downloading = true
                    downloadError = null
                    scope.launch(Dispatchers.IO) {
                        val ok = VoiceModelManager.ensureVoskModels(context) { p ->
                            scope.launch { downloadProgress = p }
                        }
                        withContext(Dispatchers.Main) {
                            downloading = false
                            if (!ok) downloadError = "Download failed — check the connection and try again."
                        }
                    }
                }) { Text("Download speech models") }
            }
            downloadError?.let { Text(it) }
        }
        Text(
            "Wake word today: the dev stand-in \"hey jarvis\" — the real \"Arya\" model is trained " +
                "from your voice in the next step (your \"Arya\" recordings below are saved for it).",
        )

        Text("3. Enrol your voice (${enrolledCount}/${SherpaSpeakerVerifier.MIN_ENROLL_SAMPLES})", style = MaterialTheme.typography.titleMedium)
        Text(
            "Say each line out loud, clearly, in your normal voice. " +
                "7 recordings make the voiceprint; 2 extra ones make it stronger. " +
                "Only your voice will wake Arya afterwards. " +
                "(Arya pauses listening while you record, so the mic is free.)",
        )
        ENROLL_PROMPTS.forEachIndexed { index, prompt ->
            val done = index < enrolledCount
            val isRecording = recordingPrompt == index
            Button(
                onClick = {
                    if (!micGranted || recordingPrompt != null) return@Button
                    recordingPrompt = index
                    enrollMessage = null
                    scope.launch {
                        val samples = withContext(Dispatchers.Default) {
                            withMicReleased { VoiceRecorder.record(RECORD_MS, app.voiceEngines.sharedMicLevel()) }
                        }
                        recordingPrompt = null
                        if (samples == null) {
                            enrollMessage = "Recording failed — try again."
                            return@launch
                        }
                        if (VoiceRecorder.rms(samples) < VoiceRecorder.MIN_AUDIBLE_RMS) {
                            enrollMessage = "I couldn't hear you — speak louder and try again."
                            return@launch
                        }
                        // Save the "Arya" clips: training material for the real wake-word model.
                        if (index < ARYA_PROMPT_COUNT) {
                            val dir = File(context.filesDir, "arya-samples").apply { mkdirs() }
                            VoiceRecorder.writeWav(File(dir, "arya_${index + 1}.wav"), samples)
                        }
                        val finished = withContext(Dispatchers.Default) { verifier.enroll(samples) }
                        enrolledCount = verifier.enrollmentCount
                        scope.launch {
                            app.settings.update { it.copy(voiceEnrolled = verifier.isEnrolled) }
                        }
                        enrollMessage = if (finished) {
                            "Voiceprint ready — only your voice wakes Arya now."
                        } else {
                            "Saved ${verifier.enrollmentCount}/${SherpaSpeakerVerifier.MIN_ENROLL_SAMPLES}."
                        }
                    }
                },
                // Enrolment is a guided sequence: record the next prompt.
                // (The checkmarks are the first N prompts, so out-of-order
                // recording would mislabel them.)
                enabled = micGranted && recordingPrompt == null &&
                    index == enrolledCount &&
                    enrolledCount < SherpaSpeakerVerifier.MAX_ENROLL_SAMPLES,
            ) {
                Text(
                    when {
                        done -> "✓ $prompt"
                        isRecording -> "Listening… say it now"
                        else -> "Record: $prompt"
                    },
                )
            }
        }
        enrollMessage?.let { Text(it) }
        if (enrolledCount in 1 until SherpaSpeakerVerifier.MIN_ENROLL_SAMPLES) {
            OutlinedButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.Default) { verifier.discardPendingEnrollments() }
                    enrolledCount = verifier.enrollmentCount
                    enrollMessage = "Enrolment restarted."
                }
            }) { Text("Start enrolment over") }
        }
        if (enrolled) {
            OutlinedButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.Default) { verifier.clearEnrollment() }
                    enrolledCount = verifier.enrollmentCount
                    app.settings.update { it.copy(voiceEnrolled = false) }
                    enrollMessage = "Voiceprint cleared — enrol again to use Arya."
                }
            }) { Text("Clear voiceprint and re-enrol") }
        }

        Text("4. Test my voice", style = MaterialTheme.typography.titleMedium)
        Text("Records 3 seconds and shows whether Arya recognises you — and how strongly.")
        Button(
            onClick = {
                if (!micGranted || testing) return@Button
                testing = true
                testResult = null
                scope.launch {
                    val samples = withContext(Dispatchers.Default) {
                        withMicReleased { VoiceRecorder.record(TEST_MS, app.voiceEngines.sharedMicLevel()) }
                    }
                    val result = if (samples == null) {
                        "Recording failed — try again."
                    } else if (VoiceRecorder.rms(samples) < VoiceRecorder.MIN_AUDIBLE_RMS) {
                        "I couldn't hear you — speak louder and try again."
                    } else {
                        val outcome = withContext(Dispatchers.Default) { verifier.verify(samples) }
                        when (outcome.result) {
                            VerifyResult.PASS -> "PASS — that's you (score %.2f).".format(outcome.score)
                            VerifyResult.UNCERTAIN -> "Grey zone (score %.2f) — Arya would ask you to repeat. Re-enrol with clearer recordings if this keeps happening.".format(outcome.score)
                            VerifyResult.FAIL -> "FAIL (score %.2f) — Arya would ignore this voice. Re-enrol, and check nobody else was speaking.".format(outcome.score)
                        }
                    }
                    testing = false
                    testResult = result
                }
            },
            enabled = enrolled && !testing,
        ) { Text(if (testing) "Listening…" else "Test my voice") }
        testResult?.let { Text(it) }

        Text("5. Start listening", style = MaterialTheme.typography.titleMedium)
        Text(
            "Arya listens in the background and on the lock screen. " +
                "After a reboot, tap the notification once to resume (Android does not let a microphone service restart itself). " +
                "Keep the app out of battery optimisation or Android may silence it after a few days — see Settings.",
        )
        if (settings.voiceEnabled) {
            Text("Arya listening: ON.")
            OutlinedButton(onClick = {
                VoiceService.stop(context)
                scope.launch { app.settings.update { it.copy(voiceEnabled = false) } }
            }) { Text("Stop listening") }
        } else {
            Button(
                onClick = {
                    VoiceService.start(context)
                    scope.launch { app.settings.update { it.copy(voiceEnabled = true) } }
                },
                enabled = micGranted && voskReady && enrolled,
            ) { Text("Start listening") }
            if (!micGranted || !voskReady || !enrolled) {
                Text("Finish steps 1–3 above first.")
            }
        }
    }
}

private const val RECORD_MS = 3_000
private const val TEST_MS = 3_000
private const val ARYA_PROMPT_COUNT = 3

private val ENROLL_PROMPTS = listOf(
    "Arya",
    "Arya",
    "Arya",
    "Arya, YouTube kholo",
    "Arya, WhatsApp par Ali ko hello bhejo",
    "Arya, Instagram kholo",
    "Arya, volume badhao",
    "Arya, UC Browser kholo",
    "Arya, Chrome kholo",
)
