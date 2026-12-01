package dev.brantley.agentbridge.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.brantley.agentbridge.safety.ConfirmMode
import dev.brantley.agentbridge.safety.SafetyConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore(name = "agent_bridge_settings")

data class AppSettings(
    val relayUrl: String = "",
    val room: String = "",
    val paired: Boolean = false,
    val confirmMode: String = "off",
    val idleTimeoutMin: Int = 10,
    val sessionTimeoutMin: Int = 60,
    // Hardcoded by design (v0.4.1): the Settings screen no longer
    // exposes these — Arya stays armed until the owner disarms it and
    // never disarms on screen lock. Fresh installs get these values;
    // existing installs keep what they already stored.
    val disarmOnLock: Boolean = false,
    val screenshotsEnabled: Boolean = false,
    val removedDefaults: Set<String> = emptySet(),
    val extraDeny: Set<String> = emptySet(),
    val stayArmed: Boolean = true,
    val dailyGrantDate: String = "",
    val carChatEnabled: Boolean = false,
    val carBots: String = CarBotsDefault,
    // Arya voice layer (v0.4.0).
    val voiceEnabled: Boolean = false,
    val voiceEnrolled: Boolean = false,
    val wakeSensitivity: Float = 0.25f,
    val voiceThreshold: Float = 0.5f,
)

const val CarBotsDefault = "Grok Bot"

/**
 * v0.4.3 migration: v0.4.2 lowered the wake-word default from 0.5 to 0.25,
 * but DataStore keeps any value already stored — and pairing (PairActivity)
 * writes every pref, so an upgraded phone still holds the old 0.5 and the
 * v0.4.2 fix never takes effect there. The slider was removed in v0.4.1,
 * so nobody can have deliberately chosen 0.5 since; treat a stored 0.5
 * as the old default and migrate it. Any other stored value (e.g. lowered
 * by hand on v0.4.0) is kept as-is. 0.5 is exactly representable, so the
 * equality check is safe.
 */
fun migratedWakeSensitivity(stored: Float?): Float =
    if (stored == null || stored == 0.5f) 0.25f else stored

fun AppSettings.toSafety(): SafetyConfig =
    SafetyConfig(
        confirmMode = ConfirmMode.fromWire(confirmMode),
        idleTimeoutMin = idleTimeoutMin.coerceIn(1, 60),
        sessionTimeoutMin = sessionTimeoutMin.coerceIn(5, 240),
        disarmOnLock = disarmOnLock,
        screenshotsEnabled = screenshotsEnabled,
        removedDefaults = removedDefaults,
        extraDeny = extraDeny,
        stayArmed = stayArmed,
        dailyGrantDate = dailyGrantDate,
    )

class SettingsStore(private val context: Context) {
    private val relayUrlKey = stringPreferencesKey("relay_url")
    private val roomKey = stringPreferencesKey("room")
    private val pairedKey = booleanPreferencesKey("paired")
    private val confirmModeKey = stringPreferencesKey("confirm_mode")
    private val idleKey = intPreferencesKey("idle_timeout_min")
    private val sessionKey = intPreferencesKey("session_timeout_min")
    private val disarmOnLockKey = booleanPreferencesKey("disarm_on_lock")
    private val screenshotsKey = booleanPreferencesKey("screenshots_enabled")
    private val removedKey = stringSetPreferencesKey("removed_defaults")
    private val extraKey = stringSetPreferencesKey("extra_deny")
    private val stayArmedKey = booleanPreferencesKey("stay_armed")
    private val dailyGrantDateKey = stringPreferencesKey("daily_grant_date")
    private val carChatKey = booleanPreferencesKey("car_chat_enabled")
    private val carBotsKey = stringPreferencesKey("car_bots")
    private val voiceEnabledKey = booleanPreferencesKey("voice_enabled")
    private val voiceEnrolledKey = booleanPreferencesKey("voice_enrolled")
    private val wakeSensitivityKey = floatPreferencesKey("wake_sensitivity")
    private val voiceThresholdKey = floatPreferencesKey("voice_threshold")

