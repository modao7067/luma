package io.github.modao7067.luma.gui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import io.github.modao7067.luma.gui.session.SessionController
import io.github.modao7067.luma.gui.ui.CockpitScreen
import io.github.modao7067.luma.gui.ui.LocalAgentBrowser

class MainActivity : ComponentActivity() {
    private val sessions get() = (application as LumaApplication).sessions
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val createdFields = LinkedHashMap<String, Any?>()
        createdFields["site"] = "MainActivity.onCreate"
        createdFields["source"] = if (savedInstanceState == null) "startup" else "live"
        createdFields["result"] = "ok"
        io.github.modao7067.luma.gui.diag.LumaDiag.emit("ui", "activity.created", createdFields, urgent = savedInstanceState == null)
        io.github.modao7067.luma.gui.diag.LumaDiag.noteUiPhase("activity_created", -1L)
        val decor = window.decorView
        decor.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
            private var recorded = false
            override fun onDraw() {
                if (recorded) return
                recorded = true
                decor.post {
                    runCatching { decor.viewTreeObserver.removeOnDrawListener(this) }
                    val fields = LinkedHashMap<String, Any?>()
                    fields["site"] = "MainActivity.firstFrame"
                    fields["phase"] = "end"
                    fields["result"] = "ok"
                    fields["durationMs"] = io.github.modao7067.luma.gui.diag.DiagAndroid.elapsedSinceProcessStartMs()
                    fields["source"] = "startup"
                    io.github.modao7067.luma.gui.diag.LumaDiag.emit("ui", "first_frame", fields, urgent = true)
                    io.github.modao7067.luma.gui.diag.LumaDiag.noteUiPhase("first_frame", -1L)
                }
            }
        })
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        val explicitSessionId = if (savedInstanceState == null) intent.getStringExtra("sessionId") else null
        if (savedInstanceState == null && explicitSessionId == null) {
            (application as LumaApplication).armUiStartupRestore()
        }
        setContent {
            val app = application as LumaApplication
            CompositionLocalProvider(LocalAgentBrowser provides app.browser) {
                LumaTheme {
                    MainCockpitHost(sessions)
                }
            }
        }
        explicitSessionId?.let(sessions::openSession)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 41)
        }
    }
    override fun onStart() {
        super.onStart()
        io.github.modao7067.luma.gui.diag.FreezeWatchdog.onForeground()
        io.github.modao7067.luma.gui.diag.LumaDiag.noteUiPhase("foreground", -1L)
        val startFields = LinkedHashMap<String, Any?>()
        startFields["site"] = "MainActivity.onStart"
        startFields["phase"] = "foreground"
        startFields["result"] = "begin"
        startFields["source"] = "live"
        io.github.modao7067.luma.gui.diag.LumaDiag.emit("ui", "foreground", startFields, urgent = true)
        val app = application as LumaApplication
        sessions.onActivityStarted(this)
        app.browser.onActivityStarted(this)
    }
    override fun onStop() {
        val app = application as LumaApplication
        app.browser.onActivityStopped(this)
        sessions.onActivityStopped(this)
        sessions.saveDrafts()
        io.github.modao7067.luma.gui.diag.FreezeWatchdog.onBackground()
        val stopFields = LinkedHashMap<String, Any?>()
        stopFields["site"] = "MainActivity.onStop"
        stopFields["phase"] = "background"
        stopFields["result"] = "end"
        stopFields["source"] = "live"
        io.github.modao7067.luma.gui.diag.LumaDiag.emit("ui", "background", stopFields, urgent = true)
        super.onStop()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("sessionId")?.let(sessions::openSession)
    }
}

@Composable
private fun MainCockpitHost(sessions: SessionController) {
    val state by sessions.state.collectAsState()
    val currentSessionId = remember(sessions) { { sessions.state.value.selected?.summary?.id } }
    val currentBlankKey = remember(sessions) { { sessions.state.value.blank.key } }
    CockpitScreen(
        state,
        sessions,
        currentSessionId = currentSessionId,
        currentBlankKey = currentBlankKey,
    )
}
