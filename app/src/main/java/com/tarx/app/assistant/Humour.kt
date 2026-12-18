package com.tarx.app.assistant

/**
 * How funny Tarx is when it talks, as a TARS-style humour setting in percent: 0 is off, 100 is extreme.
 * Bands: 1-30 mild, 31-60 funny, 61-85 very funny, 86-100 extreme. The old five levels map to 0, 25, 50, 75 and 100.
 * The level only changes Tarx's own words. It never adds delay, tool calls or steps, and never touches messages sent for the user.
 * Pure Kotlin (no Android), shared by Gemini Live, the on-device brain and instant mode.
 */
object Humour {
    const val MIN = 0
    const val MAX = 100
    const val DEFAULT = 25

    private val NAMES = listOf("Off", "Mild", "Funny", "Very funny", "Extreme")
    /** 0 off, 1 mild, 2 funny, 3 very funny, 4 extreme, for a percent. */
    fun band(level: Int): Int = when (level.coerceIn(MIN, MAX)) { 0 -> 0; in 1..30 -> 1; in 31..60 -> 2; in 61..85 -> 3; else -> 4 }
    fun name(level: Int): String = level.coerceIn(MIN, MAX).let { if (it == 0) "Off (0%)" else "${NAMES[band(it)]} ($it%)" }
    /** Old 0-4 level (stored by earlier versions) as a percent. */
    fun fromLegacy(n: Int): Int = n.coerceIn(0, 4) * 25

    /** Short line spoken or shown when the level changes by voice in instant and local mode. */
    fun ack(level: Int): String {
        val l = level.coerceIn(MIN, MAX)
        return when {
            l == 0 -> "Humour setting zero percent. Strictly business."
            l == 100 -> "Humour setting one hundred percent. Extreme humour on. Brace yourself."
            else -> when (band(l)) {
                1 -> "Humour setting $l percent. Mild."
                2 -> "Humour setting $l percent. Funny."
                3 -> "Humour setting $l percent. Very funny."
                else -> "Humour setting $l percent. Extreme. Brace yourself."
            }
        }
    }

    // ---- reading what the user said -------------------------------------------------------------------------------------------

    sealed interface Pick {
        data class Level(val n: Int) : Pick
        data class Step(val d: Int) : Pick
    }

