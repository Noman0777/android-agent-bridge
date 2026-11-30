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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(onBack: () -> Unit, onVoice: () -> Unit = {}) {
    val context = LocalContext.current
    val app = context.applicationContext as BridgeApp
    val settings by app.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    var extra by remember { mutableStateOf("") }
    var botsText by remember(settings.carBots) { mutableStateOf(settings.carBots) }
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
        // No tuning here on purpose: sensitivity, confirm prompts,
        // timeouts, staying armed and the screen-lock behaviour are
        // all set for you (stay armed ON, never disarm on lock,
        // confirm OFF). Arya just works.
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
private fun RowSwitch(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Text(label)
    Switch(checked = checked, onCheckedChange = onChecked)
}

private suspend fun save(app: BridgeApp, settings: AppSettings) {
    app.settings.update { settings }
    app.core.config = settings.toSafety()
}
