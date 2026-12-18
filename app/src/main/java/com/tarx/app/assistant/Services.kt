package com.tarx.app.assistant

import android.content.Intent
import android.os.Bundle
import android.service.quicksettings.TileService
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.tarx.app.TarxApp
import com.tarx.app.ui.MainActivity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tarx.app.data.*
import com.tarx.app.executor.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

class TarxTileService : TileService() {
    override fun onClick() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("listen", "Quick Settings tile")
        if (android.os.Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(android.app.PendingIntent.getActivity(this, 1, i, android.app.PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}

/** Handles macro execution requests triggered by external intents (Tasker/MacroDroid, widgets, or shortcuts). */
class TriggerReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
        val app = TarxApp.get(context)
        if (!app.latestPrefs.externalTriggers) {
                    app.controller.setNotice("A Tasker / MacroDroid trigger was ignored: external triggers are turned off in Settings > Tasker / MacroDroid.")
                    return
                }
                val actionName = (intent.getStringExtra("action_name") ?: intent.getStringExtra("action"))?.trim()?.takeIf { it.isNotEmpty() } ?: return
                val rawInputs = intent.getStringExtra("inputs") ?: ""
                val parsedInputs = rawInputs.split(",").mapNotNull {
                    val parts = it.split("=", limit = 2)
                    if (parts.size == 2 && parts[0].isNotBlank()) parts[0].trim() to parts[1].trim() else null
                }.toMap()
                app.controller.runByName(actionName, parsedInputs)
    }
}

/** Foreground service that keeps the microphone allowed while Live mode drives other apps. */
class LiveService : Service() {
    private var wake: android.os.PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("live", "Live mode", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(this, "live").setSmallIcon(com.tarx.app.R.drawable.ic_launcher).setContentTitle("Tarx live mode is on")
            .setContentText(if (system) "Listening with the Android speech recogniser. Tap to open." else if (local) "Listening on this phone (local mode). Tap to open." else "The microphone is streaming to Gemini. Tap to open.").setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        startForeground(42, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                // Wake the display for a few seconds so the Live orb and caption show on the lock screen.
                @Suppress("DEPRECATION")
                runCatching { getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "tarx:wakescreen").acquire(5000L) }
        // Keep the CPU (and the socket + microphone) running while the screen is off, so Live mode keeps listening and acting.
        if (wake == null) wake = getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "tarx:live").apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
        return START_NOT_STICKY
    }
    override fun onDestroy() { runCatching { wake?.release() }; wake = null; super.onDestroy() }
    companion object {
        @Volatile var local = false
        @Volatile var system = false
        fun start(c: Context) = c.startForegroundService(Intent(c, LiveService::class.java))
        fun stop(c: Context) { c.stopService(Intent(c, LiveService::class.java)) }
    }
}


/** Registers Tarx as a selectable default digital assistant (Settings > Apps > Default apps > Digital assistant). */
class TarxVoiceInteractionService : VoiceInteractionService()

class TarxSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = object : VoiceInteractionSession(this) {
        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
            startAssistantActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("listen", "Assistant gesture"))
            hide()
        }
    }
}
