package dev.brantley.agentbridge.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import dev.brantley.agentbridge.BridgeApp
import dev.brantley.agentbridge.car.CarBots
import dev.brantley.agentbridge.car.CarChatService
import dev.brantley.agentbridge.data.AppSettings
import dev.brantley.agentbridge.data.toSafety
import dev.brantley.agentbridge.pair.Pairing
import dev.brantley.agentbridge.safety.ArmedService
import dev.brantley.agentbridge.safety.Policy
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(onBack: () -> Unit, onVoice: () -> Unit = {}) {
    val context = LocalContext.current
    val app = context.applicationContext as BridgeApp
    val settings by app.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    var extra by remember { mutableStateOf("") }
    var idle by remember(settings.idleTimeoutMin) { mutableFloatStateOf(settings.idleTimeoutMin.toFloat()) }
    var session by remember(settings.sessionTimeoutMin) { mutableFloatStateOf(settings.sessionTimeoutMin.toFloat()) }
    var confirmStayArmed by remember { mutableStateOf(false) }
    var botsText by remember(settings.carBots) { mutableStateOf(settings.carBots) }
    if (confirmStayArmed) {
        AlertDialog(
            onDismissRequest = { confirmStayArmed = false },
            title = { Text("Stay armed until you disarm?") },
            text = {
                Text(
                    "The idle timeout and session cap will not end the session. Your agent can keep asking to use " +
                        "the screen until you tap Stop on the notification, the Quick Settings tile, or Disarm here. " +
                        "Confirm prompts, the denylist, and redaction still apply.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmStayArmed = false
                    scope.launch {
                        save(app, settings.copy(stayArmed = true))
                        if (app.core.armed.value) ArmedService.start(context)
                    }
                }) { Text("Stay armed") }
            },
            dismissButton = { TextButton(onClick = { confirmStayArmed = false }) { Text("Cancel") } },
        )
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    ) {
        TextButton(onClick = onBack) { Text("Back") }
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        Text("Arya voice", style = MaterialTheme.typography.titleMedium)
        Text(
            when {
                settings.voiceEnabled && settings.voiceEnrolled -> "Arya listening: ON — only your voice wakes it."
                settings.voiceEnrolled -> "Voice enrolled. Listening is off."
                else -> "Voice not set up yet — enrol your voice first."
            },
        )
        Button(onClick = onVoice) { Text("Arya voice setup") }
        var wake by remember(settings.wakeSensitivity) { mutableFloatStateOf(settings.wakeSensitivity) }
        Text("Wake sensitivity ${"%.2f".format(wake)} — higher means fewer false wakes, but you may need to say \"Arya\" more clearly.")
        Slider(value = wake, onValueChange = { wake = it }, valueRange = 0.2f..0.9f, onValueChangeFinished = {
            scope.launch { save(app, settings.copy(wakeSensitivity = wake)) }
        })
        var threshold by remember(settings.voiceThreshold) { mutableFloatStateOf(settings.voiceThreshold) }
        Text("Voice match ${"%.2f".format(threshold)} — higher means Arya is stricter about it being your voice.")
        Slider(value = threshold, onValueChange = { threshold = it }, valueRange = 0.2f..0.9f, onValueChangeFinished = {
            scope.launch { save(app, settings.copy(voiceThreshold = threshold)) }
        })
        Text("Confirm mode")
        ModeButton("Off", settings.confirmMode == "off") { scope.launch { save(app, settings.copy(confirmMode = "off")) } }
        ModeButton("Writes", settings.confirmMode == "writes") { scope.launch { save(app, settings.copy(confirmMode = "writes")) } }
        ModeButton("Every action", settings.confirmMode == "every") { scope.launch { save(app, settings.copy(confirmMode = "every")) } }
        Text("Settings always asks, and a five-minute approval does not cover it.")
        val todayGranted = settings.dailyGrantDate.isNotBlank() && settings.dailyGrantDate == LocalDate.now().toString()
        Text(
            if (todayGranted) {
                "Today's approval: granted until midnight. No confirm prompts will appear today."
            } else {
                "Today's approval: not granted. The next confirm prompt offers 'Approve today' — one tap, then no more prompts today."
            },
        )
        if (todayGranted) {
            OutlinedButton(onClick = {
                scope.launch { save(app, settings.copy(dailyGrantDate = "")) }
            }) { Text("Revoke today's approval") }
        }
        Text("Idle timeout ${idle.toInt()} min")
        Slider(value = idle, onValueChange = { idle = it }, valueRange = 1f..60f, steps = 58, onValueChangeFinished = {
            scope.launch { save(app, settings.copy(idleTimeoutMin = idle.toInt())) }
        })
        Text("Session cap ${session.toInt()} min")
        Slider(value = session, onValueChange = { session = it }, valueRange = 5f..240f, onValueChangeFinished = {
            scope.launch { save(app, settings.copy(sessionTimeoutMin = session.toInt())) }
        })
        RowSwitch("Stay armed until I disarm", settings.stayArmed) { on ->
            if (on) {
                confirmStayArmed = true
            } else {
                scope.launch {
                    save(app, settings.copy(stayArmed = false))
                    if (app.core.armed.value) ArmedService.start(context)
                }
            }
        }
        Text(
            if (settings.stayArmed) {
                "On: timeouts are off. The armed notification stays up until you stop it."
            } else {
                "Off: the idle timeout and session cap disarm the phone."
            },
        )
        RowSwitch("Disarm when the screen locks", settings.disarmOnLock) {
            scope.launch { save(app, settings.copy(disarmOnLock = it)) }
        }
        RowSwitch("Allow screenshots", settings.screenshotsEnabled) {
            scope.launch { save(app, settings.copy(screenshotsEnabled = it)) }
        }
        Text("Screenshots stay off until you enable them. Secure screens still fail.")
        Text("Car chat (Android Auto)", style = MaterialTheme.typography.titleMedium)
        Text("Talk to your agents by voice in the car. Each name below shows up as its own conversation.")
        RowSwitch("Car chat", settings.carChatEnabled) { on ->
            scope.launch {
                save(app, settings.copy(carChatEnabled = on))
                if (on) {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        (context as? android.app.Activity)?.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
                    }
                    CarChatService.start(context)
                } else {
                    app.car.onSettingsDisabled(CarBots.parse(settings.carBots))
                    CarChatService.stop(context)
                }
            }
        }
        OutlinedTextField(
            value = botsText,
            onValueChange = { botsText = it },
            label = { Text("Bot names, one per line") },
            minLines = 2,
        )
        Button(onClick = {
            scope.launch {
                val names = CarBots.parse(botsText).joinToString("\n")
                app.car.notifier.cancelAll(CarBots.parse(settings.carBots))
                save(app, settings.copy(carBots = names))
                botsText = names
                if (settings.carChatEnabled) CarChatService.restart(context)
            }
        }) { Text("Save bot names") }
        Text("Car messages are text between you and your agents. Phone control still needs Arm and its safety checks.")
        Text("Denylist", style = MaterialTheme.typography.titleMedium)
        Text("Locked rows stay blocked. Deny wins over anything the agent asks.")
        Policy.displayDeny(settings.toSafety()).forEach { (pkg, locked) ->
            Text(if (locked) "$pkg  · locked" else pkg)
            if (!locked) {
                TextButton(onClick = {
                    scope.launch {
                        val next =
                            if (pkg in Policy.STARTER_DENY) {
                                settings.copy(removedDefaults = settings.removedDefaults + pkg, extraDeny = settings.extraDeny - pkg)
                            } else {
                                settings.copy(extraDeny = settings.extraDeny - pkg)
                            }
                        save(app, next)
                    }
                }) { Text("Remove $pkg") }
            }
        }
        OutlinedTextField(value = extra, onValueChange = { extra = it }, label = { Text("Add package") })
        Button(onClick = {
            val pkg = extra.trim()
            if (pkg.isNotEmpty()) {
                scope.launch {
                    save(app, settings.copy(extraDeny = settings.extraDeny + pkg, removedDefaults = settings.removedDefaults - pkg))
                    extra = ""
                }
            }
        }) { Text("Add to denylist") }
        OutlinedButton(onClick = {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
            context.startActivity(intent)
        }) { Text("Ask to ignore battery optimizations") }
        Button(onClick = {
            val app = context.applicationContext as BridgeApp
            app.session.hangUp()
            ArmedService.stop(context)
            app.port.service?.disableSelf()
        }) { Text("Stop and turn off accessibility") }
        OutlinedButton(onClick = {
            scope.launch {
                val token = app.tokens.get()
                val current = app.settings.settings.first()
                if (!token.isNullOrBlank() && current.relayUrl.isNotBlank() && current.room.isNotBlank()) {
                    Pairing.revoke(current.relayUrl, current.room, token)
                }
                app.tokens.clear()
                app.audit.clear()
                app.core.disarm()
                app.session.hangUp()
                ArmedService.stop(context)
                app.settings.update { it.copy(relayUrl = "", room = "", paired = false, dailyGrantDate = "") }
                app.core.config = app.core.config.copy(dailyGrantDate = "")
            }
        }) { Text("Unpair and clear the audit log") }
    }
}

@Composable
private fun ModeButton(label: String, selected: Boolean, onClick: () -> Unit) {
    if (selected) Button(onClick = onClick) { Text(label) } else OutlinedButton(onClick = onClick) { Text(label) }
}

@Composable
private fun RowSwitch(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Text(label)
    Switch(checked = checked, onCheckedChange = onChecked)
}

private suspend fun save(app: BridgeApp, settings: AppSettings) {
    app.settings.update { settings }
    app.core.config = settings.toSafety()
}
