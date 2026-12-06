package io.github.modao7067.luma.gui.browser

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.webkit.ValueCallback
import android.webkit.WebBackForwardList
import android.webkit.WebHistoryItem
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.app.ActivityOptionsCompat
import io.github.modao7067.luma.gui.ui.AttachedBrowserPane
import io.github.modao7067.luma.gui.ui.LocalAgentBrowser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class AgentBrowserLifecyclePolicyTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as Application

    private fun configWithNightMode(nightMode: Int): Configuration =
        Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
        }

    private fun webBackgroundColor(web: WebView): Int =
        (web.background as? ColorDrawable)?.color ?: Shadows.shadowOf(web).backgroundColor

    @Test fun syncThemeUpdatesExistingAndNewlyCreatedWebViewsAcrossLightAndDarkModes() {
        val browser = AgentBrowser(app)
        val lightSurface = 0xFFF9F9F7.toInt()
        val darkSurface = 0xFF0B0B0B.toInt()
        browser.setActiveChatSession("s1")
        browser.syncTheme(app, configWithNightMode(Configuration.UI_MODE_NIGHT_NO), darkTheme = false, surfaceArgb = lightSurface)

        val first = browser.newTab(owner = "s1", url = "https://example.com/one")
        val firstWeb = requireNotNull(first.webView)
        assertEquals(Configuration.UI_MODE_NIGHT_NO, firstWeb.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals(lightSurface, webBackgroundColor(firstWeb))

        browser.syncTheme(app, configWithNightMode(Configuration.UI_MODE_NIGHT_YES), darkTheme = true, surfaceArgb = darkSurface)
        assertTrue(browser.lastDarkTheme)
        assertEquals(darkSurface, browser.lastSurfaceArgb)
        assertEquals(Configuration.UI_MODE_NIGHT_YES, firstWeb.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals(darkSurface, webBackgroundColor(firstWeb))

        val second = browser.newTab(owner = "s1", url = "https://example.com/two")
        val secondWeb = requireNotNull(second.webView)
        assertEquals(Configuration.UI_MODE_NIGHT_YES, secondWeb.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals(darkSurface, webBackgroundColor(secondWeb))

        browser.syncTheme(app, configWithNightMode(Configuration.UI_MODE_NIGHT_NO), darkTheme = false, surfaceArgb = lightSurface)
        assertFalse(browser.lastDarkTheme)
        assertEquals(Configuration.UI_MODE_NIGHT_NO, firstWeb.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals(Configuration.UI_MODE_NIGHT_NO, secondWeb.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals(lightSurface, webBackgroundColor(firstWeb))
        assertEquals(lightSurface, webBackgroundColor(secondWeb))
    }

    @Test fun attachedWebViewRetainsSyncedNightConfigurationThroughAttachAndDetach() {
        val browser = AgentBrowser(app)
        val darkSurface = 0xFF151515.toInt()
        browser.setActiveChatSession("s1")
        browser.syncTheme(app, configWithNightMode(Configuration.UI_MODE_NIGHT_YES), darkTheme = true, surfaceArgb = darkSurface)

        val tab = browser.newTab(owner = "s1", url = "https://example.com/attached")
        val host = FrameLayout(app)
        browser.attach(tab, host)
        val attachedWeb = requireNotNull(tab.webView)
        assertEquals(Configuration.UI_MODE_NIGHT_YES, attachedWeb.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertEquals(darkSurface, webBackgroundColor(attachedWeb))

        browser.detach(tab, host)
        assertTrue(tab.hasWebView.value)
        assertEquals(Configuration.UI_MODE_NIGHT_YES, attachedWeb.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
    }

    @Test fun foregroundChatSessionSurvivesClosingBrowserPaneWhileCrossSessionIdleTabsDestroyAndColdReload() {
        val browser = AgentBrowser(app)
        val activity = Any()
        browser.onActivityStarted(activity)
        browser.setActiveChatSession("s1")
        browser.setForegroundSession("s1")

        val tabA = browser.newTab(owner = "s1", url = "https://example.com/a").apply {
            title.value = "Docs A"
            desktopMode.value = true
            previewBitmap.value = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        }
        val tabB = browser.newTab(owner = "s1", url = "https://example.com/b").apply {
            title.value = "Docs B"
        }

        browser.setForegroundSession(null)
        assertTrue(tabA.hasWebView.value)
        assertTrue(tabB.hasWebView.value)
        assertNotNull(tabA.webView)
        assertNotNull(tabB.webView)

        browser.setActiveChatSession("s2")
        assertFalse(tabA.hasWebView.value)
        assertFalse(tabB.hasWebView.value)
        assertNull(tabA.webView)
        assertNull(tabB.webView)
        assertNull(tabA.previewBitmap.value)
        assertEquals("https://example.com/a", tabA.url.value)
        assertEquals("Docs A", tabA.title.value)
        assertTrue(tabA.desktopMode.value)
        assertEquals(2, browser.tabs.count { it.owner == "s1" })

        val tabS2 = browser.newTab(owner = "s2", url = "https://example.com/s2")
        assertTrue(tabS2.hasWebView.value)

        browser.setActiveChatSession("s1")
        assertFalse(tabS2.hasWebView.value)
        assertNull(tabS2.webView)
        assertEquals("https://example.com/s2", tabS2.url.value)

        val reloaded = browser.ensureWebView(tabA, loadSavedUrl = true)
        assertTrue(tabA.hasWebView.value)
        assertSame(reloaded, tabA.webView)
        assertTrue(tabA.desktopMode.value)
        assertEquals("https://example.com/a", tabA.url.value)
    }

    @Test fun crossSessionAgentTabStaysLiveWhileOperatingAndDestroysImmediatelyOnceIdle() {
        val browser = AgentBrowser(app)
        val activity = Any()
        browser.onActivityStarted(activity)
        browser.setActiveChatSession("s1")

        val fgTab = browser.newTab(owner = "s1", url = "https://example.com/fg")
        browser.agentOperatingSessions["s2"] = true
        val agentTab = browser.newTab(owner = "s2", url = "https://example.com/agent").apply {
            title.value = "Agent Page"
            previewBitmap.value = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        }

        assertTrue(fgTab.hasWebView.value)
        assertTrue(agentTab.hasWebView.value)

        browser.onActivityStopped(activity)
        assertTrue(fgTab.hasWebView.value)
        assertTrue(agentTab.hasWebView.value)

        browser.agentInFlightCount["s2"] = 1
        browser.stopAgentOperating("s2")
        assertTrue(agentTab.hasWebView.value)

        browser.agentInFlightCount["s2"] = 0
        browser.stopAgentOperating("s2")
        assertFalse(agentTab.hasWebView.value)
        assertNull(agentTab.webView)
        assertNull(agentTab.previewBitmap.value)
        assertEquals("https://example.com/agent", agentTab.url.value)
        assertEquals("Agent Page", agentTab.title.value)
        assertTrue(fgTab.hasWebView.value)
    }

    @Test fun detachedCrossSessionTabReclaimsImmediatelyAfterHostDetach() {
        val browser = AgentBrowser(app)
        browser.setActiveChatSession("s1")
        val tab = browser.newTab(owner = "s1", url = "https://example.com/attached-cross")
        val host = FrameLayout(app)
        browser.attach(tab, host)

        browser.setActiveChatSession("s2")
        assertTrue(tab.hasWebView.value)

        browser.detach(tab, host)
        assertFalse(tab.hasWebView.value)
        assertNull(tab.webView)
        assertEquals("https://example.com/attached-cross", tab.url.value)
    }

    @Test fun interleavedFileChooserCallbacksDropStaleUrisWithoutLeakingToNewerRequest() {
        val browser = AgentBrowser(app)
        browser.setActiveChatSession("s1")
        browser.setForegroundSession("s1")

        val tabA = browser.newTab(owner = "s1", url = "https://example.com/a")
        val tabB = browser.newTab(owner = "s1", url = "https://example.com/b")
        val receivedA = mutableListOf<Array<Uri>?>()
        val receivedB = mutableListOf<Array<Uri>?>()
        val reqA = AgentBrowser.FileChooserRequest(listOf("image/*"), false, ValueCallback { receivedA.add(it) })
        val reqB = AgentBrowser.FileChooserRequest(listOf("application/pdf"), true, ValueCallback { receivedB.add(it) })
        assertNotEquals(reqA.id, reqB.id)

        assertTrue(browser.beginInFlightFileChooser("s1", tabA.id, reqA))
        assertTrue(browser.beginInFlightFileChooser("s1", tabB.id, reqB))
        assertEquals(1, receivedA.size)
        assertNull(receivedA.single())
        assertTrue(receivedB.isEmpty())

        val staleUri = Uri.parse("content://example/tab-a-secret.png")
        assertFalse(browser.completeInFlightFileChooser("s1", reqA.id, arrayOf(staleUri)))
        assertFalse(browser.completeInFlightFileChooser("s1", null, arrayOf(staleUri)))
        assertEquals(1, receivedA.size)
        assertTrue(receivedB.isEmpty())

        val validUri = Uri.parse("content://example/tab-b-doc.pdf")
        assertTrue(browser.completeInFlightFileChooser("s1", reqB.id, arrayOf(validUri)))
        assertEquals(1, receivedB.size)
        assertArrayEquals(arrayOf(validUri), receivedB.single())
    }

    @Test fun closingOrClearingTabFileChooserDropsLateUrisAndReclaimsCrossSessionTab() {
        val browser = AgentBrowser(app)
        browser.setActiveChatSession("s1")

        val tabA = browser.newTab(owner = "s1", url = "https://example.com/a")
        val tabB = browser.newTab(owner = "s1", url = "https://example.com/b")
        val receivedA = mutableListOf<Array<Uri>?>()
        val reqA = AgentBrowser.FileChooserRequest(listOf("*/*"), false, ValueCallback { receivedA.add(it) })
        assertTrue(browser.beginInFlightFileChooser("s1", tabA.id, reqA))

        browser.setActiveChatSession("s2")
        assertTrue(tabA.hasWebView.value)
        assertFalse(tabB.hasWebView.value)

        browser.close(tabA)
        assertEquals(1, receivedA.size)
        assertNull(receivedA.single())
        assertFalse(browser.completeInFlightFileChooser("s1", reqA.id, arrayOf(Uri.parse("content://example/closed.txt"))))
        assertEquals(1, receivedA.size)

        browser.setActiveChatSession("s1")
        val tabC = browser.newTab(owner = "s1", url = "https://example.com/c")
        val receivedC = mutableListOf<Array<Uri>?>()
        val reqC = AgentBrowser.FileChooserRequest(listOf("*/*"), false, ValueCallback { receivedC.add(it) })
        assertTrue(browser.beginInFlightFileChooser("s1", tabC.id, reqC))

        browser.setActiveChatSession("s2")
        assertTrue(tabC.hasWebView.value)

        browser.clearInFlightFileChooserForTab("s1", tabC.id)
        assertEquals(1, receivedC.size)
        assertNull(receivedC.single())
        assertFalse(tabC.hasWebView.value)
        assertNull(tabC.webView)
        assertFalse(browser.completeInFlightFileChooser("s1", reqC.id, arrayOf(Uri.parse("content://example/cleared.txt"))))
        assertEquals(1, receivedC.size)
    }

    @Test fun sameSingleLauncherQueuesSecondTabUntilStaleActivityResultDrainsWithoutCrossDelivery() {
        val browser = AgentBrowser(app)
        browser.setActiveChatSession("s1")
        val tabA = browser.newTab(owner = "s1", url = "https://example.com/a").apply { title.value = "Tab A" }
        val tabB = browser.newTab(owner = "s1", url = "https://example.com/b", selectActive = false).apply { title.value = "Tab B" }
        val registry = FakeFileChooserRegistry()

        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registry.owner,
                    LocalAgentBrowser provides browser,
                ) {
                    AttachedBrowserPane(sessionId = "s1", active = true, onBack = {})
                }
            }
        }
        rule.waitForIdle()

        val receivedA = mutableListOf<Array<Uri>?>()
        val receivedB = mutableListOf<Array<Uri>?>()
        val reqA = AgentBrowser.FileChooserRequest(listOf("image/*"), false, ValueCallback { receivedA.add(it) })
        val reqB = AgentBrowser.FileChooserRequest(listOf("application/pdf"), false, ValueCallback { receivedB.add(it) })

        rule.runOnIdle { tabA.fileChooser.value = reqA }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertEquals(ActivityResultContracts.OpenDocument::class.java, registry.launches[0].contractClass)
        assertEquals(listOf("image/*"), registry.launches[0].mimeTypes)
        assertNull(tabA.fileChooser.value)

        rule.runOnIdle { browser.close(tabA) }
        rule.waitForIdle()
        assertEquals(1, receivedA.size)
        assertNull(receivedA.single())

        rule.runOnIdle { tabB.fileChooser.value = reqB }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertTrue(receivedB.isEmpty())
        assertNull(tabB.fileChooser.value)

        val uriA = Uri.parse("content://example/tab-a-stale.png")
        rule.runOnIdle {
            registry.dispatchResult(registry.launches[0].requestCode, Activity.RESULT_OK, Intent().setData(uriA))
        }
        rule.waitForIdle()
        assertEquals(1, receivedA.size)
        assertNull(receivedA.single())
        assertTrue(receivedB.isEmpty())
        assertEquals(2, registry.launches.size)
        assertEquals(ActivityResultContracts.OpenDocument::class.java, registry.launches[1].contractClass)
        assertEquals(listOf("application/pdf"), registry.launches[1].mimeTypes)

        val uriB = Uri.parse("content://example/tab-b-fresh.pdf")
        rule.runOnIdle {
            registry.dispatchResult(registry.launches[1].requestCode, Activity.RESULT_OK, Intent().setData(uriB))
        }
        rule.waitForIdle()
        assertEquals(1, receivedB.size)
        assertArrayEquals(arrayOf(uriB), receivedB.single())
    }

    @Test fun sameMultiLauncherCancelsDisplacedQueuedWaiterAndDropsStaleResultBeforeLaunchingLatest() {
        val browser = AgentBrowser(app)
        browser.setActiveChatSession("s1")
        val tabA = browser.newTab(owner = "s1", url = "https://example.com/a").apply { title.value = "Tab A" }
        val tabB = browser.newTab(owner = "s1", url = "https://example.com/b", selectActive = false).apply { title.value = "Tab B" }
        val registry = FakeFileChooserRegistry()

        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registry.owner,
                    LocalAgentBrowser provides browser,
                ) {
                    AttachedBrowserPane(sessionId = "s1", active = true, onBack = {})
                }
            }
        }
        rule.waitForIdle()

        val receivedA = mutableListOf<Array<Uri>?>()
        val receivedB1 = mutableListOf<Array<Uri>?>()
        val receivedB2 = mutableListOf<Array<Uri>?>()
        val reqA = AgentBrowser.FileChooserRequest(listOf("image/*"), true, ValueCallback { receivedA.add(it) })
        val reqB1 = AgentBrowser.FileChooserRequest(listOf("text/plain"), true, ValueCallback { receivedB1.add(it) })
        val reqB2 = AgentBrowser.FileChooserRequest(listOf("application/json"), true, ValueCallback { receivedB2.add(it) })

        rule.runOnIdle { tabA.fileChooser.value = reqA }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertEquals(ActivityResultContracts.OpenMultipleDocuments::class.java, registry.launches[0].contractClass)

        rule.runOnIdle { browser.clearInFlightFileChooserForTab("s1", tabA.id) }
        rule.waitForIdle()
        assertEquals(1, receivedA.size)
        assertNull(receivedA.single())

        rule.onNodeWithText("Tab B").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        rule.waitForIdle()

        rule.runOnIdle { tabB.fileChooser.value = reqB1 }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertTrue(receivedB1.isEmpty())

        rule.runOnIdle { tabB.fileChooser.value = reqB2 }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertEquals(1, receivedB1.size)
        assertNull(receivedB1.single())
        assertTrue(receivedB2.isEmpty())

        val staleMulti = Intent().apply {
            clipData = ClipData.newRawUri("stale", Uri.parse("content://example/a1.png")).apply {
                addItem(ClipData.Item(Uri.parse("content://example/a2.png")))
            }
        }
        rule.runOnIdle {
            registry.dispatchResult(registry.launches[0].requestCode, Activity.RESULT_OK, staleMulti)
        }
        rule.waitForIdle()
        assertEquals(1, receivedA.size)
        assertTrue(receivedB2.isEmpty())
        assertEquals(2, registry.launches.size)
        assertEquals(listOf("application/json"), registry.launches[1].mimeTypes)

        val uriB1 = Uri.parse("content://example/b1.json")
        val uriB2 = Uri.parse("content://example/b2.json")
        val freshMulti = Intent().apply {
            clipData = ClipData.newRawUri("fresh", uriB1).apply {
                addItem(ClipData.Item(uriB2))
            }
        }
        rule.runOnIdle {
            registry.dispatchResult(registry.launches[1].requestCode, Activity.RESULT_OK, freshMulti)
        }
        rule.waitForIdle()
        assertEquals(1, receivedB2.size)
        assertArrayEquals(arrayOf(uriB1, uriB2), receivedB2.single())
    }

    @Test fun queuedChooserCancelsWhenTabClosesAndSessionSwitchKeepsLauncherLockedUntilStaleResultReturns() {
        val browser = AgentBrowser(app)
        browser.setActiveChatSession("s1")
        val tabA = browser.newTab(owner = "s1", url = "https://example.com/a").apply { title.value = "Tab A" }
        val tabB = browser.newTab(owner = "s1", url = "https://example.com/b", selectActive = false).apply { title.value = "Tab B" }
        val tabS2 = browser.newTab(owner = "s2", url = "https://example.com/s2").apply { title.value = "Tab S2" }
        val registry = FakeFileChooserRegistry()
        var currentSession by mutableStateOf("s1")

        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registry.owner,
                    LocalAgentBrowser provides browser,
                ) {
                    AttachedBrowserPane(sessionId = currentSession, active = true, onBack = {})
                }
            }
        }
        rule.waitForIdle()

        val receivedA = mutableListOf<Array<Uri>?>()
        val receivedB = mutableListOf<Array<Uri>?>()
        val reqA = AgentBrowser.FileChooserRequest(listOf("image/*"), false, ValueCallback { receivedA.add(it) })
        val reqB = AgentBrowser.FileChooserRequest(listOf("image/*"), false, ValueCallback { receivedB.add(it) })

        rule.runOnIdle { tabA.fileChooser.value = reqA }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)

        rule.runOnIdle { browser.close(tabA) }
        rule.waitForIdle()
        rule.runOnIdle { tabB.fileChooser.value = reqB }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertTrue(receivedB.isEmpty())

        rule.runOnIdle { browser.close(tabB) }
        rule.waitForIdle()
        assertEquals(1, receivedB.size)
        assertNull(receivedB.single())

        rule.runOnIdle {
            registry.dispatchResult(registry.launches[0].requestCode, Activity.RESULT_OK, Intent().setData(Uri.parse("content://example/stale-1.png")))
        }
        rule.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertEquals(1, receivedB.size)

        lateinit var tabS1Again: AgentBrowser.Tab
        rule.runOnIdle {
            tabS1Again = browser.newTab(owner = "s1", url = "https://example.com/s1-again")
        }
        rule.waitForIdle()
        val receivedS1 = mutableListOf<Array<Uri>?>()
        val receivedS2 = mutableListOf<Array<Uri>?>()
        val reqS1 = AgentBrowser.FileChooserRequest(listOf("image/*"), false, ValueCallback { receivedS1.add(it) })
        val reqS2 = AgentBrowser.FileChooserRequest(listOf("text/csv"), false, ValueCallback { receivedS2.add(it) })

        rule.runOnIdle { tabS1Again.fileChooser.value = reqS1 }
        rule.waitForIdle()
        assertEquals(2, registry.launches.size)

        rule.runOnIdle {
            browser.setActiveChatSession("s2")
            currentSession = "s2"
        }
        rule.waitForIdle()
        assertEquals(1, receivedS1.size)
        assertNull(receivedS1.single())

        rule.runOnIdle { tabS2.fileChooser.value = reqS2 }
        rule.waitForIdle()
        assertEquals(2, registry.launches.size)
        assertTrue(receivedS2.isEmpty())

        rule.runOnIdle {
            registry.dispatchResult(registry.launches[1].requestCode, Activity.RESULT_OK, Intent().setData(Uri.parse("content://example/stale-s1.png")))
        }
        rule.waitForIdle()
        assertTrue(receivedS2.isEmpty())
        assertEquals(3, registry.launches.size)
        assertEquals(listOf("text/csv"), registry.launches[2].mimeTypes)

        val uriS2 = Uri.parse("content://example/s2.csv")
        rule.runOnIdle {
            registry.dispatchResult(registry.launches[2].requestCode, Activity.RESULT_OK, Intent().setData(uriS2))
        }
        rule.waitForIdle()
        assertEquals(1, receivedS2.size)
        assertArrayEquals(arrayOf(uriS2), receivedS2.single())

        val receivedFailed = mutableListOf<Array<Uri>?>()
        val receivedRecovered = mutableListOf<Array<Uri>?>()
        registry.failNextLaunch = true
        rule.runOnIdle {
            tabS2.fileChooser.value = AgentBrowser.FileChooserRequest(listOf("*/*"), false, ValueCallback { receivedFailed.add(it) })
        }
        rule.waitForIdle()
        assertEquals(4, registry.launches.size)
        assertEquals(1, receivedFailed.size)
        assertNull(receivedFailed.single())

        rule.runOnIdle {
            tabS2.fileChooser.value = AgentBrowser.FileChooserRequest(listOf("text/plain"), false, ValueCallback { receivedRecovered.add(it) })
        }
        rule.waitForIdle()
        assertEquals(5, registry.launches.size)
        val uriRecovered = Uri.parse("content://example/recovered.txt")
        rule.runOnIdle {
            registry.dispatchResult(registry.launches[4].requestCode, Activity.RESULT_OK, Intent().setData(uriRecovered))
        }
        rule.waitForIdle()
        assertEquals(1, receivedRecovered.size)
        assertArrayEquals(arrayOf(uriRecovered), receivedRecovered.single())
    }

    @Test fun crossSessionDiscardSavesAndRestoresWebViewHistoryWhileDestroyingWebView() {
        val created = mutableListOf<StatefulTestWebView>()
        val browser = AgentBrowser(app) { ctx -> StatefulTestWebView(ctx).also(created::add) }
        browser.setActiveChatSession("s1")

        val tab = browser.newTab(owner = "s1", url = "https://example.com/step1")
        val firstWeb = tab.webView as StatefulTestWebView
        firstWeb.setHistory(
            entries = listOf(
                "https://example.com/step1" to "Step 1",
                "https://example.com/step2" to "Step 2",
                "https://example.com/step3" to "Step 3",
            ),
            index = 1,
        )
        tab.url.value = "https://example.com/step2"
        tab.title.value = "Step 2"
        tab.previewBitmap.value = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

        browser.setActiveChatSession("s2")
        assertTrue(firstWeb.destroyed)
        assertTrue(firstWeb.savedBeforeDestroy)
        assertFalse(tab.hasWebView.value)
        assertNull(tab.webView)
        assertNull(tab.previewBitmap.value)
        assertNotNull(tab.savedWebState)

        browser.setActiveChatSession("s1")
        val restoredWeb = browser.ensureWebView(tab, loadSavedUrl = true) as StatefulTestWebView
        assertEquals(2, created.size)
        assertNotSame(firstWeb, restoredWeb)
        assertNull(tab.savedWebState)
        assertEquals(1, restoredWeb.restoreAttempts)
        assertTrue(restoredWeb.loadedUrls.isEmpty())
        assertTrue(tab.canGoBack.value)
        assertTrue(tab.canGoForward.value)
        assertEquals("https://example.com/step2", tab.url.value)
        assertEquals("Step 2", tab.title.value)

        browser.setActiveChatSession("s2")
        assertNotNull(tab.savedWebState)

        browser.setActiveChatSession("s1")
        browser.navigate(tab, "https://example.com/unrelated")
        val navigatedWeb = tab.webView as StatefulTestWebView
        assertEquals(3, created.size)
        assertNull(tab.savedWebState)
        assertEquals(0, navigatedWeb.restoreAttempts)
        assertEquals(listOf("https://example.com/unrelated"), navigatedWeb.loadedUrls)

        browser.setActiveChatSession("s2")
        assertNotNull(tab.savedWebState)
        browser.close(tab)
        assertNull(tab.savedWebState)
    }

    @Test fun coldReloadFallsBackToLoadUrlWhenRestoreStateReturnsNull() {
        var failRestore = false
        val browser = AgentBrowser(app) { ctx -> StatefulTestWebView(ctx, failRestore = failRestore) }
        browser.setActiveChatSession("s1")

        val tab = browser.newTab(owner = "s1", url = "https://example.com/fallback")
        val firstWeb = tab.webView as StatefulTestWebView
        firstWeb.setHistory(listOf("https://example.com/fallback" to "Fallback"), index = 0)
        browser.setActiveChatSession("s2")
        assertNotNull(tab.savedWebState)

        failRestore = true
        browser.setActiveChatSession("s1")
        val reloaded = browser.ensureWebView(tab, loadSavedUrl = true) as StatefulTestWebView
        assertNull(tab.savedWebState)
        assertEquals(1, reloaded.restoreAttempts)
        assertEquals(listOf("https://example.com/fallback"), reloaded.loadedUrls)
        assertTrue(tab.loading.value)

        val defaultBrowser = AgentBrowser(app)
        defaultBrowser.setActiveChatSession("s1")
        val roboTab = defaultBrowser.newTab(owner = "s1", url = "https://example.com/robo")
        defaultBrowser.setActiveChatSession("s2")
        assertFalse(roboTab.hasWebView.value)
        assertNull(roboTab.webView)
        roboTab.savedWebState = Bundle().apply { putString("probe", "1") }

        defaultBrowser.setActiveChatSession("s1")
        val roboReloaded = defaultBrowser.ensureWebView(roboTab, loadSavedUrl = true)
        assertNull(roboTab.savedWebState)
        assertTrue(roboTab.hasWebView.value)
        assertEquals("https://example.com/robo", Shadows.shadowOf(roboReloaded).lastLoadedUrl)
    }

    @Test fun restoreStateWithDeferredWebViewUrlPreservesHistoryWithoutLoadUrlFallback() {
        var deferLiveState = false
        val browser = AgentBrowser(app) { ctx ->
            StatefulTestWebView(ctx, deferLiveStateAfterRestore = deferLiveState)
        }
        browser.setActiveChatSession("s1")

        val tab = browser.newTab(owner = "s1", url = "https://example.com/step1")
        val firstWeb = tab.webView as StatefulTestWebView
        firstWeb.setHistory(
            entries = listOf(
                "https://example.com/step1" to "Step 1",
                "https://example.com/step2" to "Step 2",
                "https://example.com/step3" to "Step 3",
            ),
            index = 1,
        )
        tab.url.value = "https://example.com/step1"
        tab.title.value = "Step 1"

        browser.setActiveChatSession("s2")
        assertNotNull(tab.savedWebState)

        deferLiveState = true
        browser.setActiveChatSession("s1")
        val restoredWeb = browser.ensureWebView(tab, loadSavedUrl = true) as StatefulTestWebView
        assertNull(tab.savedWebState)
        assertEquals(1, restoredWeb.restoreAttempts)
        assertNull(restoredWeb.url)
        assertNull(restoredWeb.title)
        assertFalse(restoredWeb.canGoBack())
        assertFalse(restoredWeb.canGoForward())
        assertTrue(restoredWeb.loadedUrls.isEmpty())
        assertEquals("https://example.com/step2", tab.url.value)
        assertEquals("Step 2", tab.title.value)
        assertTrue(tab.canGoBack.value)
        assertTrue(tab.canGoForward.value)
    }

    private data class CapturedChooserLaunch(
        val requestCode: Int,
        val contractClass: Class<*>,
        val mimeTypes: List<String>,
    )

    private class FakeFileChooserRegistry : ActivityResultRegistry() {
        val launches = mutableListOf<CapturedChooserLaunch>()
        var failNextLaunch = false
        val owner: ActivityResultRegistryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = this@FakeFileChooserRegistry
        }

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            val mimeTypes = (input as? Array<*>)?.mapNotNull { it as? String }.orEmpty()
            launches.add(CapturedChooserLaunch(requestCode, contract::class.java, mimeTypes))
            if (failNextLaunch) {
                failNextLaunch = false
                throw ActivityNotFoundException("test chooser launch failure")
            }
        }
    }

    private class TestHistoryItem(
        private val itemUrl: String,
        private val itemTitle: String,
    ) : WebHistoryItem() {
        override fun getUrl(): String = itemUrl
        override fun getOriginalUrl(): String = itemUrl
        override fun getTitle(): String = itemTitle
        override fun getFavicon(): Bitmap? = null
        override fun clone(): WebHistoryItem = TestHistoryItem(itemUrl, itemTitle)
    }

    private class TestBackForwardList(
        private val items: List<TestHistoryItem>,
        private val index: Int,
    ) : WebBackForwardList() {
        override fun getCurrentItem(): WebHistoryItem? = items.getOrNull(index)
        override fun getCurrentIndex(): Int = index
        override fun getItemAtIndex(index: Int): WebHistoryItem = items[index]
        override fun getSize(): Int = items.size
        override fun clone(): WebBackForwardList = TestBackForwardList(items, index)
    }

    private class StatefulTestWebView(
        context: Context,
        private val failRestore: Boolean = false,
        private val deferLiveStateAfterRestore: Boolean = false,
    ) : WebView(context) {
        private var history: MutableList<Pair<String, String>>? = null
        private var currentIndex = -1
        private var deferredLiveState = false
        var destroyed = false
        var savedBeforeDestroy = false
        var restoreAttempts = 0
        val loadedUrls = mutableListOf<String>()

        private fun historyEntries(): MutableList<Pair<String, String>> =
            history ?: mutableListOf<Pair<String, String>>().also { history = it }

        fun setHistory(entries: List<Pair<String, String>>, index: Int) {
            val list = historyEntries()
            list.clear()
            list.addAll(entries)
            currentIndex = index
            deferredLiveState = false
        }

        private fun snapshotList(): WebBackForwardList? {
            val list = history ?: return null
            if (list.isEmpty() || currentIndex !in list.indices) return null
            return TestBackForwardList(list.map { (u, t) -> TestHistoryItem(u, t) }, currentIndex)
        }

        override fun getUrl(): String? = if (deferredLiveState) null else history?.getOrNull(currentIndex)?.first

        override fun getTitle(): String? = if (deferredLiveState) null else history?.getOrNull(currentIndex)?.second

        override fun canGoBack(): Boolean = !deferredLiveState && currentIndex > 0

        override fun canGoForward(): Boolean {
            if (deferredLiveState) return false
            val list = history ?: return false
            return currentIndex in 0 until list.lastIndex
        }

        override fun loadUrl(url: String) {
            loadedUrls.add(url)
            val list = historyEntries()
            list.clear()
            list.add(url to "")
            currentIndex = 0
            deferredLiveState = false
            super.loadUrl(url)
        }

        override fun saveState(outState: Bundle): WebBackForwardList? {
            savedBeforeDestroy = !destroyed
            val list = history ?: return null
            val snapshot = snapshotList() ?: return null
            outState.putStringArrayList("urls", ArrayList(list.map { it.first }))
            outState.putStringArrayList("titles", ArrayList(list.map { it.second }))
            outState.putInt("index", currentIndex)
            return snapshot
        }

        override fun restoreState(inState: Bundle): WebBackForwardList? {
            restoreAttempts++
            if (failRestore) return null
            val urls = inState.getStringArrayList("urls") ?: return null
            val titles = inState.getStringArrayList("titles") ?: return null
            val idx = inState.getInt("index", -1)
            if (urls.size != titles.size || idx !in urls.indices) return null
            val list = historyEntries()
            list.clear()
            urls.indices.forEach { i -> list.add(urls[i] to titles[i]) }
            currentIndex = idx
            deferredLiveState = deferLiveStateAfterRestore
            return snapshotList()
        }

        override fun destroy() {
            destroyed = true
            super.destroy()
        }
    }
}
