package com.tarx.app.assistant

import java.io.File

/** Finds the PDF the user means by name. No Android code. */
object AlfredNotes {
    private fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it !in setOf("pdf", "notes", "note", "my", "the", "book", "textbook", "file") }.toSet()

    /** Best-matching PDFs under [roots]; more than one means the name is ambiguous. */
    fun find(roots: List<File>, name: String): List<File> {
        val q = words(name); if (q.isEmpty()) return emptyList()
        val scored = roots.flatMap { r -> r.walkTopDown().maxDepth(4).filter { it.isFile && it.extension.equals("pdf", true) }.toList() }
            .map { it to words(it.nameWithoutExtension).intersect(q).size }.filter { it.second > 0 }
        val best = scored.maxOfOrNull { it.second } ?: return emptyList()
        return scored.filter { it.second == best }.map { it.first }.distinctBy { it.canonicalPath }
    }
}
