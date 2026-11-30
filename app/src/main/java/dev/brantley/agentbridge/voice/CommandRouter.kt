package dev.brantley.agentbridge.voice

/**
 * What a recognised voice command turns into.
 *
 * Local actions run on the phone through PhoneCore (fast path, no relay
 * round-trip). Relay actions need the agent (Muse) because they are
 * multi-step screen tasks — the transcript is sent up the relay and the
 * agent drives the phone. Unknown goes to the relay too: Muse decides.
 */
sealed interface VoiceAction {
    /** Launch one app by package. Runs locally via PhoneCore. */
    data class Launch(val packageName: String, val appName: String) : VoiceAction
    /** Open a URL in the browser. Runs locally via PhoneCore. */
    data class OpenUrl(val url: String) : VoiceAction
    /** Press Back or Home. Runs locally via PhoneCore. */
    data class PressKey(val key: Key) : VoiceAction {
        enum class Key { BACK, HOME }
    }
    /** Volume up / down. Runs locally via PhoneCore. */
    data class Volume(val up: Boolean) : VoiceAction
    /** Send a WhatsApp message. Multi-step — goes to the relay (Muse). */
    data class WhatsAppMessage(val contact: String, val message: String) : VoiceAction
    /** Schedule a message for later. Multi-step — goes to the relay (Muse). */
    data class ScheduleMessage(val contact: String, val message: String, val whenText: String) : VoiceAction
    /** Anything the router cannot parse — Muse decides via the relay. */
    data class Unknown(val transcript: String) : VoiceAction
}

/**
 * Maps a transcribed command to a [VoiceAction].
 *
 * Pure logic, no Android classes — fully unit-testable on the JVM.
 *
 * The owner speaks Hinglish (Roman Urdu + English), so patterns cover
 * both: "YouTube kholo", "open YouTube", "WhatsApp par Ali ko hello
 * bhejo", "send WhatsApp to Ali hello".
 *
 * App aliases contain ONLY package names verified live on this phone
 * (see PLAN.md / project notes). Anything else is [VoiceAction.Unknown]
 * and Muse resolves it via the relay (list_apps + launch).
 */
object CommandRouter {
    /** App name (lowercase, as spoken) -> verified package name. */
    val appAliases: Map<String, String> = mapOf(
        "youtube" to "com.google.android.youtube",
        "whatsapp" to "com.whatsapp",
        "uc browser" to "com.UCMobile.intl",
        "uc" to "com.UCMobile.intl",
        "chrome" to "com.android.chrome",
        "instagram" to "com.instagram.android",
        "insta" to "com.instagram.android",
        "gallery" to "com.sec.android.gallery3d",
        "settings" to "com.android.settings",
    )

    /**
     * Maps a transcript to an action. [appResolver] turns an app alias
     * into a package — the default is the alias table; the voice
     * controller passes one that prefers YouTube ReVanced when it is
     * installed on the phone.
     */
    fun route(
        rawTranscript: String,
        appResolver: (String) -> String? = { appAliases[it] },
    ): VoiceAction {
        val text = normalize(rawTranscript)
        if (text.isBlank()) return VoiceAction.Unknown(rawTranscript)
        launchAction(text, appResolver)?.let { return it }
        whatsAppAction(text)?.let { return it }
        scheduleAction(text)?.let { return it }
        keyAction(text)?.let { return it }
        volumeAction(text)?.let { return it }
        urlAction(text)?.let { return it }
        return VoiceAction.Unknown(rawTranscript)
    }

    /**
     * Normalises a transcript for matching: lowercase, collapse spaces,
     * transliterate Devanagari command words to Roman (the Hindi Vosk
     * model outputs Devanagari; the owner speaks Hinglish, so one
     * command can arrive half in each script), strip a leading wake
     * word ("arya", "aria") if the recogniser kept it, strip trailing
     * punctuation.
     */
    fun normalize(raw: String): String {
        var text = raw.trim().lowercase()
        text = text.replace(Regex("[.,!?]+$"), "").trim()
        text = text.replace(Regex("\\s+"), " ")
        text = transliterateDevanagari(text)
        // Strip a leading wake word ("arya", "aria"), with an optional
        // comma — the recogniser often keeps it ("Arya, YouTube kholo!").
        text = text.replace(Regex("^(arya|aria)[,\\s]+"), "").trim()
        return text
    }

    /**
     * Word-by-word Devanagari -> Roman for the command vocabulary.
     * Only the words the router understands are mapped; anything else
     * passes through untouched (it will not match a pattern anyway).
     * App names are mapped too, so "यूट्यूब खोलो" routes like
     * "youtube kholo".
     */
    fun transliterateDevanagari(text: String): String {
        return text.split(" ").joinToString(" ") { token -> DEVANAGARI_WORDS[token] ?: token }
    }

    private val DEVANAGARI_WORDS: Map<String, String> = mapOf(
        "आर्या" to "arya",
        "खोलो" to "kholo",
        "खोल" to "khol",
        "चलाओ" to "chalao",
        "भेजो" to "bhejo",
        "भेज" to "bhej",
        "करो" to "karo",
        "कर" to "kar",
        "पर" to "par",
        "पे" to "pe",
        "को" to "ko",
        "वापस" to "wapas",
        "जाओ" to "jao",
        "आवाज़" to "awaz",
        "आवाज" to "awaz",
        "ऊपर" to "upar",
        "नीचे" to "neeche",
        "बढ़ाओ" to "badhao",
        "कम" to "kam",
        "सुबह" to "subah",
        "बजे" to "baje",
        "मैसेज" to "message",
        "शेड्यूल" to "schedule",
        "यूट्यूब" to "youtube",
        "व्हाट्सएप" to "whatsapp",
        "वॉट्सऐप" to "whatsapp",
        "इंस्टाग्राम" to "instagram",
        "क्रोम" to "chrome",
        "गैलरी" to "gallery",
        "सेटिंग्स" to "settings",
    )

