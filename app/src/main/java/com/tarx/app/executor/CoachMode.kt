package com.tarx.app.executor

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.tarx.app.TarxApp
import com.tarx.app.assistant.CoachRules
import com.tarx.app.assistant.TodoStore
import com.tarx.app.data.Redact
import kotlinx.coroutines.*
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** On unlock, asks Gemini for one fresh line about the user's day, shows it and (if the phone is not on silent) says it. */
object CoachMode {
    private fun prefs(c: Context) = c.getSharedPreferences("tarx_coach", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("enabled", on).putLong("snooze", 0L).putLong("last", 0L).apply()
        if (!on) main.post { cancel() }
        scheduleCheckin(c)
    }

    private const val CHECKIN = "com.tarx.app.ALFRED_CHECKIN"

    /** Sets (or clears) the alarm for the next check-in. Inexact: Android may deliver it a few minutes late. */
    fun scheduleCheckin(c: Context) {
        runCatching {
            val am = c.getSystemService(android.app.AlarmManager::class.java)
            val pi = android.app.PendingIntent.getBroadcast(c, 7741, Intent(CHECKIN).setPackage(c.packageName),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            am.cancel(pi)
            val next = com.tarx.app.assistant.AlfredCheckins.next(c.filesDir) ?: return
            if (enabled(c)) am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP,
                next.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(), pi)
        }
    }

    private fun onCheckin(s: AccessibilityService) {
        val due = com.tarx.app.assistant.AlfredCheckins.takeDue(s.filesDir)
        scheduleCheckin(s)
        if (due.isEmpty() || !enabled(s)) return
        scope.launch {
            val topic = due.joinToString("; ") { it.topic.ifBlank { "how their day is going" } }
            val line = try {
                withTimeout(20_000) {
                    CoachRules.clean(TarxApp.get(s).gemini.say(TarxApp.get(s).latestPrefs.model, CoachRules.system(CoachRules.Tone.HELPFUL),
                        "They asked you to check on them now. About: $topic\nIgnore that they unlocked anything; this is the check-in they requested. Ask them about it."))
                }
            } catch (e: TimeoutCancellationException) { null }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { null } ?: "You asked me to check on you, sir. $topic"
            if (!enabled(s)) return@launch
            val p = prefs(s)
            p.edit().putLong("last", System.currentTimeMillis()).putString("day", today()).putString("lines", JSONArray(listOf(line)).toString()).apply()
            show(s, line)
            val audio = s.getSystemService(AudioManager::class.java)
            if (audio.mode == AudioManager.MODE_NORMAL && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL && !audio.isMusicActive) speak(s, line)
        }
    }

