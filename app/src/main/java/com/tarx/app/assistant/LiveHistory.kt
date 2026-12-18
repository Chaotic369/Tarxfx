package com.tarx.app.assistant

import android.content.Context
import com.tarx.app.data.*
import com.tarx.app.executor.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*


@Serializable data class LiveSessionRec(val id: Long, val startedAt: Long, val endedAt: Long = 0, val entries: List<LiveEntry> = emptyList())
/** What the run log screen gets: the session plus its requests grouped as heard / understood / did (F12). */
@Serializable data class LiveSessionView(val id: Long, val startedAt: Long, val endedAt: Long, val entries: List<LiveEntry>, val turns: List<TurnLog.Turn>)

/** Session history of Live mode, kept in a small JSON file (no database change). */
object LiveHistory {
    private val lock = Any()
    private fun file(c: Context) = java.io.File(c.filesDir, "live_sessions.json")
    fun load(c: Context): List<LiveSessionRec> = synchronized(lock) {
        runCatching { AppJson.decodeFromString<List<LiveSessionRec>>(file(c).readText()) }.getOrDefault(emptyList())
            // also masks secrets already saved by an older build
            .map { s -> s.copy(entries = s.entries.map { it.copy(text = com.tarx.app.data.Redact.text(it.text)) }) }
    }
    fun save(c: Context, s: LiveSessionRec) {
        synchronized(lock) {
            val all = (listOf(s) + load(c).filter { it.id != s.id }).sortedByDescending { it.startedAt }.take(30)
            runCatching { file(c).writeText(AppJson.encodeToString(all)) }
        }
    }
    fun clear(c: Context) { synchronized(lock) { runCatching { file(c).delete() } } }
    fun sessionsJson(c: Context): JsonElement = AppJson.encodeToJsonElement(load(c).map { LiveSessionView(it.id, it.startedAt, it.endedAt, it.entries.filter { e -> e.kind != "info" }, TurnLog.turns(it.entries)) })
    fun chatJson(l: List<LiveEntry>): JsonElement = AppJson.encodeToJsonElement(l)
}