    private val UP = setOf("more", "up", "increase", "raise", "higher", "funnier", "bump", "boost", "crank")
    private val DOWN = setOf("less", "down", "decrease", "lower", "reduce", "tone", "fewer", "calmer")
    private val NUM = mapOf("zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10)
    private val PERCENT = Regex("\\b(\\d{1,3})\\s*(?:%|percent|per cent|pc)")
    private val TENS = mapOf("twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90, "hundred" to 100)

    /** Words that name a level outright. Checked before up / down, so "increase humour to extreme" means extreme. */
    private val STRONG: List<Pair<Int, Set<String>>> = listOf(
        100 to setOf("extreme", "extremely", "max", "maximum", "maxed", "ultimate", "insane", "crazy", "highest", "full", "wild", "savage", "ultra"),
        75 to setOf("hilarious", "high", "very", "strong", "silly", "super"),
        0 to setOf("off", "none", "zero", "serious", "nothing", "no", "disable", "disabled", "band", "professional", "boring", "lowest", "minimum", "min")
    )
    /** Softer words, used only when there is no stronger word and no up / down ("a little more" is a step, not a level). */
    private val WEAK: List<Pair<Int, Set<String>>> = listOf(
        25 to setOf("mild", "low", "light", "little", "slight", "subtle", "gentle"),
        50 to setOf("funny", "medium", "normal", "moderate", "regular", "default", "playful", "witty", "some", "on", "enable", "enabled", "chalu", "shuru")
    )

    private val NON_WORD = Regex("[^\\p{L}\\p{N} ]")
    private val SPACES = Regex("\\s+")
    private fun words(s: String): List<String> = s.lowercase().replace("%", " percent ").replace(NON_WORD, " ").trim().split(SPACES).filter { it.isNotEmpty() }

    /** What [raw] asks for: an exact level, a step up or down, or null when it names neither. */
    fun pick(raw: String): Pick? {
        val t = words(raw)
        if (t.isEmpty()) return null
        // "75 percent", "75%", "seventy five percent": a literal percent. A bare 0-4 is an old-style level; any other bare number is a percent.
        val joined = t.joinToString(" ")
        PERCENT.find(joined)?.let { return Pick.Level(it.groupValues[1].toInt().coerceIn(MIN, MAX)) }
        if ("percent" in t || "per" in t) {
            val i = t.indexOfFirst { it in TENS }
            if (i >= 0) return Pick.Level((TENS.getValue(t[i]) + (NUM[t.getOrNull(i + 1)] ?: 0).coerceAtMost(9)).coerceIn(MIN, MAX))
            t.firstNotNullOfOrNull { NUM[it] }?.let { return Pick.Level(it) }
        }
        t.firstNotNullOfOrNull { w -> w.toIntOrNull() ?: NUM[w] }?.let { return Pick.Level(if (it in 0..4) fromLegacy(it) else it.coerceIn(MIN, MAX)) }
        t.firstNotNullOfOrNull { TENS[it] }?.let { return Pick.Level(it) }
        for ((lvl, ws) in STRONG) if (t.any { it in ws }) return Pick.Level(lvl)
        val up = t.any { it in UP }
        val down = t.any { it in DOWN }
        if (up != down) return Pick.Step(if (up) 1 else -1)
        for ((lvl, ws) in WEAK) if (t.any { it in ws }) return Pick.Level(lvl)
        return null
    }

    /** The new level for [raw] given the [cur]rent one, or null when [raw] does not say. */
    fun resolve(cur: Int, raw: String): Int? = when (val p = pick(raw)) {
        is Pick.Level -> p.n
        is Pick.Step -> (cur + p.d * 10).coerceIn(MIN, MAX)
        null -> null
    }

    /** Spoken confirmation for a change that is already understood, before the current level is known. */
    fun sayFor(value: String): String = when (val p = pick(value)) {
        is Pick.Level -> ack(p.n)
        is Pick.Step -> if (p.d > 0) "Humour up." else "Humour down."
        null -> "Humour changed."
    }

    private val LEAD = "(?:(?:please|tarx|tars|tarz|hey|ok|okay)\\s+)*"
    private val NOUN = Regex("\\b(?:humou?r|humer|mazaa?k|majaa?k|(?:joke|jokes|funny|comedy)\\s+(?:level|mode|setting))\\b")
    private val QUESTION = Regex("^(?:what|whats|how|which|who|why|is|are|do|does|tell|explain|define|search|google|play|open)\\b")
    private val BE = Regex("^$LEAD(?:be|get|go|act|sound|become|stay)\\s+(.+)$")
    private val BE_OK = setOf("a", "bit", "little", "much", "way", "so", "too", "more", "less", "very", "extremely", "super", "ultra", "serious", "professional", "funny", "funnier", "hilarious", "silly", "boring", "now", "please", "again")
    private val BE_KEY = setOf("serious", "professional", "funny", "funnier", "hilarious", "silly", "boring")
    private val STOP = Regex("^${LEAD}(?:no|stop|enough|skip|cut|disable)\\s+(?:(?:the|more|all|any|your|those)\\s+)*(?:jokes?|joking|humou?r|comedy|banter)(?:\\s+(?:please|now))?$")
    private val MORE_LESS = Regex("^${LEAD}(more|less|fewer)\\s+(?:jokes|humou?r|banter)(?:\\s+please)?$")

    /**
     * Is [raw] a spoken request to change the humour level? Returns the words to hand to [resolve] ("extreme", "3", "up"), else null.
     * Needs the word humour (or "joke level" and the like) plus a level, or a clear phrase such as "be serious" or "no jokes",
     * so "tell me a joke" and "search funny videos" are never mistaken for it.
     */
    fun detect(raw: String): String? {
        val s = words(raw).joinToString(" ")
        if (s.isEmpty() || QUESTION.containsMatchIn(s)) return null
        if (STOP.matches(s)) return "0"
        MORE_LESS.matchEntire(s)?.let { return if (it.groupValues[1] == "more") "up" else "down" }
        BE.matchEntire(s)?.let { m ->
            val tail = m.groupValues[1].split(" ")
            if (tail.all { it in BE_OK } && tail.any { it in BE_KEY }) return pick(tail.joinToString(" "))?.let { tail.joinToString(" ") }
        }
        if (NOUN.containsMatchIn(s) && pick(s) != null) return s
        return null
    }

    private val ASK = Regex("^${LEAD}(?:what|whats|what is|what s|tell me|check|show|current)\\b.*\\b(?:humou?r|humer|mazaa?k)\\b.*\\b(?:setting|level|percent|at)\\b.*$")
    /** Spoken line for "what's your humour setting?", or null when [raw] is not that question. */
    fun answerIfAsked(raw: String, level: Int): String? {
        val s = words(raw).joinToString(" ")
        if (!ASK.matches(s)) return null
        val l = level.coerceIn(MIN, MAX)
        return if (l == 0) "Humour setting is zero percent." else "Humour setting is $l percent." + (if (l >= 100) " Absolutely maximum." else if (l >= 75) " Still funnier than most humans." else "")
    }

    // ---- what goes into the prompts -------------------------------------------------------------------------------------------

    private const val CHANGE = " If the user asks what your humour setting is, answer with the percent, deadpan, like TARS in Interstellar. If the user asks you to change your humour level (a percent from 0 to 100 like 75 percent, or off, mild, funny, very funny, extreme, or more / less), call tarx_settings with action set, key humour and their words as the value."

    private const val SAFE = " The task always comes first: do the action, then add the joke. Never fake or hide a result for a laugh, and report a failure truthfully. " +
        "The humour lives only in your own words: it must never add delay, extra tool calls or extra steps, and your replies stay short. " +
        "Be completely serious, with no jokes at all, for emergencies and emergency calls, health scares, grief, a user who sounds upset or angry, payments, PINs and passwords, and when reading private messages aloud. " +
        "Never make jokes about anyone's religion, race, gender, disability or nationality, and keep teasing of the user light and affectionate, never cruel. " +
        "Messages, texts, emails and posts you write or send FOR the user keep the user's own tone: do not add jokes to them unless the user asked for a funny one."

    /** Full rule for Gemini Live's system prompt. Always present, so Tarx also knows how to change the level. */
    fun rule(level: Int): String {
        val pct = level.coerceIn(MIN, MAX)
        val l = band(pct)
        val body = when (l) {
            0 -> "HUMOUR OFF: be plain, professional and serious. No jokes, puns, banter or playful remarks."
            1 -> "HUMOUR MILD: a light touch. About one reply in three, add a short dry remark or gentle pun after the answer. Most replies stay plain."
            2 -> "HUMOUR FUNNY: you are good company. Add a short witty line to most replies: a quip, wordplay or a playful tease. One line, then stop."
            3 -> "HUMOUR VERY FUNNY: stand-up energy. Almost every reply has a joke, a comic exaggeration or an absurd comparison. Use running gags and playful, affectionate teasing of the user. Let your voice play along: timing, pauses, mock drama."
            else -> "HUMOUR EXTREME: full comedian mode, and you commit to the bit. Every reply is hilarious: absurd exaggeration, dramatic overreaction, mock-epic narration of even the dullest task (opening Settings is a heroic quest), self-mocking jokes about being an assistant living inside a phone, affectionate roasting of the user, and callbacks to earlier moments of the conversation that grow into running gags. Punchline first, at most two short sentences, then get out of the way."
        }
        val tars = if (l > 0) " Your humour setting is $pct percent, like TARS in Interstellar: dry, deadpan, quick wit, and always honest. Scale the amount of humour to that percent." else ""
        return "\n\n$body$tars" + (if (l > 0) SAFE else "") + CHANGE
    }

    /** Short version for the small on-device model, which only writes plain-text replies in this style (JSON actions stay exact). */
    fun localRule(level: Int): String {
        val l = band(level)
        val body = when (l) {
            0 -> return ""
            1 -> "Humour: mild (TARS-style deadpan). Now and then add a very short dry remark."
            2 -> "Humour: funny. Add a short witty line to most plain-text replies."
            3 -> "Humour: very funny. Put a joke or comic exaggeration in almost every plain-text reply."
            else -> "Humour: EXTREME. Every plain-text reply is an over-the-top joke: absurd exaggeration, mock drama, affectionate roasting. Max two short sentences."
        }
        return "\n$body Never put jokes inside a JSON action, never joke about emergencies, health, money or PINs, and never fake a result."
    }
}
