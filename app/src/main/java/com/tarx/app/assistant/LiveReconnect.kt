package com.tarx.app.assistant

/** What to do when the Gemini Live socket closes. Pure Kotlin, so it is unit tested. */
object LiveReconnect {
    enum class Action { FRESH_SESSION, WITHOUT_FAST_VAD, END }
    const val MID_SESSION_GAP_MS = 30_000L

    fun onClose(code: Int, ready: Boolean, sentHandle: Boolean, fastVad: Boolean, toolsRunning: Int, sinceLastFreshMs: Long): Action = when {
        // The server refused to continue the old session (expired or invalid handle): open a new one.
        !ready && sentHandle && code != 1000 -> Action.FRESH_SESSION
        !ready && code != 1000 && fastVad -> Action.WITHOUT_FAST_VAD
        // 1008 in the middle of a session: replace it in place, but not in a loop and not under a running task.
        ready && code == 1008 && toolsRunning == 0 && sinceLastFreshMs > MID_SESSION_GAP_MS -> Action.FRESH_SESSION
        else -> Action.END
    }
}
