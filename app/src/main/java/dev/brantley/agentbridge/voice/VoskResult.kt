package dev.brantley.agentbridge.voice

/**
 * Pure parsing of Vosk recogniser JSON — no Android classes, fully
 * unit-testable on the JVM.
 *
 * Vosk returns `{"text": "..."}` for final results and
 * `{"partial": "..."}` for partials. The small models used here do not
 * emit confidence scores, so when two models disagree the longer
 * transcript wins (more words = more information); ties prefer
 * English, where the command vocabulary lives.
 *
 * The parser is hand-rolled on purpose: Vosk's output is one flat
 * object with one string field, and `org.json` is a stub that throws
 * in local unit tests. This works identically on the JVM and on the
 * phone, including escaped quotes inside a transcript.
 */
object VoskResult {
    fun finalText(json: String): String = stringField(json, "text")

    fun partialText(json: String): String = stringField(json, "partial")

    /** Pick the better of the English / Hindi transcripts. */
    fun pickBest(english: String, hindi: String): String {
        val en = english.trim()
        val hi = hindi.trim()
        if (en.isEmpty()) return hi
        if (hi.isEmpty()) return en
        val enWords = wordCount(en)
        val hiWords = wordCount(hi)
        // More words wins; a tie prefers English (command vocabulary).
        return if (hiWords > enWords) hi else en
    }

    /** Word count, for the pick-best rule and for logging. */
    fun wordCount(text: String): Int =
        text.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+"))?.size ?: 0

    /**
     * Extracts the string value of [field] from a flat JSON object
     * like `{"text": "youtube kholo"}`. Returns "" when the field is
     * absent or the input is not JSON. Handles \" \\ \n \t escapes.
     */
    internal fun stringField(json: String, field: String): String {
        val key = "\"$field\""
        var i = json.indexOf(key)
        if (i < 0) return ""
        i = json.indexOf(':', i + key.length)
        if (i < 0) return ""
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return ""
        i++
        val out = StringBuilder()
        while (i < json.length) {
            val c = json[i]
            when {
                c == '\\' && i + 1 < json.length -> {
                    when (json[i + 1]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'r' -> out.append('\r')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'u' -> {
                            if (i + 5 < json.length) {
                                val hex = json.substring(i + 2, i + 6)
                                out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                                i += 4
                            }
                        }
                        else -> out.append(json[i + 1])
                    }
                    i += 2
                }
                c == '"' -> return out.toString()
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return ""
    }
}
