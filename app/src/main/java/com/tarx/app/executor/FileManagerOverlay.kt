package com.tarx.app.executor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.tarx.app.TarxApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * The file manager: a small half-screen sheet (assets/overlay/files.html) that pops up when a file task starts and shows
 * every change as it happens. Tap the dim area outside it, press back, or say "close" and it goes away.
 * All real work stays in [FileOps]; this only shows it, and lets the user do the same things by hand.
 */
object FileManagerOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var wm: WindowManager? = null
    private var ready = false
    private var startPath = ""
    private val queue = ArrayList<String>()
    @Volatile private var busy = 0
    /** After the user dismisses the sheet, the rest of the same task must not pop it back up. */
    @Volatile private var quietUntil = 0L
    /** The folder the sheet is showing right now ("" = the storage root), so "create folder x" lands where the user is looking. */
    @Volatile var cwd = ""
        private set
    /** Right after a voice "go to", ignore the page's own position reports until it has caught up. */
    @Volatile private var holdUntil = 0L

    val isOpen: Boolean get() = web != null

    // Heavy or slow work (copy, zip, scans, searches) never runs on the page's thread: reads and writes have their own background threads,
    // and the page gets the answer through fm.done(id, json). Writes run one at a time, in the order they were asked.
    private fun daemon(name: String) = ThreadFactory { r -> Thread(r, name).also { it.isDaemon = true } }
    private val reader by lazy { Executors.newCachedThreadPool(daemon("fm-read")) }
    private val writer by lazy { Executors.newSingleThreadExecutor(daemon("fm-write")) }

    // Live watching: the page says which folders it shows; changes made by ANY app in them are pushed back as "ext" events.
    private val watchers = HashMap<String, FileObserver>()
    private val pendingExt = HashMap<String, LinkedHashSet<String>>()
    private var extScheduled = false
    private const val WATCH_MASK = FileObserver.CREATE or FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE

    private fun setWatch(c: Context, rels: List<String>) {
        if (web == null) return
        val want = rels.map(::norm).distinct().take(12).toSet()
        watchers.keys.filter { it !in want }.forEach { k -> watchers.remove(k)?.stopWatching() }
        val fo = FileTools.opsOrNull(c) ?: return
        for (rel in want) {
            if (rel in watchers) continue
            val dir = runCatching { fo.at(rel) }.getOrNull()?.takeIf { it.isDirectory } ?: continue
            @Suppress("DEPRECATION")
            val o = object : FileObserver(dir.path, WATCH_MASK) {
                override fun onEvent(event: Int, path: String?) { if (path != null) main.post { noteExt(rel, path) } }
            }
            o.startWatching(); watchers[rel] = o
        }
    }

    private fun noteExt(rel: String, name: String) {
        if (web == null) return
        pendingExt.getOrPut(rel) { LinkedHashSet() }.add(name)
        if (!extScheduled) { extScheduled = true; main.postDelayed({ flushExt() }, 220L) }
    }

    private fun flushExt() {
        extScheduled = false
        val snap = HashMap(pendingExt); pendingExt.clear()
        snap.forEach { (dir, names) -> ev("ext", JSONObject().put("dir", dir).put("names", JSONArray(names.take(60)))) }
    }

    private fun stopWatching() { watchers.values.forEach { runCatching { it.stopWatching() } }; watchers.clear(); pendingExt.clear() }

    /** Asks the page to open a panel: storage, sort (arg = name/date/size/type), hidden (arg = true/false), edit / info (arg = path). */
    fun panel(kind: String, arg: String = "") { if (isOpen) ev("panel", JSONObject().put("kind", kind).put("arg", if (kind == "edit" || kind == "info") norm(arg) else arg)) }

    /** The folder voice and tools should treat as "here": the sheet's folder while it is open, the storage root otherwise. */
    fun baseFor(fo: FileOps): File {
        if (!isOpen) return fo.at("")
        return runCatching { fo.at(cwd) }.getOrNull()?.takeIf { it.isDirectory } ?: fo.at("")
    }

    /** Shows [rel] in the sheet and makes it "here". */
    fun go(rel: String) {
        cwd = norm(rel); holdUntil = System.currentTimeMillis() + 1500L
        nav(rel, true, emptyList(), go = true)
    }

    // ---------- open and close ----------
    /** "open file manager": shows the sheet (at [spec] when given). */
    fun open(c: Context, spec: String = ""): String {
        val fo = FileTools.ops(c)
        val start = runCatching { if (spec.isBlank()) "" else fo.resolve(spec).let { if (it.isDirectory) it else it.parentFile ?: it }.let(fo::displayPath) }.getOrNull() ?: ""
        quietUntil = 0L
        if (!show(c, norm(start))) throw StepFailure(
            if (TarxAccessibilityService.instance == null && !Settings.canDrawOverlays(c)) "FAILED: Tarx needs permission to draw over other apps (or the accessibility service on) to show the file manager."
            else "FAILED: the file manager did not appear in time. Say open file manager again.")
        if (isOpen && start.isNotEmpty()) go(start)
        return "VERIFIED: the file manager is open${if (start.isNotEmpty() && start != "/") " at $start" else ""}. Say what to do with the files; say close when done."
    }

    fun close() { onMain { hide() } }

    private fun hide() {
        val v = web ?: return
        quietUntil = System.currentTimeMillis() + 12_000L
        val m = wm
        web = null; ready = false; queue.clear(); busy = 0; cwd = ""
        stopWatching()
        runCatching { v.evaluateJavascript("fm.bye()", null) }
        main.postDelayed({ runCatching { m?.removeView(v) }; runCatching { v.destroy() } }, 190L)
    }

    private fun show(c: Context, rel: String): Boolean = onMain {
        if (web != null) return@onMain true
        val svc = TarxAccessibilityService.instance
        val type = when {
            svc != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(c) -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> return@onMain false
        }
        val host = svc ?: c.applicationContext
        val manager = host.getSystemService(WindowManager::class.java) ?: return@onMain false
        val v = WebView(host)
        v.settings.javaScriptEnabled = true
        v.setBackgroundColor(0)
        v.isFocusableInTouchMode = true
        v.addJavascriptInterface(Bridge(c.applicationContext), "N")
        v.webViewClient = object : WebViewClient() {}
        v.setOnKeyListener { _, code, e -> if (code == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) { hide(); true } else false }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT
        ).apply { softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN }
        v.loadUrl("file:///android_asset/overlay/files.html")
        if (runCatching { manager.addView(v, p) }.isFailure) { v.destroy(); return@onMain false }
        web = v; wm = manager; ready = false; startPath = rel; cwd = rel; queue.clear()
        v.requestFocus()
        true
    } == true

    /** The page calls this once it has loaded: send the look and the first folder, then everything that happened meanwhile. */
    private fun pageReady(c: Context) = main.post {
        val v = web ?: return@post
        ready = true
        v.evaluateJavascript("fm.init(${JSONObject().put("path", startPath).put("theme", look(c))})", null)
        queue.forEach { v.evaluateJavascript(it, null) }; queue.clear()
    }

    /** Background, radius, outline and accent come from the user's Overlay settings, so the sheet matches the rest of Tarx. */
    private fun look(c: Context): JSONObject {
        val p = TarxApp.get(c).latestPrefs
        return JSONObject().put("bg", p.overlayBg).put("accent", p.accent).put("radius", p.overlayRadius).put("opacity", p.overlayOpacity)
            .put("outline", p.overlayOutline).put("text", p.overlayText.toDouble())
    }

    // ---------- live feed ----------
    private fun js(code: String) = main.post { val v = web ?: return@post; if (ready) v.evaluateJavascript(code, null) else queue.add(code) }
    private fun ev(name: String, d: JSONObject = JSONObject()) = js("fm.ev(${JSONObject.quote(name)},$d)")
    private fun norm(p: String) = if (p == "/") "" else p.trim('/')

    /** A task is starting: pop the sheet up (already looking at the right folder) and show the working line. */
    fun begin(c: Context, hint: () -> String?) {
        busy++
        if (!isOpen && System.currentTimeMillis() < quietUntil) return
        if (!isOpen) { val h = norm(hint() ?: ""); if (!show(c, h)) { busy--; return } }
        ev("busy", JSONObject().put("on", true))
    }
    fun end() { if (busy > 0) busy--; if (isOpen) ev("busy", JSONObject().put("on", false)) }

    /** Called by [FileOps] after every verified change. */
    fun onFileEvent(e: FileOps.FileEvent) {
        if (!isOpen) return
        ev("op", JSONObject().put("kind", e.kind).put("path", norm(e.path)).put("from", norm(e.from)))
    }

    /** [go] = the page must jump into that folder (it becomes the folder shown); without it the page only reveals the spot. */
    fun nav(rel: String, dir: Boolean, hi: List<String> = emptyList(), go: Boolean = false) {
        if (!isOpen) return
        if (go && dir) { cwd = norm(rel); holdUntil = System.currentTimeMillis() + 1500L }
        ev("nav", JSONObject().put("path", norm(rel)).put("dir", dir).put("go", go).put("hi", JSONArray(hi.map(::norm))))
    }
    /** Shows a file or folder the task looked at (info, read). */
    fun reveal(fo: FileOps, f: File) {
        if (!isOpen) return
        val r = fo.displayPath(f)
        if (f.isDirectory) nav(r, true) else nav(fo.displayPath(f.parentFile ?: f), true, listOf(r))
    }
    /** A list the task produced (found files, biggest, duplicates). */
    fun results(fo: FileOps, title: String, files: List<File>) {
        if (!isOpen) return
        val a = JSONArray(); files.take(80).forEach { a.put(JSONObject().put("p", norm(fo.displayPath(it))).put("d", it.isDirectory)) }
        ev("results", JSONObject().put("title", title).put("paths", a))
    }

    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrNull()
        val latch = CountDownLatch(1); var out: T? = null
        main.post { out = runCatching(block).getOrNull(); latch.countDown() }
        latch.await(6, TimeUnit.SECONDS)   // the first WebView on a cold phone can take a few seconds
        return out
    }

    // ---------- what the page can ask the phone ----------
    private class Bridge(private val c: Context) {
        private fun fo() = FileTools.ops(c)
        private fun msgOf(e: Throwable) = (e.message ?: "Failed").removePrefix("FAILED: ").replace(Regex("\\. Ask the user.*$"), ".").take(160)
        private fun err(e: Throwable) = JSONObject().put("ok", false).put("msg", msgOf(e)).toString()
        private fun ok(msg: String, vararg more: Pair<String, Any>): String {
            val o = JSONObject().put("ok", true).put("msg", msg.removePrefix("VERIFIED: "))
            more.forEach { (k, v) -> o.put(k, v) }
            return o.toString()
        }
        private fun item(f: FileOps, x: File) = JSONObject().put("p", norm(f.displayPath(x))).put("d", if (x.isDirectory) 1 else 0).put("s", if (x.isFile) x.length() else 0L).put("m", x.lastModified())

        @JavascriptInterface fun ready() = pageReady(c)
        @JavascriptInterface fun close() = FileManagerOverlay.close()
        /** The page tells the phone which folder it is showing (after the user taps into one by hand, or a voice "go to"). */
        @JavascriptInterface fun here(p: String) { if (System.currentTimeMillis() >= holdUntil) cwd = norm(p) }
        /** The folders on screen right now (the open one and any expanded ones): the phone watches them and reports changes by any app. */
        @JavascriptInterface fun watch(json: String) {
            val l = runCatching { val a = JSONArray(json); (0 until a.length()).map { a.getString(it) } }.getOrDefault(emptyList())
            main.post { setWatch(c, l) }
        }
        @JavascriptInterface fun getp(k: String): String = c.getSharedPreferences("tarx_fm", Context.MODE_PRIVATE).getString(k, "") ?: ""
        @JavascriptInterface fun setp(k: String, v: String) { c.getSharedPreferences("tarx_fm", Context.MODE_PRIVATE).edit().putString(k, v).apply() }
        @JavascriptInterface fun copyText(t: String) { main.post { runCatching { c.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("path", t)) } } }

        /** A folder with size, date and item count for every row, in one call. Hidden (dot) items only when asked. */
        @JavascriptInterface fun lsx(rel: String, hidden: Boolean): String = runCatching {
            val a = JSONArray()
            val f = fo()
            f.listDetailed(f.at(rel), hidden).forEach { e -> a.put(JSONObject().put("n", e.name).put("d", if (e.dir) 1 else 0).put("s", e.size).put("m", e.mod).put("c", e.count)) }
            a.toString()
        }.getOrDefault("[]")

        /** Used / total / free storage: instant. The per-kind breakdown comes from req("scan"). */
        @JavascriptInterface fun space(): String = runCatching {
            val (u, t, fr) = fo().space()
            JSONObject().put("u", u).put("t", t).put("f", fr).toString()
        }.getOrDefault("{}")

        /** A path typed in the address bar. Uses the same forgiving matching as voice ("downloads/trip photoz"). */
        @JavascriptInterface fun goto(text: String): String = runCatching {
            val f = fo()
            val t = text.trim().replace(Regex("^(phone|/storage/emulated/0)(/|$)", RegexOption.IGNORE_CASE), "")
            val hit = if (t.isBlank()) f.at("") else f.resolve(t)
            JSONObject().put("ok", true).put("p", norm(f.displayPath(hit))).put("d", if (hit.isDirectory) 1 else 0).toString()
        }.getOrElse { err(it) }

        @JavascriptInterface fun open(rel: String): String = runCatching {
            FileTools.run(c, "open") { k -> if (k == "path") rel else "" }; "1"
        }.getOrElse { err(it) }

        /**
         * Everything that can take time. The answer arrives as fm.done(id, json).
         * kind: act (change files, one at a time in order), save (a text file), find, smart, size, read, detail, scan.
         */
        @JavascriptInterface fun req(id: Int, kind: String, a: String, b: String) {
            val pool = if (kind == "act" || kind == "save") writer else reader
            pool.execute {
                val out = runCatching { handle(kind, a, b) }.getOrElse { err(it) }
                val lit = JSONObject.quote(out).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                main.post { web?.evaluateJavascript("fm.done($id,$lit)", null) }
            }
        }

        private fun handle(kind: String, a: String, b: String): String {
            val f = fo()
            return when (kind) {
                "act" -> doAct(f, a)
                "find" -> {
                    val q = SmartQuery.parse(b)
                    val l = f.find(f.at(a), q, 150)
                    val arr = JSONArray(); l.forEach { arr.put(item(f, it)) }
                    ok("${l.size} found", "items" to arr, "trunc" to f.truncated)
                }
                "smart" -> {
                    val base = f.at(a); f.truncated = false
                    val groups = ArrayList<List<File>>()
                    val list: List<File> = when (b) {
                        "recent" -> f.recentFiles(base, 60)
                        "large" -> f.biggestFiles(base, 60)
                        "duplicates" -> { groups.addAll(f.duplicates(base)); groups.flatten() }
                        "empty" -> f.emptyFolders(base)
                        else -> f.select(base, "type:$b").sortedByDescending { it.lastModified() }.take(200)
                    }
                    val arr = JSONArray()
                    if (groups.isNotEmpty()) groups.forEachIndexed { gi, g -> g.forEach { x -> arr.put(item(f, x).put("g", gi)) } }
                    else list.forEach { arr.put(item(f, it)) }
                    ok("${list.size}", "items" to arr, "trunc" to f.truncated, "wasted" to groups.sumOf { g -> g.drop(1).sumOf { x -> x.length() } })
                }
                "size" -> { val x = f.at(a); ok("size", "size" to f.deepSize(x), "trunc" to f.truncated) }
                "read" -> { val x = f.at(a); val t = f.readEditable(x); ok("read", "text" to t, "size" to x.length(), "mod" to x.lastModified()) }
                "detail" -> {
                    val x = f.at(a)
                    ok("detail", "name" to (if (x == f.at("")) "Phone" else x.name), "path" to norm(f.displayPath(x)), "dir" to x.isDirectory, "size" to (if (x.isFile) x.length() else 0L),
                        "mod" to x.lastModified(), "count" to (if (x.isDirectory) (x.list()?.size ?: 0) else -1), "mime" to (if (x.isFile) FileTools.mime(x) else "folder"))
                }
                "scan" -> {
                    val m = f.breakdown(); val o = JSONObject(); m.forEach { (k, v) -> o.put(k, v) }
                    ok("scan", "cats" to o, "trunc" to f.truncated)
                }
                "save" -> {
                    val o = JSONObject(a); val x = f.at(o.getString("p"))
                    if (!o.optBoolean("force") && x.exists() && o.optLong("mod") > 0 && x.lastModified() != o.optLong("mod"))
                        return JSONObject().put("ok", false).put("conflict", true).put("msg", "${x.name} was changed by another app since you opened it.").toString()
                    val r = f.write(x, b, false)
                    ok(r, "mod" to x.lastModified(), "size" to x.length())
                }
                else -> throw FileFailure("FAILED: unknown request.")
            }
        }

        private fun doAct(f: FileOps, json: String): String {
            val o = JSONObject(json)
            fun paths() = (0 until (o.optJSONArray("paths")?.length() ?: 0)).map { o.getJSONArray("paths").getString(it) }
            fun items() = paths().map { f.at(it) }.also { if (it.isEmpty()) throw FileFailure("FAILED: nothing selected.") }
            fun destDir(): File = f.at(o.optString("to")).also { if (!it.isDirectory) throw FileFailure("FAILED: the destination must be an existing folder.") }
            fun ensureDir(d: File): File {
                if (d.isDirectory) return d
                if (d.exists()) throw FileFailure("FAILED: ${d.name} is a file, not a folder.")
                val parent = ensureDir(d.parentFile ?: f.at(""))
                f.mkdir(parent, d.name)
                return d
            }
            return when (o.getString("op")) {
                "new" -> {
                    // Anywhere: the location is made too if it does not exist yet. kind decides file or folder; without it a name with an extension is a file.
                    var cur = ensureDir(f.at(o.optString("dir")))
                    val raw = o.getString("path").trim()
                    val parts = raw.split('/').map { it.trim() }.filter { it.isNotEmpty() }
                    if (parts.isEmpty()) throw FileFailure("FAILED: give a name.")
                    val kind = o.optString("kind")
                    val isFile = when (kind) { "file" -> true; "folder" -> false; else -> !raw.endsWith("/") && Regex("\\.[^.\\s]+$").containsMatchIn(parts.last()) }
                    var made: File = cur
                    parts.forEachIndexed { i, part ->
                        if (i == parts.lastIndex && isFile) { val t = f.uniqueTarget(cur, part); f.write(t, o.optString("text"), false); made = t }
                        else { f.mkdir(cur, part); cur = File(cur, part); made = cur }
                    }
                    ok("Created ${parts.joinToString("/")}", "p" to norm(f.displayPath(made)), "file" to isFile)
                }
                "rename" -> ok(f.rename(f.at(o.getString("path")), o.getString("name")))
                "delete" -> { val l = items(); l.forEach { f.delete(it) }; ok("Deleted ${l.size}") }
                "copy" -> { val to = destDir(); items().forEach { f.copy(it, to) }; ok("Copied") }
                "move" -> { val to = destDir(); items().forEach { f.move(it, to) }; ok("Moved") }
                "undo" -> { repeat(o.optInt("n", 1)) { f.undoLast() }; ok("Undone") }
                "zip" -> {
                    val l = items()
                    val name = o.optString("name").ifBlank { (if (l.size == 1) (if (l[0].isFile) l[0].nameWithoutExtension else l[0].name) else "archive") + ".zip" }
                    ok(f.zip(l, File(l[0].parentFile ?: f.at(""), name)))
                }
                "unzip" -> {
                    val z = f.at(o.getString("path"))
                    if (!z.isFile) throw FileFailure("FAILED: ${z.name} is not a file.")
                    ok(f.unzip(z, if (o.optString("to").isBlank()) z.parentFile ?: f.at("") else destDir()))
                }
                "share" -> ok(FileTools.shareItems(c, f, items(), false, ""))
                "sharezip" -> ok(FileTools.shareItems(c, f, items(), true, ""))
                else -> throw FileFailure("FAILED: unknown action.")
            }
        }
    }
}
