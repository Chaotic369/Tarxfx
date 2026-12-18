package com.tarx.app.assistant

import android.content.Context
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor

/**
 * Microphone clean-up shared by every place Tarx listens.
 *
 * 1. The phone's own echo canceller and noise suppressor, attached to the recording session AND KEPT: an effect object that nobody
 *    holds can be garbage collected, which releases it and switches the effect off without any error. [attach] returns the holder;
 *    the caller releases it when it stops recording.
 * 2. [MicCleaner], a software layer on top: rumble filter, noise gate that follows the room's noise level, and a residual-echo gate
 *    that is raised while Tarx's own voice is coming out of the speaker.
 *
 * [level]: 0 = off (phone effects only), 1 = normal, 2 = strong, 3 = focus (default): only close, loud speech gets through. Background voices,
 * a TV, traffic and Tarx's own voice from the speaker are turned almost fully down, so you may have to speak up a little.
 */
object MicFx {
    @Volatile var level: Int = 3
    /** Set by the local (on-device) mode: true while Tarx's own text-to-speech is coming out of the speaker, so its echo is gated too. */
    @Volatile var localSpeaking: () -> Boolean = { false }

    private const val PREFS = "tarx_mic"

    // ---- the voice Tarx has learned (focus level) ----
    // While Tarx sleeps it keeps listening and keeps learning how loud YOU are: every time you say "Tars" the loudness of that
    // utterance is blended into a saved voice level, which the focus gate then uses to ignore anything quieter (other people, a TV).
    @Volatile var voiceLevel = 0f        // saved, 0 = not learned yet
        private set
    @Volatile var recentLevel = 0f       // loudness of the last speech that passed the gate
    @Volatile var recentAt = 0L
    @Volatile private var lastConfirm = 0L
    private var appCtx: Context? = null

    /** The wake word was just recognised: the speech right before it was the user, so learn from it. */
    fun confirmVoice() {
        val now = System.currentTimeMillis()
        if (level < 3 || now - recentAt > 6_000L || recentLevel < 0.012f || now - lastConfirm < 2_000L) return
        lastConfirm = now
        voiceLevel = if (voiceLevel <= 0f) recentLevel else voiceLevel * 0.85f + recentLevel * 0.15f
        runCatching { appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putFloat("voice_rms", voiceLevel)?.apply() }
    }

    fun init(c: Context) {
        appCtx = c.applicationContext
        voiceLevel = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat("voice_rms", 0f).coerceIn(0f, 0.3f)
        level = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("level_v2", 3).coerceIn(0, 3) }

    fun setLevel(c: Context, v: Int) {
        level = v.coerceIn(0, 3)
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("level_v2", level).apply()
    }

    fun levelName(v: Int = level) = when (v) { 0 -> "off"; 1 -> "normal"; 2 -> "strong"; else -> "focus" }

    /** The attached effects. Keep this object for as long as the recording runs, then call [release]. */
    class Fx(private val aec: AcousticEchoCanceler?, private val ns: NoiseSuppressor?) {
        val echoCancelled: Boolean get() = aec != null
        val noiseSuppressed: Boolean get() = ns != null
        fun release() { runCatching { aec?.release() }; runCatching { ns?.release() } }
    }

    fun attach(audioSessionId: Int): Fx {
        val aec = runCatching {
            if (!AcousticEchoCanceler.isAvailable()) null
            else AcousticEchoCanceler.create(audioSessionId)?.let { e -> if (e.setEnabled(true) == AudioEffect.SUCCESS && e.enabled) e else { e.release(); null } }
        }.getOrNull()
        val ns = runCatching {
            if (!NoiseSuppressor.isAvailable()) null
            else NoiseSuppressor.create(audioSessionId)?.let { e -> if (e.setEnabled(true) == AudioEffect.SUCCESS && e.enabled) e else { e.release(); null } }
        }.getOrNull()
        return Fx(aec, ns)
    }
}

/**
 * Software noise and echo gate for 16 kHz mono 16-bit audio, run on every frame before it is sent.
 * Pure Kotlin (no Android), so it is unit tested.
 *
 * Quiet frames (room noise, fan, a far-away TV, the leftover of Tarx's own voice) are turned down, not cut, so nothing clicks and a real
 * voice that is only a little above the noise still gets through. Anything clearly above the threshold passes unchanged.
 * The numbers are first guesses; they are named constants so they can be tuned on a real phone.
 */