    /** What Alfred just said on screen, so a voice reply within 10 minutes has context. */
    fun lastLineNote(c: Context): String {
        val p = prefs(c)
        if (System.currentTimeMillis() - p.getLong("last", 0) > 600_000L) return ""
        val line = runCatching { JSONArray(p.getString("lines", "[]")).let { a -> a.getString(a.length() - 1) } }.getOrNull() ?: return ""
        return "\nA few minutes ago you said to them on screen: $line"
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var svc: AccessibilityService? = null
    private var receiver: BroadcastReceiver? = null
    private var job: Job? = null
    private var card: View? = null
    private var tts: TextToSpeech? = null
    private val hide = Runnable { removeCard() }

    fun attach(s: AccessibilityService) {
        detach()
        svc = s
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_USER_PRESENT -> onUnlock(s)
                    CHECKIN -> onCheckin(s)
                    else -> cancel()
                }
            }
        }
        val f = IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(CHECKIN) }
        ContextCompat.registerReceiver(s, r, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = r
        scheduleCheckin(s)
    }

    fun detach() {
        cancel()
        receiver?.let { r -> runCatching { svc?.unregisterReceiver(r) } }
        receiver = null; svc = null
    }

    private fun cancel() {
        job?.cancel(); job = null
        removeCard()
        runCatching { tts?.shutdown() }; tts = null
    }

    private fun removeCard() {
        main.removeCallbacks(hide)
        card?.let { v -> runCatching { svc?.getSystemService(WindowManager::class.java)?.removeView(v) } }
        card = null
    }

    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun onUnlock(s: AccessibilityService) {
        val p = prefs(s)
        val now = System.currentTimeMillis()
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (!CoachRules.mayTry(enabled(s), now, p.getLong("last", 0), p.getLong("snooze", 0), hour)) return
        if (job?.isActive == true) return
        job = scope.launch {
            delay(3500)
            val audio = s.getSystemService(AudioManager::class.java)
            if (audio.mode != AudioManager.MODE_NORMAL) return@launch
            if (!CoachRules.appAllowed(s.rootInActiveWindow?.packageName?.toString())) return@launch
            val day = today()
            val earlier = if (p.getString("day", "") == day)
                runCatching { JSONArray(p.getString("lines", "[]")).let { a -> List(a.length()) { a.getString(it) } } }.getOrDefault(emptyList())
                else emptyList()
            val (pending, done) = withContext(Dispatchers.IO) {
                val a = JSONArray(TodoStore.todayJson(s))
                val all = List(a.length()) { a.getJSONObject(it) }
                fun names(d: Boolean) = all.filter { it.optBoolean("done") == d }.map { Redact.text(it.optString("title")).take(100) }
                names(false) to names(true)
            }
            val tone = CoachRules.tone(earlier.size, pending.size, p.getString("gentle", "") == day)
            val app = TarxApp.get(s)
            p.edit().putLong("last", now).apply()   // also spaces out failed attempts
            val line = try {
                withTimeout(20_000) {
                    CoachRules.clean(app.gemini.say(app.latestPrefs.model, CoachRules.system(tone),
                        CoachRules.user(SimpleDateFormat("EEEE h:mm a", Locale.US).format(Date()), pending, done, earlier) +
                            "\nYour notebook on them:\n" + runCatching { com.tarx.app.assistant.AlfredStore.summary(com.tarx.app.assistant.AlfredStore.load(s.filesDir), java.time.LocalDate.now()) }.getOrDefault("")))
                }
            } catch (e: TimeoutCancellationException) { null }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { null } ?: return@launch
            if (!enabled(s)) return@launch
            p.edit().putString("day", day).putString("lines", JSONArray((earlier + line).takeLast(12)).toString()).apply()
            show(s, line)
            if (audio.ringerMode == AudioManager.RINGER_MODE_NORMAL && !audio.isMusicActive) speak(s, line)
        }
    }

    private fun speak(s: Context, line: String) {
        runCatching { tts?.shutdown() }
        tts = TextToSpeech(s.applicationContext) { status ->
            main.post {
                if (status == TextToSpeech.SUCCESS) tts?.let {
                    it.language = Locale("en", "IN")
                    it.speak(com.tarx.app.assistant.Pronounce.forSpeech(line), TextToSpeech.QUEUE_FLUSH, null, "tarx_coach")
                }
            }
        }
    }

    private fun show(s: AccessibilityService, line: String) {
        removeCard()
        val d = s.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        fun button(label: String, onTap: () -> Unit) = TextView(s).apply {
            text = label; textSize = 13f; setTextColor(Color.parseColor("#A1A1AA"))
            setPadding(px(2), px(12), px(10), px(4)); setOnClickListener { onTap() }
        }
        val box = LinearLayout(s).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18), px(16), px(18), px(12))
            background = GradientDrawable().apply { setColor(Color.parseColor("#F018181B")); cornerRadius = 22 * d }
            addView(TextView(s).apply { text = line; textSize = 15.5f; setTextColor(Color.WHITE) })
            addView(LinearLayout(s).apply {
                addView(button("Reply") {
                    cancel()
                    val live = TarxApp.get(s).live
                    if (!live.active.value) live.trigger("Alfred")
                })
                addView(button("Okay") { cancel() })
                addView(button("Leave me alone") {
                    prefs(s).edit().putLong("snooze", System.currentTimeMillis() + CoachRules.SNOOZE_MS).apply(); cancel()
                })
                addView(button("Not feeling good") {
                    prefs(s).edit().putString("gentle", today()).apply(); cancel()
                })
            })
        }
        val lp = WindowManager.LayoutParams(
            s.resources.displayMetrics.widthPixels - px(24), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = px(48) }
        if (runCatching { s.getSystemService(WindowManager::class.java).addView(box, lp) }.isSuccess) {
            card = box
            main.postDelayed(hide, 15_000)
        }
    }
}
