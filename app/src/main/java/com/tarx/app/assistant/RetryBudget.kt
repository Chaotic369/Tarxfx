package com.tarx.app.assistant

/**
 * Self-correction limit: a tool may fail and be retried (the screen is re-read in between), but three failures in a row
 * of the same tool end the attempt. The model must then tell the user what blocks it instead of looping or pretending it worked.
 * Pure Kotlin, unit tested on the JVM.
 */
object RetryBudget {
    const val LIMIT = 3
    private var tool = ""
    private var fails = 0

    @Synchronized fun note(name: String, ok: Boolean): Int {
        if (ok) { tool = name; fails = 0; return 0 }
        if (name == tool) fails++ else { tool = name; fails = 1 }
        return fails
    }

    @Synchronized fun reset() { tool = ""; fails = 0 }

    /** Text to add to a failed result once the budget is used up, else null. */
    fun stopHint(name: String, ok: Boolean): String? {
        val n = note(name, ok)
        return if (!ok && n >= LIMIT) " STOP: $name has failed $n times in a row. Do not try it again. Tell the user in one short sentence what is blocking it and ask what to do. Do not say it worked." else null
    }
}
