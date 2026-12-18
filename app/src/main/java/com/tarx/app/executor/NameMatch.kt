package com.tarx.app.executor

/** How well a name (file, folder, app) matches what the user said. Shared so files and apps are matched the same forgiving way. */
object NameMatch {
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val SPOKEN = mapOf("zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10")
    private fun words(s: String) = s.lowercase().split(NON_ALNUM).filter { it.isNotEmpty() }.map { SPOKEN[it] ?: it }
    private fun squash(s: String) = words(s).joinToString("")
    private fun stemOf(n: String) = if (n.lastIndexOf('.') > 0) n.substringBeforeLast('.') else n
    /** Edit distance, but gives up early (returns max + 1) once it cannot end up within [max]. Same answer as the full one whenever that is <= max. */
    private fun lev(a: String, b: String, max: Int): Int {
        if (a == b) return 0
        if (Math.abs(a.length - b.length) > max) return max + 1
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i; var rowMin = i
            for (j in 1..b.length) {
                val v = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                cur[j] = v; if (v < rowMin) rowMin = v
            }
            if (rowMin > max) return max + 1
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    /** What the speaker said, prepared once so thousands of names can be pre-checked cheaply. */
    class Q(val said: String, val q: String, val qs: String, val qw: List<String>) {
        /** False = [score] is certainly 0 for this name (so skip the expensive work). Never false for a name that would score. */
        fun maybe(ns: String, stemLen: Int): Boolean {
            if (qs.isEmpty()) return true
            if (ns.contains(qs)) return true
            if (qw.all { ns.contains(it) }) return true
            return qs.length >= 4 && Math.abs(stemLen - qs.length) <= 2
        }
    }
    fun prep(said: String): Q? {
        val q = said.trim().trim('"', '\'').lowercase()
        if (q.isEmpty()) return null
        return Q(said, q, squash(q), words(q))
    }
    /** The squashed form of a name, stored in the file index. */
    fun squashOf(name: String) = squash(name)
    fun stemSquashOf(name: String) = squash(stemOf(name))

    /** Same answer as [score], but with the query prepared once and the name's squashed forms already known (from the file index). */
    fun scoreQ(p: Q, name: String, ns: String, stemSq: String): Int {
        if (name.equals(p.q, true)) return 100
        if (p.qs.isEmpty()) return 0
        if (stemSq == p.qs) return 90
        if (ns == p.qs) return 85
        val allIn = p.qw.all { ns.contains(it) }
        if (allIn) { val nw = words(name); if (p.qw.all { it in nw }) return 75 }
        if (ns.startsWith(p.qs)) return 70
        if (allIn) return 55
        if (ns.contains(p.qs)) return 50
        if (p.qs.length >= 4 && Math.abs(stemSq.length - p.qs.length) <= 2) { val lim = if (p.qs.length >= 8) 2 else 1; val d = lev(stemSq, p.qs, lim); if (d <= lim) return 30 - d }
        return 0
    }

    fun score(name: String, said: String): Int {
        val q = said.trim().trim('"', '\'').lowercase()
        if (q.isEmpty()) return 0
        if (name.equals(q, true)) return 100
        val qs = squash(q); if (qs.isEmpty()) return 0
        val ns = squash(name)
        if (squash(stemOf(name)) == qs) return 90
        if (ns == qs) return 85
        val qw = words(q); val nw = words(name)
        if (qw.all { it in nw }) return 75
        if (ns.startsWith(qs)) return 70
        if (qw.all { ns.contains(it) }) return 55
        if (ns.contains(qs)) return 50
        if (qs.length >= 4 && Math.abs(squash(stemOf(name)).length - qs.length) <= 2) { val lim = if (qs.length >= 8) 2 else 1; val d = lev(squash(stemOf(name)), qs, lim); if (d <= lim) return 30 - d }
        return 0
    }
}
