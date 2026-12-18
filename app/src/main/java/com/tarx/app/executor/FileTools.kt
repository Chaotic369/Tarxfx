package com.tarx.app.executor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

/** Hands voice-tool arguments to [FileOps] and adds the Android parts: storage permission, open and share. */
class TarxShareProvider : FileProvider()

object FileTools {
    internal val APPS = mapOf("whatsapp" to "com.whatsapp", "telegram" to "org.telegram.messenger", "gmail" to "com.google.android.gm", "email" to "com.google.android.gm",
        "bluetooth" to "com.android.bluetooth", "drive" to "com.google.android.apps.docs", "instagram" to "com.instagram.android")

    private fun granted(c: Context) = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED

    @Volatile private var shared: FileOps? = null
    /** One FileOps for the whole app, so "undo" can undo what the last call did, and the file overlay hears every change. */
    private fun sharedOps(): FileOps {
        val root = Environment.getExternalStorageDirectory()
        return shared?.takeIf { it.root == root } ?: FileOps(root, File(root, ".TarxTrash")).also { it.onChange = FileManagerOverlay::onFileEvent; it.warm(); shared = it }
    }

    /** Starts the background file index at app start so the first search is already instant. Does nothing without All files access. */
    fun warm(c: Context) { runCatching { opsOrNull(c) } }

