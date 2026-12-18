package com.tarx.app.assistant

import java.util.Calendar

/**
 * "next hour", "next full hour +1", "the next hour +2": clock times that the PHONE works out from its own clock.
 * The model once added "next full hour" tasks at 12, 1 and 2 PM at 4:49 PM because it guessed the clock itself.
 */
object RelativeTime {
    private val RX = Regex("^(?:at\\s+)?(?:the\\s+)?next\\s+(?:full\\s+)?hour(?:\\s*(?:\\+|plus)\\s*(\\d{1,2})(?:\\s*(?:h|hr|hrs|hour|hours))?)?$")

    /** (hour 0-23, minute 0) of the chosen full hour, or null when [phrase] is not a "next hour" phrase. */
    fun resolve(phrase: String, now: Calendar = Calendar.getInstance()): Pair<Int, Int>? {
        val m = RX.find(phrase.trim().lowercase().replace(Regex("\\s+"), " ")) ?: return null
        val extra = m.groupValues[1].toIntOrNull() ?: 0
        val c = (now.clone() as Calendar).apply { set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0); add(Calendar.HOUR_OF_DAY, 1 + extra) }
        return c.get(Calendar.HOUR_OF_DAY) to 0
    }
}
