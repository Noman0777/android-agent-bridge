package dev.brantley.agentbridge.voice

import dev.brantley.agentbridge.net.SessionLink
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Sends voice commands up the existing relay socket to Muse.
 *
 * The frame type is "voice_command". The relay and the box daemon must
 * learn to route it (they only forward agent->phone frames today) — see
 * V04-DESIGN.md "Relay voice uplink (box/relay change)". Until that
 * lands, [sendVoiceCommand] returns false when the socket is down, and
 * the controller tells the user the phone is offline instead of faking
 * success.
 */
class VoiceUplinkRelay(private val session: SessionLink) : VoiceUplink {
    override fun sendVoiceCommand(transcript: String, action: VoiceAction): Boolean {
        val frame =
            buildJsonObject {
                put("type", "voice_command")
                put("transcript", transcript)
                put("action", action.wireName())
                when (action) {
                    is VoiceAction.WhatsAppMessage -> {
                        put("contact", action.contact)
                        put("message", action.message)
                    }
                    is VoiceAction.ScheduleMessage -> {
                        put("contact", action.contact)
                        put("message", action.message)
                        put("when", action.whenText)
                    }
                    is VoiceAction.Unknown -> put("transcript", action.transcript)
                    else -> Unit
                }
            }.toString()
        return session.sendUplink(frame)
    }
}

private fun VoiceAction.wireName(): String =
    when (this) {
        is VoiceAction.Launch -> "launch"
        is VoiceAction.OpenUrl -> "open_url"
        is VoiceAction.PressKey -> "key"
        is VoiceAction.Volume -> "volume"
        is VoiceAction.WhatsAppMessage -> "whatsapp_message"
        is VoiceAction.ScheduleMessage -> "schedule_message"
        is VoiceAction.Unknown -> "unknown"
    }