    val settings: Flow<AppSettings> =
        context.settingsDataStore.data.map { prefs ->
            AppSettings(
                relayUrl = prefs[relayUrlKey].orEmpty(),
                room = prefs[roomKey].orEmpty(),
                paired = prefs[pairedKey] ?: false,
                confirmMode = prefs[confirmModeKey] ?: "off",
                idleTimeoutMin = prefs[idleKey] ?: 10,
                sessionTimeoutMin = prefs[sessionKey] ?: 60,
                disarmOnLock = prefs[disarmOnLockKey] ?: false,
                screenshotsEnabled = prefs[screenshotsKey] ?: false,
                removedDefaults = prefs[removedKey] ?: emptySet(),
                extraDeny = prefs[extraKey] ?: emptySet(),
                stayArmed = prefs[stayArmedKey] ?: true,
                dailyGrantDate = prefs[dailyGrantDateKey].orEmpty(),
                carChatEnabled = prefs[carChatKey] ?: false,
                carBots = prefs[carBotsKey] ?: CarBotsDefault,
                voiceEnabled = prefs[voiceEnabledKey] ?: false,
                voiceEnrolled = prefs[voiceEnrolledKey] ?: false,
                wakeSensitivity = migratedWakeSensitivity(prefs[wakeSensitivityKey]),
                voiceThreshold = prefs[voiceThresholdKey] ?: 0.5f,
            )
        }

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.settingsDataStore.edit { prefs ->
            val current =
                AppSettings(
                    relayUrl = prefs[relayUrlKey].orEmpty(),
                    room = prefs[roomKey].orEmpty(),
                    paired = prefs[pairedKey] ?: false,
                    confirmMode = prefs[confirmModeKey] ?: "off",
                    idleTimeoutMin = prefs[idleKey] ?: 10,
                    sessionTimeoutMin = prefs[sessionKey] ?: 60,
                    disarmOnLock = prefs[disarmOnLockKey] ?: false,
                    screenshotsEnabled = prefs[screenshotsKey] ?: false,
                    removedDefaults = prefs[removedKey] ?: emptySet(),
                    extraDeny = prefs[extraKey] ?: emptySet(),
                    stayArmed = prefs[stayArmedKey] ?: true,
                    dailyGrantDate = prefs[dailyGrantDateKey].orEmpty(),
                    carChatEnabled = prefs[carChatKey] ?: false,
                    carBots = prefs[carBotsKey] ?: CarBotsDefault,
                    voiceEnabled = prefs[voiceEnabledKey] ?: false,
                    voiceEnrolled = prefs[voiceEnrolledKey] ?: false,
                    wakeSensitivity = migratedWakeSensitivity(prefs[wakeSensitivityKey]),
                    voiceThreshold = prefs[voiceThresholdKey] ?: 0.5f,
                )
            val next = transform(current)
            prefs[relayUrlKey] = next.relayUrl
            prefs[roomKey] = next.room
            prefs[pairedKey] = next.paired
            prefs[confirmModeKey] = next.confirmMode
            prefs[idleKey] = next.idleTimeoutMin.coerceIn(1, 60)
            prefs[sessionKey] = next.sessionTimeoutMin.coerceIn(5, 240)
            prefs[disarmOnLockKey] = next.disarmOnLock
            prefs[screenshotsKey] = next.screenshotsEnabled
            prefs[removedKey] = next.removedDefaults
            prefs[extraKey] = next.extraDeny
            prefs[stayArmedKey] = next.stayArmed
            prefs[dailyGrantDateKey] = next.dailyGrantDate
            prefs[carChatKey] = next.carChatEnabled
            prefs[carBotsKey] = next.carBots
            prefs[voiceEnabledKey] = next.voiceEnabled
            prefs[voiceEnrolledKey] = next.voiceEnrolled
            prefs[wakeSensitivityKey] = next.wakeSensitivity.coerceIn(0f, 1f)
            prefs[voiceThresholdKey] = next.voiceThreshold.coerceIn(0f, 1f)
        }
    }
}
