package io.github.modao7067.luma.gui

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import io.github.modao7067.luma.gui.session.SessionController
import io.github.modao7067.luma.gui.session.SessionManagementBinding
import io.github.modao7067.luma.gui.session.SessionManagementServer

class LumaApplication : Application() {
    val browser by lazy { io.github.modao7067.luma.gui.browser.AgentBrowser(this) }
    @Volatile private var lastMemoryEventMs = 0L
    @Volatile private var sessionsReady = false
    @Volatile private var uiStartupRestorePending = false
    val sessions: SessionController by lazy {
        val armUi = uiStartupRestorePending
        uiStartupRestorePending = false
        SessionController(this, armStartupUiRestore = armUi).also { sessionsReady = true }
    }
    internal fun armUiStartupRestore() {
        if (sessionsReady) {
            sessions.beginStartupUiRestore()
        } else {
            uiStartupRestorePending = true
        }
    }
    private val managementScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val management by lazy {
        SessionManagementBinding(this) { token -> SessionManagementServer(token, { sessions.manage(it) }, managementScope) }
    }
    override fun onCreate() {
        super.onCreate()
        val diagProc = io.github.modao7067.luma.gui.diag.DiagAndroid.initialize(this)
        io.github.modao7067.luma.gui.diag.DiagCrashHandler.install()
        io.github.modao7067.luma.gui.diag.FreezeWatchdog.install()
        io.github.modao7067.luma.gui.diag.DiagAndroid.recordProcessStart(diagProc)
        io.github.modao7067.luma.gui.diag.ExitInfoCollector.collectAsync(this)
        io.github.modao7067.luma.gui.i18n.LumaI18n.onConfigurationChanged(resources.configuration)
        io.github.modao7067.luma.gui.ui.LumaSelectionConfiguration.initialize()
        if (getProcessName() == packageName) {
            management
            io.github.modao7067.luma.gui.runtime.DotsRuntimeAssets.ensureInstalledAsync(this)
            if (io.github.modao7067.luma.gui.runtime.DebianRootMode.isEnabled(this)) {
                Thread({ io.github.modao7067.luma.gui.runtime.DebianRootMode.refreshInstalled(this) }, "LumaRootRefresh").start()
            }
        }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        io.github.modao7067.luma.gui.i18n.LumaI18n.onConfigurationChanged(newConfig)
        if (sessionsReady) sessions.onLocaleChanged()
    }
    private fun clearUiCaches() {
        io.github.modao7067.luma.gui.ui.MediaFrameCache.clear()
        io.github.modao7067.luma.gui.ui.clearFormulaBitmapCache()
        io.github.modao7067.luma.gui.ui.clearTypesetCache()
        io.github.modao7067.luma.gui.ui.clearEditPreviewCache()
        io.github.modao7067.luma.gui.ui.clearCodeHighlightCaches()
        io.github.modao7067.luma.gui.ui.clearIntralineCache()
    }
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val now = System.currentTimeMillis()
            if (now - lastMemoryEventMs >= 5_000L) {
                lastMemoryEventMs = now
                val fields = LinkedHashMap<String, Any?>()
                fields["site"] = "LumaApplication.onTrimMemory"
                fields["metrics"] = mapOf("level" to level)
                fields["source"] = "live"
                io.github.modao7067.luma.gui.diag.LumaDiag.emit("app", "memory.trim", fields)
            }
            clearUiCaches()
        }
    }
    override fun onLowMemory() {
        super.onLowMemory()
        val fields = LinkedHashMap<String, Any?>()
        fields["site"] = "LumaApplication.onLowMemory"
        fields["source"] = "live"
        fields["result"] = "ok"
        io.github.modao7067.luma.gui.diag.LumaDiag.emit("app", "memory.low", fields, urgent = true)
        clearUiCaches()
    }
}