class MicCleaner(private val levelOf: () -> Int = { MicFx.level }) {
    private var px = 0f
    private var py = 0f
    private var floor = 0.004f
    private var gain = 1f
    private var hang = 0
    private var open = true
    private var scratch = FloatArray(0)
    private var voice = 0f        // how loud the person speaks, learned from the frames that passed (focus level)
    private var playHang = 0      // keeps the echo gate up for a moment after the speaker goes quiet

    /** Cleans [n] samples in place. [playRms] is how loud Tarx's own voice is right now (0 = silent), on the same 0..1 full-scale. */
    fun process(buf: ShortArray, n: Int, playRms: Float = 0f) {
        val lvl = levelOf()
        if (lvl <= 0 || n <= 0) return
        val strong = lvl >= 2
        val focus = lvl >= 3
        if (scratch.size < n) scratch = FloatArray(n)
        val hpA = if (focus) HP_A_FOCUS else HP_A

        // 1. rumble / DC filter (about 90 Hz corner)
        var sum = 0.0
        for (i in 0 until n) {
            val x = buf[i] / 32768f
            val y = hpA * (py + x - px)
            px = x; py = y
            scratch[i] = y
            sum += y * y
        }
        val rms = Math.sqrt(sum / n).toFloat()

        // 2. thresholds: the room's noise level, and Tarx's own voice while it plays
        val noiseThr = if (focus) maxOf(floor * 5f, 0.010f) else maxOf(floor * (if (strong) 3.5f else 2.5f), if (strong) 0.006f else 0.004f)
        if (playRms > 0.002f) playHang = ECHO_TAIL_SAMPLES else if (playHang > 0) playHang -= n
        val playing = playRms > 0.002f || playHang > 0
        val echoThr = if (!playing) 0f else maxOf(playRms, if (focus) 0.03f else 0f) * (if (focus) 0.55f else if (strong) 0.20f else 0.12f)
        // focus: follow how loud the person speaks and ignore anything clearly quieter (people in the background, a TV, a far fan)
        val anchor = if (MicFx.voiceLevel > 0f) MicFx.voiceLevel * 0.6f + voice * 0.4f else voice   // learned level first
        val voiceThr = if (focus) (anchor * 0.40f).coerceAtMost(0.09f) else 0f
        val thr = maxOf(noiseThr, echoThr, voiceThr)

        if (rms >= thr) {
            hang = HANG_SAMPLES; open = true
            if (focus) { MicFx.recentLevel = if (MicFx.recentLevel <= 0f) rms else MicFx.recentLevel + (rms - MicFx.recentLevel) * 0.08f; MicFx.recentAt = System.currentTimeMillis() }
            if (focus) voice = if (rms > voice) voice + (rms - voice) * 0.25f else voice + (rms - voice) * 0.03f
        } else { hang -= n; if (hang <= 0) open = false }
        if (focus) voice *= 0.9993f   // forget slowly, so speaking softer again works after a while

        // 3. the noise floor falls fast and rises slowly (faster while the gate is shut)
        floor = if (rms < floor) floor * 0.8f + rms * 0.2f else floor + (rms - floor) * (if (open) 0.0004f else 0.004f)
        floor = floor.coerceIn(0.0004f, 0.05f)

        // 4. gain: opens in about 2.5 ms, closes over the whole frame, so there are no clicks
        val target = if (open) 1f else (if (focus) 0.02f else if (strong) 0.08f else 0.30f)
        val ramp = if (target > gain) minOf(n, 40) else n
        val step = (target - gain) / ramp
        var g = gain
        for (i in 0 until n) {
            if (i < ramp) g += step else g = target
            val v = Math.round(scratch[i] * g * 32768f)
            buf[i] = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort()
        }
        gain = target
    }

    /** Same for little-endian 16-bit bytes ([n] bytes). */
    fun process(bytes: ByteArray, n: Int, playRms: Float = 0f) {
        val cnt = n / 2
        if (cnt <= 0 || levelOf() <= 0) return
        val s = ShortArray(cnt)
        for (i in 0 until cnt) s[i] = ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort()
        process(s, cnt, playRms)
        for (i in 0 until cnt) { val v = s[i].toInt(); bytes[2 * i] = (v and 0xff).toByte(); bytes[2 * i + 1] = ((v shr 8) and 0xff).toByte() }
    }

    private companion object {
        const val HP_A = 0.965f          // 1 - 2*pi*90/16000
        const val HP_A_FOCUS = 0.950f    // about 130 Hz: more rumble and hum out
        const val ECHO_TAIL_SAMPLES = 4000   // 250 ms of room echo after Tarx stops talking
        const val HANG_SAMPLES = 4800    // keep the gate open 300 ms after the last loud frame, so word endings are not clipped
    }
}