    fun ops(c: Context): FileOps {
        if (!granted(c)) {
            if (Build.VERSION.SDK_INT >= 30) runCatching { c.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            throw StepFailure("FAILED: Tarx needs All files access. I opened the page; ask the user to switch it on for Tarx, then repeat the request.")
        }
        return sharedOps()
    }

    internal fun mime(f: File) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
    internal fun uri(c: Context, f: File) = FileProvider.getUriForFile(c, c.packageName + ".share", f)

    /** Same as [ops] but never opens a settings page: null when All files access is not granted (used by background jobs). */
    fun opsOrNull(c: Context): FileOps? {
        if (!granted(c)) return null
        return sharedOps()
    }

    /** Opens Android's share screen for [files] (optionally straight into one app, for example whatsapp). The caller then picks the person and taps Send. */
    fun shareFiles(c: Context, files: List<File>, appName: String): String {
        val t = files.filter { it.isFile }; if (t.isEmpty()) throw StepFailure("FAILED: no file to share.")
        val i = (if (t.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri(c, t[0])).setType(mime(t[0]))
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(t.map { uri(c, it) })).setType("*/*"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pkg = APPS[appName.lowercase().trim()]
        if (pkg != null) i.setPackage(pkg)
        c.startActivity(if (pkg != null) i else Intent.createChooser(i, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "UNCONFIRMED: opened the share screen for ${t.size} file${if (t.size == 1) "" else "s"} (${t.joinToString { it.name }})${if (pkg != null) " in $appName" else ""}. Now pick the person on the screen and tap send, then check the screen."
    }

    /**
     * Shares files AND folders. A folder, several files, or [forceZip] go out as ONE zip made privately in the app's cache
     * (nothing is left in the user's folders, and old share zips are cleaned after a day).
     */
    fun shareItems(c: Context, fo: FileOps, items: List<File>, forceZip: Boolean, appName: String): String {
        if (items.isEmpty()) throw StepFailure("FAILED: nothing to share.")
        val zip = forceZip || items.any { it.isDirectory } || items.size > 20
        if (!zip) { FileManagerOverlay.close(); return shareFiles(c, items, appName) }
        val dir = File(c.cacheDir, "share").apply { mkdirs() }
        val now = System.currentTimeMillis()
        dir.listFiles()?.filter { now - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
        val need = items.sumOf { fo.deepSize(it) }
        if (need > dir.usableSpace - 50L * 1048576) throw StepFailure("FAILED: not enough free space to zip this (${FileOps.human(need)} needed).")
        val one = items.singleOrNull()
        val base = if (one == null) "Tarx files" else if (one.isFile && one.name.contains('.')) one.name.substringBeforeLast('.') else one.name
        val z = fo.zipTo(items, File(dir, "$base.zip"), false)
        FileManagerOverlay.close()
        return "Zipped ${items.size} item${if (items.size == 1) "" else "s"} into ${z.name} (${FileOps.human(z.length())}). " + shareFiles(c, listOf(z), appName)
    }

    /** Calls that only hand a file to another app: the overlay steps aside instead of showing them. */
    private val OTHER_APP = setOf("open", "share", "send", "sharezip", "share_zip")

    fun run(c: Context, op: String, a: (String) -> String): String {
        val o = op.lowercase().trim()
        try {
            when (o) {
                "manager", "open_manager", "file_manager", "files" -> { val fo = ops(c); return FileManagerOverlay.open(c, a("path").let { p -> if (p.isBlank()) "" else fo.displayPath(fo.resolve(p, FileManagerOverlay.baseFor(fo))) }) }
                "close_manager", "close_files" -> { FileManagerOverlay.close(); return "VERIFIED: closed the file manager." }
            }
            val live = o !in OTHER_APP
            if (live) FileManagerOverlay.begin(c) { hintFolder(c, a("path")) }
            try { return exec(c, o, a) } finally { if (live) FileManagerOverlay.end() }
        } catch (e: FileFailure) { throw StepFailure(e.message ?: "FAILED") }
    }

    /** The folder the overlay should be showing while this call works (null = leave it where it is). */
    private fun hintFolder(c: Context, spec: String): String? = runCatching {
        val fo = ops(c)
        if (spec.isBlank()) return@runCatching null
        val f = fo.resolve(spec)
        fo.displayPath(if (f.isDirectory) f else f.parentFile ?: f)
    }.getOrNull()

    private fun exec(c: Context, op: String, a: (String) -> String): String {
        val fo = ops(c)
        val confirmed = a("confirmed").equals("true", true)
        val path = a("path"); val to = a("to"); val name = a("name"); val pattern = a("pattern")
        val days = a("older_days").toIntOrNull() ?: 0; val mb = a("min_mb").toDoubleOrNull() ?: 0.0
        val bulk = pattern.isNotBlank() || days > 0 || mb > 0.0
        // "here" is the folder the file manager sheet is showing (the storage root when it is closed): a blank or short name means that folder
        val base = FileManagerOverlay.baseFor(fo)
        fun res(spec: String) = fo.resolve(spec, base)
        /** One named file or folder. A blank name is never "the folder I am in": that would let "delete" remove the folder on screen. */
        fun target(): File = if (path.isBlank()) throw StepFailure("FAILED: which file or folder? Say its name.") else res(path)
        fun dir() = if (path.isBlank()) base else res(path).let { if (it.isDirectory) it else it.parentFile!! }
        fun targets(): List<File> = if (bulk) fo.select(dir(), pattern, days, mb) else listOf(target())
        fun gate(verb: String, t: List<File>): String? =
            if (t.isEmpty()) throw StepFailure("FAILED: no files match.")
            else if (t.size > 1 && !confirmed) "NOT DONE YET. CONFIRM first: $verb ${t.size} items (" + FileOps.human(t.sumOf { it.length() }) + "), for example " + t.take(4).joinToString { it.name } +
                ". Tell the user exactly this, and only after they say yes call again with confirmed=true. Deleted files stay in the trash and can be restored." else null
        return when (op) {
            "list", "ls" -> fo.list(res(path).let { if (it.isDirectory) it else throw StepFailure("FAILED: not a folder.") }.also { FileManagerOverlay.go(fo.displayPath(it)) }, a("sort").ifBlank { "name" })
            "cd", "go", "goto", "navigate" -> {   // show a folder in the sheet and make it "here" (a file: its folder, with the file highlighted)
                val f = res(path); val d = if (f.isDirectory) f else f.parentFile ?: f
                FileManagerOverlay.go(fo.displayPath(d))
                if (f.isFile) FileManagerOverlay.nav(fo.displayPath(d), true, listOf(fo.displayPath(f)))
                "VERIFIED: showing ${if (f.isFile) fo.displayPath(f) else fo.displayPath(d)}."
            }
            "info" -> res(path).let { f -> FileManagerOverlay.reveal(fo, f); FileManagerOverlay.panel("info", fo.displayPath(f)); fo.info(f) }
            "storage", "space" -> fo.storage().also { FileManagerOverlay.panel("storage") }
            "biggest", "largest" -> fo.biggest(dir()).also { FileManagerOverlay.results(fo, "Biggest files", fo.biggestFiles(dir())) }
            "recent", "newest", "latest" -> fo.recent(dir()).also { FileManagerOverlay.results(fo, "Newest files", fo.recentFiles(dir())) }
            "find", "search" -> {
                val q = pattern.ifBlank { name.ifBlank { path } }
                val where = if (pattern.isBlank() && name.isBlank()) fo.resolve("") else dir()
                val plain = FileOps.typeExts(q) == null && '*' !in q && '?' !in q
                fun look(d: java.io.File) = if (plain) fo.search(d, q, days, mb, limit = 60) else fo.select(d, q, days, mb).sortedByDescending { it.lastModified() }.take(60)
                fo.truncated = false
                var l = look(where); var where2 = ""
                if (l.isEmpty() && where.canonicalFile != fo.root.canonicalFile) { l = look(fo.root); where2 = " (nothing in ${fo.displayPath(where)}, so I searched all storage)" }
                FileManagerOverlay.results(fo, if (l.isEmpty()) "Nothing found" else "${l.size}${if (l.size >= 60) "+" else ""} found · $q", l)
                if (l.isEmpty()) "No files found for \"$q\"." + (if (fo.truncated) " The scan was cut short, so a file may exist that I could not reach." else "") else "${l.size} found$where2: " + l.take(15).joinToString("; ") { fo.displayPath(it) + (if (it.isDirectory) "/" else " (" + FileOps.human(it.length()) + ")") } + if (l.size > 15) "; ...and ${l.size - 15} more" else ""
            }
            "read" -> res(path).let { f -> FileManagerOverlay.reveal(fo, f); fo.readText(f) }
            "mkdir", "create_folder", "folder" -> {
                // The model often puts the new folder's name in path ("Downloads/test zone") and leaves name empty: take it from there instead of asking again.
                if (name.isNotBlank()) fo.mkdir(fo.dirFor(path, true, base), name)
                else {
                    val clean = path.trim().trim('"', '\'').trimEnd('/')
                    if (clean.isBlank()) throw StepFailure("FAILED: no folder name was given. Say what the folder should be called.")
                    val existing = runCatching { fo.dirFor(clean, false, base) }.getOrNull()
                    if (existing != null) "VERIFIED: folder already existed ${fo.displayPath(existing)}."
                    else {
                        val cut = clean.lastIndexOf('/')
                        if (cut < 0) fo.mkdir(base, clean) else fo.mkdir(fo.dirFor(clean.substring(0, cut).ifBlank { "/" }, true, base), clean.substring(cut + 1))
                    }
                }
            }
            "create", "create_file", "write", "append" -> {
                val f = if (name.isNotBlank()) File(fo.dirFor(path, true, base), name)
                    else runCatching { res(path) }.getOrNull()?.takeIf { it.isFile }
                        ?: path.trim().trimEnd('/').takeIf { it.isNotBlank() }?.let { p -> File(fo.dirFor(p.substringBeforeLast('/', ""), true, base), p.substringAfterLast('/')) }
                        ?: throw StepFailure("FAILED: give a file name.")
                if (f.isDirectory) throw StepFailure("FAILED: ${f.name} is a folder. Give a file name.")
                fo.write(f, a("text"), op == "append" || a("append").equals("true", true))
            }
            "rename" -> fo.rename(target(), name.ifBlank { throw StepFailure("What is the new name?") })
            // the destination must already exist (or be named by its full path): a name that is not found is never turned into a new folder at the storage root
            "copy" -> { val t = targets(); gate("copy", t) ?: fo.dirFor(to, false, base).let { dst -> t.joinToString("\n") { fo.copy(it, dst, name.takeIf { n -> n.isNotBlank() && t.size == 1 }) } } }
            "move" -> { val t = targets(); gate("move", t) ?: fo.dirFor(to, false, base).let { dst -> t.joinToString("\n") { fo.move(it, dst) } } }
            "delete", "remove" -> { val t = targets(); gate("delete", t) ?: t.joinToString("\n") { fo.delete(it) } }
            "trash" -> fo.listTrash()
            "restore" -> fo.restore(name.ifBlank { path })
            "empty_trash" -> if (confirmed) fo.emptyTrash() else "NOT DONE YET. This permanently deletes everything in the trash (${fo.listTrash()}). Ask the user, then call again with confirmed=true."
            "undo" -> fo.undoLast()
            "zip", "compress" -> { val t = targets(); fo.zip(t, File(t[0].parentFile, name.ifBlank { (if (t.size == 1) t[0].nameWithoutExtension else "archive") + ".zip" })) }
            "unzip", "extract" -> target().let { z -> fo.unzip(z, if (to.isBlank()) z.parentFile!! else fo.dirFor(to, true, base)) }
            "duplicates" -> fo.duplicates(dir()).also { g -> if (g.isNotEmpty()) FileManagerOverlay.results(fo, "${g.size} duplicate groups", g.flatten()) }.let { g -> if (g.isEmpty()) "No duplicate files in ${fo.displayPath(dir())}." else "${g.size} groups of identical files, wasting " + FileOps.human(g.sumOf { it.drop(1).sumOf { f -> f.length() } }) + ": " + g.take(6).joinToString("; ") { it.joinToString(" = ") { f -> fo.displayPath(f) } } }
            "delete_duplicates" -> { val extra = fo.duplicates(dir()).flatMap { it.drop(1) }; gate("delete the extra copies of", extra) ?: extra.joinToString("\n") { fo.delete(it) } }
            "open" -> { val f = target()
                if (f.isDirectory) return FileManagerOverlay.open(c, "/" + fo.displayPath(f).trimStart('/'))
                FileManagerOverlay.close()
                val mt = mime(f); val media = mt.startsWith("audio/") || mt.startsWith("video/")
                val am = c.getSystemService(android.media.AudioManager::class.java)
                // The player's own session answers when Notification access is on; the phone's audio flag also counts Tarx's own voice.
                fun playerOn(): Boolean = com.tarx.app.assistant.CommonSense.mediaPlaying(runCatching {
                    c.getSystemService(android.media.session.MediaSessionManager::class.java)
                        .getActiveSessions(android.content.ComponentName(c, NotificationCleaner::class.java))
                        .map { it.playbackState?.state.let { s -> s == android.media.session.PlaybackState.STATE_PLAYING || s == android.media.session.PlaybackState.STATE_BUFFERING } }
                }.getOrNull(), am.isMusicActive)
                val wasOn = media && playerOn()
                c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri(c, f), mt).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
                // A song or video: really check that sound started (players take a second or two), so "UNCONFIRMED" is not reported for music that is playing.
                val verdict: String? = if (media && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                    var t = 0L; var on = false
                    while (t < 6000L) { Thread.sleep(150); t += 150; if (playerOn()) { on = true; if (!wasOn || t >= 1200L) break } }
                    if (on) "VERIFIED: ${f.name} is playing now (the player reports it). Do not open it again. To check later whether it still plays call system_action media status."
                    else "UNCONFIRMED: asked Android to open ${f.name}, but no player reported sound within 6 seconds. Call system_action media status once and read the screen before saying it failed; a player may be showing a dialog."
                } else null
                verdict ?: "UNCONFIRMED: asked Android to open ${f.name}." }
            "share", "send" -> shareItems(c, fo, if (bulk) targets() else listOf(target()), false, a("app"))
            "sharezip", "share_zip" -> shareItems(c, fo, if (bulk) targets() else listOf(target()), true, a("app"))
            "edit" -> { val f = target()
                if (!f.isFile) throw StepFailure("FAILED: ${f.name} is a folder. Say a file name to edit.")
                fo.readEditable(f)   // refuses a binary or very large file right here, with a clear reason
                FileManagerOverlay.panel("edit", fo.displayPath(f)); "VERIFIED: editing ${f.name} in the file manager. Change the text there and tap Save." }
            "empty_folders" -> fo.emptyFolders(dir()).also { l -> FileManagerOverlay.results(fo, "${l.size} empty folders", l) }.let { l -> if (l.isEmpty()) "No empty folders in ${fo.displayPath(dir())}." else "${l.size} empty folders: " + l.take(10).joinToString("; ") { fo.displayPath(it) } }
            else -> throw StepFailure("files op must be open_manager, close_manager, cd, list, info, storage, biggest, recent, find, read, mkdir, create, write, append, rename, copy, move, delete, trash, restore, empty_trash, undo, zip, unzip, duplicates, delete_duplicates, empty_folders, edit, open, share or sharezip.")
        }
    }
}