    private fun launchAction(text: String, appResolver: (String) -> String?): VoiceAction.Launch? {
        // "open X" | "X kholo" | "X open karo" | "X chalao" | "launch X"
        val candidates = listOf(
            Regex("^open (.+)$"),
            Regex("^launch (.+)$"),
            Regex("^(.+) kholo$"),
            Regex("^(.+) open karo$"),
            Regex("^(.+) chalao$"),
            Regex("^(.+) khol do$"),
        )
        for (pattern in candidates) {
            val name = pattern.matchEntire(text)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val pkg = appResolver(name)
                ?: appAliases.keys.firstOrNull { name.contains(it) }?.let { appResolver(it) }
            if (pkg != null) return VoiceAction.Launch(pkg, name)
            // A bare known app name ("youtube") is also a launch.
            if (appAliases.containsKey(name)) {
                return appResolver(name)?.let { VoiceAction.Launch(it, name) }
            }
        }
        if (appAliases.containsKey(text)) {
            return appResolver(text)?.let { VoiceAction.Launch(it, text) }
        }
        return null
    }

    private fun whatsAppAction(text: String): VoiceAction.WhatsAppMessage? {
        // Hinglish: "whatsapp par ali ko hello bhejo" / "whatsapp pe ali ko hello bhej do"
        val hinglish = Regex("^whatsapp (?:par|pe|per|on) (.+?) ko (.+) (?:bhejo|bhej do|send karo|bhej)$")
        hinglish.matchEntire(text)?.let {
            return VoiceAction.WhatsAppMessage(contact = it.groupValues[1].trim(), message = it.groupValues[2].trim())
        }
        // English: "send whatsapp to ali hello" / "whatsapp ali hello"
        val english = Regex("^(?:send )?(?:a )?whatsapp (?:message )?(?:to )?(.+?) (.+)$")
        english.matchEntire(text)?.let {
            val contact = it.groupValues[1].trim()
            val message = it.groupValues[2].trim()
            if (contact.isNotBlank() && message.isNotBlank() && !appAliases.containsKey(contact)) {
                return VoiceAction.WhatsAppMessage(contact = contact, message = message)
            }
        }
        return null
    }

    private fun scheduleAction(text: String): VoiceAction.ScheduleMessage? {
        // "ali ko subah 9 baje good morning message schedule karo"
        // The time keeps its unit ("baje" / "am" / "pm") and the word
        // "message" before "schedule karo" is the keyword, not part of
        // the message — so both are anchored, not left to lazy groups.
        val hinglish = Regex("^(.+?) ko (.+? (?:baje|am|pm)) (.+?) message schedule karo$")
        hinglish.matchEntire(text)?.let {
            return VoiceAction.ScheduleMessage(
                contact = it.groupValues[1].trim(),
                whenText = it.groupValues[2].trim(),
                message = it.groupValues[3].trim(),
            )
        }
        // Fallback for a time without a unit ("ali ko kal subah ...").
        val hinglishLoose = Regex("^(.+?) ko (.+?) (?:par|pe|baje) (.+) (?:message )?schedule karo$")
        hinglishLoose.matchEntire(text)?.let {
            return VoiceAction.ScheduleMessage(
                contact = it.groupValues[1].trim(),
                whenText = it.groupValues[2].trim(),
                message = it.groupValues[3].trim(),
            )
        }
        // "schedule a message to ali at 9 am happy birthday"
        // Same anchoring as the Hinglish pattern: the time keeps its
        // am/pm, so a lazy group cannot split "9 am" in half.
        val english = Regex("^schedule (?:a )?message to (.+?) at (.+? (?:am|pm)) (.+)$")
        english.matchEntire(text)?.let {
            return VoiceAction.ScheduleMessage(
                contact = it.groupValues[1].trim(),
                whenText = it.groupValues[2].trim(),
                message = it.groupValues[3].trim(),
            )
        }
        val englishLoose = Regex("^schedule (?:a )?message to (.+?) at (.+?) (.+)$")
        englishLoose.matchEntire(text)?.let {
            return VoiceAction.ScheduleMessage(
                contact = it.groupValues[1].trim(),
                whenText = it.groupValues[2].trim(),
                message = it.groupValues[3].trim(),
            )
        }
        return null
    }

    private fun keyAction(text: String): VoiceAction.PressKey? {
        return when (text) {
            "back", "wapas", "wapas jao", "go back" -> VoiceAction.PressKey(VoiceAction.PressKey.Key.BACK)
            "home", "home jao", "go home" -> VoiceAction.PressKey(VoiceAction.PressKey.Key.HOME)
            else -> null
        }
    }

    private fun volumeAction(text: String): VoiceAction.Volume? {
        return when (text) {
            "volume up", "volume upar", "awaz upar", "awaz badhao" -> VoiceAction.Volume(up = true)
            "volume down", "volume neeche", "awaz neeche", "awaz kam karo" -> VoiceAction.Volume(up = false)
            else -> null
        }
    }

    private fun urlAction(text: String): VoiceAction.OpenUrl? {
        // "open youtube.com" / "kholo google.com" — only when it looks like a domain.
        val domain = Regex("^(?:open |kholo )?([a-z0-9-]+\\.[a-z]{2,}(?:/\\S*)?)$").matchEntire(text)?.groupValues?.getOrNull(1)
        if (domain != null && !appAliases.containsKey(domain.substringBefore("."))) {
            val url = if (domain.startsWith("http")) domain else "https://$domain"
            return VoiceAction.OpenUrl(url)
        }
        return null
    }
}
