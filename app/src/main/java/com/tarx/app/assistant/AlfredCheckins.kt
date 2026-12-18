package com.tarx.app.assistant

import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** Times the user asked Alfred to check on them. One line each: nextFire|daily|topic. No Android code. */
object AlfredCheckins {
    data class Item(val at: LocalDateTime, val daily: Boolean, val topic: String)
    private val lock = Any()
    private fun file(dir: File) = File(dir, "tarx_alfred_checkins.txt")

    fun load(dir: File): List<Item> = synchronized(lock) {
        val f = file(dir); if (!f.exists()) return emptyList()
        f.readLines().mapNotNull { l -> runCatching { l.split('|', limit = 3).let { Item(LocalDateTime.parse(it[0]), it[1] == "true", it[2]) } }.getOrNull() }
    }
    private fun save(dir: File, items: List<Item>) = file(dir).writeText(items.joinToString("") { "${it.at}|${it.daily}|${it.topic}\n" })

    fun add(dir: File, hhmm: String, daily: Boolean, topic: String, now: LocalDateTime = LocalDateTime.now()): String = synchronized(lock) {
        val t = runCatching { LocalTime.parse(hhmm.trim().padStart(5, '0')) }.getOrNull() ?: return "FAILED: when must be a 24-hour time like 21:00"
        var at = now.toLocalDate().atTime(t); if (!at.isAfter(now)) at = at.plusDays(1)
        val all = load(dir)
        if (all.size >= 12) return "FAILED: there are already 12 check-ins. Cancel some first."
        save(dir, all + Item(at, daily, topic.replace(Regex("[\\r\\n]"), " ").trim()))
        "VERIFIED: check-in set for $at" + if (daily) ", then every day" else ""
    }

    fun clear(dir: File): String = synchronized(lock) { file(dir).delete(); "VERIFIED: all check-ins cancelled" }

    fun next(dir: File): LocalDateTime? = load(dir).minOfOrNull { it.at }

    /** Removes what is due (daily ones move to their next day) and returns the ones still worth saying: less than 2 hours late. */
    fun takeDue(dir: File, now: LocalDateTime = LocalDateTime.now()): List<Item> = synchronized(lock) {
        val all = load(dir)
        val (due, later) = all.partition { !it.at.isAfter(now) }
        if (due.isEmpty()) return emptyList()
        save(dir, later + due.filter { it.daily }.map { i ->
            var n: LocalDate = now.toLocalDate(); if (!n.atTime(i.at.toLocalTime()).isAfter(now)) n = n.plusDays(1)
            i.copy(at = n.atTime(i.at.toLocalTime()))
        })
        due.filter { it.at.plusHours(2).isAfter(now) }
    }
}
