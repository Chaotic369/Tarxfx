package com.tarx.app

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import android.app.Application
import android.content.Context
import com.tarx.app.assistant.*
import com.tarx.app.data.*
import com.tarx.app.executor.OverlayManager
import com.tarx.app.gemini.GeminiClient
import com.tarx.app.recorder.Recorder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

class TarxApp : Application() {
    val db: TarxDb by lazy { TarxDb.build(this) }
    val settings: SettingsRepo by lazy { SettingsRepo(this) }
    val repo: Repo by lazy { Repo(this, db.dao()) }
    val gemini: GeminiClient by lazy { GeminiClient(settings) }
    val controller: Controller by lazy { Controller(this, repo, settings, gemini) }
    val overlay: OverlayManager by lazy { OverlayManager(this) }
    val recorder: Recorder by lazy { Recorder(packageName) }
    @Volatile var latestPrefs: Prefs = Prefs()
        val live: LiveSession by lazy { LiveSession(this) }

    override fun onCreate() {
        super.onCreate()
        runCatching { com.tarx.app.executor.FileTools.warm(this) }   // background file index: every file search after this is instant
        runCatching { com.tarx.app.assistant.MicFx.init(this) }   // saved noise / echo cleaning level
        runCatching { com.tarx.app.data.SpeedLog.attachFile(java.io.File(filesDir, "speed_log.jsonl")) }   // F18
        com.tarx.app.executor.ScreenRules.provider = { settings.userRulesCache }
        com.tarx.app.executor.SelfHeal.known = { pkg -> com.tarx.app.assistant.AppCatalog.known(this, pkg) }
        com.tarx.app.executor.SelfHeal.onHealed = { pkg, old, fixed ->   // save the repaired target into every task of that app that used the old one
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    repo.snapshot().second.filter { it.packageName == pkg && it.steps.any { s -> s.target == old } }.forEach { a ->
                        repo.saveAction(a.copy(steps = a.steps.map { s -> if (s.target == old) s.copy(target = fixed) else s }))
                    }
                }
            }
        }
        com.tarx.app.executor.ScreenIndex.onRead = { pkg, nodes -> CoroutineScope(Dispatchers.IO).launch { runCatching { com.tarx.app.assistant.AppCatalog.learn(this@TarxApp, pkg, nodes) } } }   // node search in the task editor   // "ON <text> => TAP <label>" rules, enforced by the step executor
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                    var wakeStarted = false
                    settings.prefs.collect {
                        latestPrefs = it
                        // Keep Tarx always listening (also with the screen off) when the wake word is enabled.
                        if (it.wakeEnabled && !wakeStarted) { wakeStarted = true; runCatching { WakeControl.start(this@TarxApp, it.wakeEngine) } }
                    }
                }
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { com.tarx.app.assistant.Understand.warmUp() }   // Hindi / Hinglish vocabulary + regexes, started first so no spoken command waits for it
        // Rewrite tarx_memory.json whenever a rule or saved action changes (and once at start).
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            combine(settings.prefs.map { it.userRules }, repo.actions) { rules, actions -> rules to actions }
                .distinctUntilChanged()
                .collect { (rules, actions) -> runCatching { com.tarx.app.data.MemoryFile.write(this@TarxApp, rules, actions) } }
        }
        com.tarx.app.data.CloudSync.start(this)
        controller.onStatus = { overlay.showPill(it) }
        runCatching { com.tarx.app.executor.ClipWatcher.start(this) }                 // clipboard history (item 7)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { com.tarx.app.executor.OrganizerWatcher.refresh(this@TarxApp) } }   // auto-organizer rules (item 10)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { repo.installedApps() }                                       // app list
            runCatching { repo.warm() }                                                // saved actions, shortcuts, phone contacts
            runCatching { repo.matcher().match("open warm up") }                       // compiles the ~40 control patterns and the matcher before the first real command
            runCatching { if (!settings.geminiKey().isNullOrBlank()) gemini.preconnect() }
            runCatching { if (!settings.geminiKey().isNullOrBlank()) com.tarx.app.assistant.LiveWarm.warm() }   // voice socket handshake done before the first "Hey Tarx"
            runCatching { com.tarx.app.executor.ScreenOcr.warm() }
        }   // everything the first command would otherwise build, built now, off the main thread
    }
    companion object { fun get(c: Context) = c.applicationContext as TarxApp }
}
