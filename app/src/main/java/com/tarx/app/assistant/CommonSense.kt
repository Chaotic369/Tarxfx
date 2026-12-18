package com.tarx.app.assistant

/** Small decisions behind the everyday controls. No Android code. */
object CommonSense {
    private const val PLACE = """(?:google|chrome|the web|web|the internet|internet|the browser|browser|net)"""
    private val LEAD_PLACE = Regex("""^(?:on|in|using) $PLACE (?:for |about )?""", RegexOption.IGNORE_CASE)
    private val LEAD_WORD = Regex("""^(?:for|about) """, RegexOption.IGNORE_CASE)
    private val TAIL_PLACE = Regex(""" (?:on|in|using) $PLACE$""", RegexOption.IGNORE_CASE)
    private val QUESTION = Regex("""^(?:how|why|what|can|is|does)\b""", RegexOption.IGNORE_CASE)

    /** "on google for momos near me" -> "momos near me". Never returns blank for a non-blank query. */
    fun searchQuery(raw: String): String {
        var q = raw.trim().replace(Regex("\\s+"), " ")
        val led = LEAD_PLACE.replace(q, "")
        q = if (led != q) led else LEAD_WORD.replace(q, "")
        if (!QUESTION.containsMatchIn(q)) q = TAIL_PLACE.replace(q, "")   // "how to rank on google" keeps its ending
        return q.trim().ifEmpty { raw.trim() }
    }

    /**
     * Is media playing? [sessions] = whether each media session is playing, or null without Notification access.
     * The phone's "audio active" flag also counts Tarx's own voice, so a player's own answer wins when there is one.
     */
    fun mediaPlaying(sessions: List<Boolean>?, audioActive: Boolean): Boolean =
        if (sessions.isNullOrEmpty()) audioActive else sessions.any { it }
}
