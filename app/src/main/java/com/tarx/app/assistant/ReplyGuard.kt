package com.tarx.app.assistant

/**
 * Compares what Tarx SAID with what its tools RETURNED in the same request.
 * A time, a size or a count in the reply that no tool result (and nothing the user said) contains is "unbacked":
 * the model made it up (it said a zip was 2.0 MB before the zip step had run, and spoke 5/6/7 PM for to-dos the phone had put at 12/1/2 PM).
 * Pure Kotlin, no Android types, so it is unit tested on the JVM.
 */
object ReplyGuard {
    private val TIME = Regex("""\b(\d{1,2})(?:[: ]?(\d{2}))?\s*(a\.?m\.?|p\.?m\.?)(?![a-z])""", RegexOption.IGNORE_CASE)
    private val SIZE = Regex("""(\d+(?:\.\d+)?)\s*(kb|mb|gb)\b""", RegexOption.IGNORE_CASE)
    private val COUNT = Regex("""\b(\d{1,6})\s+(?:existing\s+|new\s+|changed\s+)?(?:files?|items?|folders?)\b""", RegexOption.IGNORE_CASE)

    private val evidence = StringBuilder()
    private var corrections = 0

    /** A tool result of this request. */
    @Volatile private var lastBad = false
    private val CLAIM = Regex("(?i)\\b(?:has|have|had|i've|i have) (?:been )?(?:now )?(?:successfully )?(?:sent|played|opened|set|removed|liked|delivered|scrolled|moved|returned|turned|started|typed|entered|navigated|cleared|lowered|closed)\\b|\\bis (?:now )?(?:sent|playing|open|done|delivered)\\b")
    private val HEDGE = Regex("(?i)\\b(?:could not|couldn'?t|can'?t|cannot|unable|failed|did not|didn'?t|not sure|unconfirmed|not confirmed|let me|trying|try again)\\b")

    /** True when the last tool result of this request failed or could not be confirmed, yet the reply says it was done. */
    fun falseSuccess(reply: String): Boolean = lastBad && CLAIM.containsMatchIn(reply) && !HEDGE.containsMatchIn(reply)

    @Synchronized fun record(text: String) {
        if (text.isBlank()) return
        lastBad = text.trimStart().let { it.startsWith("FAILED") || it.startsWith("UNCONFIRMED") || it.startsWith("NEEDS CONFIRMATION") || it.startsWith("BLOCKED") }
        evidence.append(text).append('\n')
        if (evidence.length > 24_000) evidence.delete(0, evidence.length - 16_000)
    }

    /** The user spoke again: a new request starts with no evidence. */
    @Synchronized fun reset() { evidence.setLength(0); corrections = 0; lastBad = false; RetryBudget.reset() }

    @Synchronized fun evidence(): String = evidence.toString()

    /** True once per request: a single correction is allowed, never a loop. */
    @Synchronized fun mayCorrect(): Boolean = if (corrections >= 1) false else { corrections++; true }

    private fun timeKey(m: MatchResult): String {
        val h = m.groupValues[1].toInt()
        val mm = m.groupValues[2].ifEmpty { "00" }
        val ap = if (m.groupValues[3].lowercase().startsWith("p")) "pm" else "am"
        return "$h:$mm$ap"
    }

    private fun kb(m: MatchResult): Double {
        val v = m.groupValues[1].toDouble()
        return when (m.groupValues[2].lowercase()) { "gb" -> v * 1024 * 1024; "mb" -> v * 1024; else -> v }
    }

    /** A step the user can ask for, the words that ask for it, and the words a tool result has once it ran. */
    private val STEPS = listOf(
        Triple("delete", Regex("""\b(delete|remove|trash)\b""", RegexOption.IGNORE_CASE), Regex("""\b(deleted|removed|trash)\b""", RegexOption.IGNORE_CASE)),
        Triple("undo", Regex("""\bundo\b""", RegexOption.IGNORE_CASE), Regex("""\bundid\b|\brestored\b""", RegexOption.IGNORE_CASE)),
        Triple("zip", Regex("""\bzip\b""", RegexOption.IGNORE_CASE), Regex("""zip""", RegexOption.IGNORE_CASE)),
        Triple("copy", Regex("""\bcopy\b""", RegexOption.IGNORE_CASE), Regex("""\bcopied\b""", RegexOption.IGNORE_CASE)),
        Triple("move", Regex("""\bmove\b""", RegexOption.IGNORE_CASE), Regex("""\bmoved\b""", RegexOption.IGNORE_CASE)),
        Triple("pause", Regex("""\bpause\b""", RegexOption.IGNORE_CASE), Regex("""\bpaused\b""", RegexOption.IGNORE_CASE)),
        Triple("commit", Regex("""\bcommit\b""", RegexOption.IGNORE_CASE), Regex("""\bcommitted\b""", RegexOption.IGNORE_CASE)),
        Triple("push", Regex("""\bpush\b""", RegexOption.IGNORE_CASE), Regex("""\bpushed\b""", RegexOption.IGNORE_CASE)),
        Triple("import", Regex("""\bimport\b""", RegexOption.IGNORE_CASE), Regex("""\bimported\b""", RegexOption.IGNORE_CASE)),
    )

    /** Steps the user asked for that no tool result of this request shows ran: the model stopped early or wrote "done" for them. */
    fun missingSteps(request: String, evidence: String): List<String> {
        if (evidence.isBlank() || request.isBlank()) return emptyList()
        return STEPS.filter { it.second.containsMatchIn(request) && !it.third.containsMatchIn(evidence) }.map { it.first }
    }

    /** What in [reply] is not backed by [evidence] or [request]. Empty when there is no evidence at all (plain conversation). */
    fun unbacked(reply: String, request: String, evidence: String): List<String> {
        if (evidence.isBlank() || reply.isBlank()) return emptyList()
        val pool = evidence + "\n" + request
        val times = TIME.findAll(pool).map { timeKey(it) }.toSet()
        val sizes = SIZE.findAll(pool).map { kb(it) }.toList()
        val nums = Regex("""\d+""").findAll(pool).map { it.value.trimStart('0').ifEmpty { "0" } }.toSet()
        val bad = LinkedHashSet<String>()
        TIME.findAll(reply).forEach { m -> if (timeKey(m) !in times) bad += m.value.trim() }
        SIZE.findAll(reply).forEach { m ->
            val v = kb(m)
            if (sizes.none { Math.abs(it - v) <= 0.06 * Math.max(it, v) }) bad += m.value.trim()
        }
        COUNT.findAll(reply).forEach { m -> if (m.groupValues[1].trimStart('0').ifEmpty { "0" } !in nums) bad += m.value.trim() }
        return bad.toList()
    }
}
