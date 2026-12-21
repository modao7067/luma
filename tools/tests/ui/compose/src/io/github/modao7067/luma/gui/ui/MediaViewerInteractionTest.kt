package io.github.modao7067.luma.gui.ui

import android.app.Application
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.agent.CodexProjection
import io.github.modao7067.luma.gui.agent.obj
import io.github.modao7067.luma.gui.session.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h852dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@OptIn(ExperimentalTestApi::class)
class MediaViewerInteractionTest {
    private val motion = object : MotionDurationScale { override var scaleFactor by mutableFloatStateOf(1f) }
    @get:Rule val rule = createComposeRule(effectContext = motion)
    private var owner by mutableStateOf("A")
    private var draft by mutableStateOf("保留草稿")
    private val calls = mutableListOf<MediaResource>()
    private lateinit var back: OnBackPressedDispatcher
    private var scrollPosition = 0
    private val image = MediaResource("image.png", "长文件名-00000000-0000-4000-8000-000000000001.png", "image/png")
    private fun fixture(frame: Boolean = true) {
        rule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            MaterialTheme {
                val bitmap = remember { mediaFixtureBitmap() }
                CompositionLocalProvider(LocalMediaFixtureFrame provides if (frame) MediaFrame(bitmap) else null,
                    LocalMediaFrameLoader provides if (frame) null else { resource, _, _ -> calls += resource; throw java.io.IOException("文件暂不可读") }) {
                    MediaViewerHost(owner, previewActions, MediaContext(owner, "/workspace/$owner")) {
                        val scroll = rememberScrollState()
                        SideEffect { scrollPosition = scroll.value }
                        Column(Modifier.fillMaxSize().verticalScroll(scroll).testTag("source-page")) {
                            TextField(draft, { draft = it }, Modifier.testTag("draft"))
                            ImageThumbnail(image.source, image.name)
                            UserMessageBubble(ConversationItem("user", "user", "图片下方的文字", media = listOf(image)), previewActions)
                            CompositionLocalProvider(LocalMediaContext provides MediaContext(owner, "/workspace/child")) {
                                NativeMarkdown("![子代理图片](child.png)")
                            }
                            repeat(20) { Text("原来的阅读位置 $it", Modifier.padding(8.dp)) }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }
    @Test fun pendingImageOpensFullScreenAndBothBackPathsPreserveDraftAndSource() {
        fixture()
        rule.onAllNodesWithTag("media-card:image.png")[0].performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.onNodeWithTag("media-viewer").assertIsDisplayed()
        val bounds = rule.onNodeWithTag("media-viewer").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.width > 380f)
        rule.onNodeWithContentDescription("返回来源").performClick()
        rule.onNodeWithTag("media-viewer").assertDoesNotExist()
        rule.onNodeWithTag("draft").assertTextContains("保留草稿")
        rule.onAllNodesWithTag("media-card:image.png")[1].performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.runOnIdle { back.onBackPressed() }
        rule.waitForIdle()
        rule.onNodeWithTag("media-viewer").assertDoesNotExist()
        rule.runOnIdle { assertEquals("保留草稿", draft); assertEquals(0, scrollPosition) }
    }
    @Test fun doubleTapZoomAndDragResetToFitWithoutEscapingBounds() {
        fixture()
        rule.onAllNodesWithTag("media-card:image.png")[0].performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.onNodeWithTag("media-zoom").performTouchInput { doubleClick(center) }
        rule.onNodeWithTag("media-zoom").assertContentDescriptionContains("缩放 250%", substring = true)
        rule.onNodeWithTag("media-zoom").performTouchInput { swipe(center, center + Offset(1000f, 1000f)) }
        rule.onNodeWithTag("media-zoom").performTouchInput { doubleClick(center) }
        rule.onNodeWithTag("media-zoom").assertContentDescriptionContains("缩放 100%", substring = true)
        assertEquals(Offset.Zero, clampMediaOffset(Offset(500f, -500f), 1f, Size(393f, 786f), IntSize(393, 800)))
        assertEquals(Offset(196.5f, -386f), clampMediaOffset(Offset(5000f, -5000f), 2f, Size(393f, 786f), IntSize(393, 800)))
    }
    @Test fun closingDuringEntryAndZeroMotionBothEndAtTheSource() {
        fixture()
        rule.mainClock.autoAdvance = false
        rule.onAllNodesWithTag("media-card:image.png")[0].performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.mainClock.advanceTimeByFrame(); rule.waitForIdle()
        rule.mainClock.advanceTimeBy(80); rule.waitForIdle()
        rule.onNodeWithTag("media-host:A").assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "正在查看媒体"))
        rule.runOnIdle { back.onBackPressed() }
        rule.mainClock.advanceTimeByFrame(); rule.waitForIdle()
        rule.mainClock.advanceTimeBy(32); rule.waitForIdle()
        rule.onNodeWithTag("media-host:A").assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "来源页面"))
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        rule.onNodeWithTag("media-overlay").assertDoesNotExist()
        rule.runOnIdle { motion.scaleFactor = 0f }
        rule.onAllNodesWithTag("media-card:image.png")[0].performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.mainClock.advanceTimeByFrame(); rule.waitForIdle(); rule.mainClock.advanceTimeByFrame(); rule.waitForIdle()
        rule.onNodeWithTag("media-viewer").assertIsDisplayed()
        rule.runOnIdle { back.onBackPressed() }
        rule.mainClock.advanceTimeByFrame(); rule.waitForIdle(); rule.mainClock.advanceTimeByFrame(); rule.waitForIdle()
        rule.onNodeWithTag("media-overlay").assertDoesNotExist()
    }
    @Test fun switchingSessionDropsOnlyTheViewerAndNeverReassignsItsResource() {
        fixture(frame = false)
        rule.onAllNodesWithTag("media-card:image.png")[0].performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.onNodeWithText("重试").performClick()
        rule.runOnIdle { assertTrue(calls.all { it.sessionId == "A" }); owner = "B" }
        rule.waitForIdle()
        rule.onNodeWithTag("media-viewer").assertDoesNotExist()
        rule.onNodeWithTag("draft").assertTextContains("保留草稿")
    }
    @Test fun imagesAreOutsideTheUserBubbleAndImageOnlyMessagesHaveNoEmptyBubble() {
        rule.setContent { MaterialTheme {
            val bitmap = remember { mediaFixtureBitmap() }
            CompositionLocalProvider(LocalMediaFixtureFrame provides MediaFrame(bitmap)) {
                MediaViewerHost("A", previewActions, MediaContext("A", "/workspace")) {
                    Column {
                        UserMessageBubble(ConversationItem("both", "user", "下方文字", media = listOf(image)), previewActions)
                        UserMessageBubble(ConversationItem("image-only", "user", media = listOf(image.copy(source = "only.png"))), previewActions)
                    }
                }
            }
        } }
        val imageBounds = rule.onNodeWithTag("media-card:image.png").fetchSemanticsNode().boundsInRoot
        val bubbleBounds = rule.onNodeWithTag("user-bubble:both").fetchSemanticsNode().boundsInRoot
        assertTrue(imageBounds.bottom <= bubbleBounds.top)
        rule.onNodeWithTag("user-bubble:image-only").assertDoesNotExist()
    }
    @Test
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun diagnoseLegacyShapeHitTesting() {
        val clicks = IntArray(3)
        val shapes = listOf<androidx.compose.ui.graphics.Shape>(
            androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
            androidx.compose.foundation.shape.GenericShape { size, _ -> addRect(androidx.compose.ui.geometry.Rect(Offset.Zero, size)) },
            LumaCardShape(18.dp),
        )
        rule.setContent { MaterialTheme { Column {
            shapes.forEachIndexed { index, shape ->
                Surface(onClick = { clicks[index]++ }, shape = shape, modifier = Modifier.size(84.dp).testTag("shape-$index")) { Text("$index") }
            }
        } } }
        for (index in 0..2) rule.onNodeWithTag("shape-$index").performTouchInput { click(center) }
        rule.runOnIdle { println("LEGACY touch counts rounded/generic-rect/miuix = ${clicks.toList()}"); assertEquals(1, clicks[0]) }
    }
    @Test fun headingWithResourceLinkStacksCardBelowHeadingWithoutOverlap() {
        val uri = "file:///workspace/project/tools/sample-tool"
        rule.setContent {
            MaterialTheme {
                MediaViewerHost("A", previewActions, MediaContext("A", "/workspace/project")) {
                    NativeMarkdown("#### 3. 更新 [sample-tool]($uri) 参数说明")
                }
            }
        }
        rule.waitForIdle()
        val headingBounds = rule.onNodeWithText("3. 更新 ", substring = true).fetchSemanticsNode().boundsInRoot
        val cardBounds = rule.onNodeWithTag("media-card:$uri").fetchSemanticsNode().boundsInRoot
        assertTrue("Expected card (${cardBounds.top}) below heading (${headingBounds.bottom})", cardBounds.top >= headingBounds.bottom)
    }
    @Test fun decodeBoundsAndPageFitAreBoundedForHugePortraitAndLandscape() {
        assertEquals(IntSize(1024, 2048), boundedMediaSize(12000, 24000, 2048))
        assertEquals(IntSize(2048, 1024), boundedMediaSize(24000, 12000, 2048))
        assertEquals(Size(350f, 700f), fittedMediaSize(IntSize(600, 1200), IntSize(393, 700)))
        assertEquals("23.8 MB", formatMediaSize(24_956_928))
        val tall = decodedMediaSize(1080, 10000, 2048)
        assertTrue(tall.width >= 950)
        assertTrue(tall.width.toLong() * tall.height <= 8_388_608L)
        assertTrue(decodedMediaSize(100000, 100, 2048).width <= 16384)
    }
    @Test fun attachedBrowserSlideAndPredictiveBackAndPureFloatingPreview() {
        var browserOpen by mutableStateOf(false)
        val summary = SessionSummary("s1", "Browser Session", "noroot", "/workspace", cli = "Codex")
        val sessionView = SessionView(summary = summary, connected = true)
        val actions = object : CockpitActions by previewActions {
            override fun openBrowser() { browserOpen = true }
            override fun closeBrowser() { browserOpen = false }
        }
        rule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            val previewBmp = remember { android.graphics.Bitmap.createBitmap(360, 670, android.graphics.Bitmap.Config.ARGB_8888) }
            CompositionLocalProvider(LocalBrowserPreviewFixture provides previewBmp) {
                MaterialTheme {
                    CockpitScreen(
                        state = CockpitState(
                            sessions = listOf(summary),
                            selected = sessionView,
                            browserOpen = browserOpen,
                        ),
                        actions = actions,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("browser-floating-preview").assertIsDisplayed()
        rule.onNodeWithTag("browser-floating-preview-image", useUnmergedTree = true).assertExists()
        assertEquals(
            0,
            rule.onAllNodes(hasAnyAncestor(hasTestTag("browser-floating-preview")), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .count { it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Text) },
        )

        rule.onNodeWithTag("browser-floating-preview").performClick()
        rule.waitForIdle()
        assertTrue(browserOpen)
        rule.onNodeWithTag("attached-browser-pane").assertIsDisplayed()
        rule.onNodeWithTag("browser-back-button").assertIsDisplayed()
        rule.onNodeWithTag("browser-address-field").assertIsDisplayed()
        rule.onNodeWithText("前往").assertDoesNotExist()
        rule.onNodeWithTag("browser-tab-bar").assertDoesNotExist()

        rule.onNodeWithTag("browser-more-button").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("新建标签页").assertIsDisplayed()
        rule.onNodeWithText("后退").assertIsDisplayed()
        rule.onNodeWithText("前进").assertIsDisplayed()
        rule.onNodeWithText("刷新").assertIsDisplayed()
        rule.onNodeWithText("桌面版网站").assertIsDisplayed()
        rule.onNodeWithText("复制链接").assertDoesNotExist()
        rule.onNodeWithText("在系统浏览器打开").assertDoesNotExist()
        rule.onNodeWithText("关闭当前标签页").assertDoesNotExist()

        rule.onNodeWithTag("attached-browser-pane").performTouchInput { click(Offset(16f, height - 16f)) }
        rule.waitForIdle()
        rule.runOnIdle { back.onBackPressed() }
        rule.waitForIdle()
        assertFalse(browserOpen)
        rule.onNodeWithTag("browser-floating-preview").assertIsDisplayed()
    }

    @Test fun inspectionPreviewExpiresAtTurnEndWithoutHidingUserOrGeneratedImages() {
        val path = "scratch/preview.jpg"
        val inspect = CodexProjection.item(obj("id" to "read", "type" to "imageView", "path" to path))
        val generated = CodexProjection.item(obj("id" to "generate", "type" to "imageGeneration", "savedPath" to "output.png"))
        val bitmap = mediaFixtureBitmap()
        var active by mutableStateOf(true)
        val checks = mutableListOf<String>()
        val actions = object : CockpitActions by previewActions {
            override suspend fun inspectMedia(resource: MediaResource): MediaResource {
                checks += resource.source
                throw java.io.FileNotFoundException()
            }
        }
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalMediaActions provides actions,
                    LocalInspectionTurnActive provides active,
                    LocalMediaFrameLoader provides { resource, _, _ ->
                        calls += resource
                        MediaFrame(bitmap)
                    },
                ) {
                    Column {
                        ProcessGroup(listOf(inspect, generated))
                        UserMessageBubble(ConversationItem("user", "user", images = listOf(path)), previewActions)
                    }
                }
            }
        }
        rule.waitForIdle()
        assertEquals(path, inspect.detail)
        rule.onAllNodesWithTag("media-card:$path").assertCountEquals(2)
        rule.runOnIdle { active = false }
        rule.waitForIdle()
        assertEquals(listOf(path), checks)
        rule.onAllNodesWithTag("media-card:$path").assertCountEquals(1)
        rule.onNodeWithTag("media-card:$path:retry").assertDoesNotExist()
        rule.onNodeWithTag("media-card:output.png").assertExists()
        assertEquals(3, calls.size)
    }

    @Test fun missingInspectionCollapsesButOtherFailuresAndDeliveriesStillOfferRetry() {
        fun view(path: String) = CodexProjection.item(obj("id" to path, "type" to "imageView", "path" to path))
        val output = CodexProjection.item(obj("id" to "out", "type" to "imageGeneration", "savedPath" to "out.jpg"))
        val entries = listOf(view("gone.jpg"), view("denied.jpg"), view("out.jpg"), output)
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMediaFrameLoader provides { resource, _, _ ->
                    calls += resource
                    if (resource.source == "denied.jpg") throw java.io.IOException("Permission denied")
                    throw java.io.FileNotFoundException("Missing")
                }) { ProcessGroup(entries) }
            }
        }
        rule.waitForIdle()
        assertEquals(3, calls.size)
        rule.onNodeWithTag("media-card:gone.jpg").assertDoesNotExist()
        rule.onNodeWithTag("media-card:gone.jpg:retry").assertDoesNotExist()
        rule.onNodeWithTag("media-card:denied.jpg:retry").assertExists()
        rule.onNodeWithTag("media-card:out.jpg:retry").assertExists()
    }

    @Test fun scrollingPastMissingInspectionDoesNotProbeAgainButNewStepCanReusePath() {
        val path = "scratch/reused.jpg"
        var id by mutableStateOf("old")
        val bitmap = mediaFixtureBitmap()
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMediaFrameLoader provides { resource, _, _ ->
                    calls += resource
                    if (resource.inspectionId == "old") throw java.io.FileNotFoundException()
                    MediaFrame(bitmap)
                }) {
                    MediaViewerHost("session", previewActions, MediaContext("session", "/work")) {
                        LazyColumn(Modifier.height(240.dp).testTag("history")) {
                            item {
                                val item = CodexProjection.item(obj("id" to id, "type" to "imageView", "path" to path))
                                ProcessGroup(listOf(item))
                            }
                            items(20) { Text("Row $it", Modifier.height(80.dp)) }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        assertEquals(listOf("old"), calls.map { it.inspectionId })
        val list = rule.onNodeWithTag("history")
        list.performScrollToIndex(18)
        list.performScrollToIndex(0)
        rule.waitForIdle()
        rule.onNodeWithTag("media-card:$path").assertDoesNotExist()
        assertEquals(1, calls.size)
        rule.runOnIdle { id = "new" }
        rule.waitForIdle()
        rule.onNodeWithTag("media-card:$path").assertExists()
        assertEquals(listOf("old", "new"), calls.map { it.inspectionId })
    }

    @Test fun gridBoundsColdLoadsAndLetsEveryImageFinish() {
        val images = List(15) { "frame-$it.jpg" }
        val bitmap = mediaFixtureBitmap()
        var active = 0
        var peak = 0
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMediaFrameLoader provides { resource, _, _ ->
                    active++
                    peak = maxOf(peak, active)
                    try {
                        kotlinx.coroutines.delay(32)
                        calls += resource
                        MediaFrame(bitmap)
                    } finally {
                        active--
                    }
                }) {
                    UserMessageBubble(ConversationItem("grid", "user", images = images), previewActions)
                }
            }
        }
        rule.mainClock.advanceTimeUntil(2_000) { calls.size == images.size && active == 0 }
        rule.waitForIdle()
        assertEquals(3, peak)
        assertEquals(images.toSet(), calls.map { it.source }.toSet())
        assertEquals(0, active)
    }

    @Test fun scrollingBackToImageReusesTheSameThumbnail() {
        val file = java.io.File(RuntimeEnvironment.getApplication().cacheDir, "scroll.svg")
        file.writeText("""<svg xmlns="http://www.w3.org/2000/svg" width="48" height="48"><rect width="48" height="48" fill="red"/></svg>""")
        val resource = MediaResource("scroll.svg", mimeType = "image/svg+xml")
        val actions = object : CockpitActions by previewActions {
            override suspend fun resolveMedia(resource: MediaResource): ResolvedMedia {
                calls += resource
                return ResolvedMedia(android.net.Uri.fromFile(file).toString(), resource.mimeType, sizeBytes = file.length())
            }
        }
        val key = MediaFrameKey("${actions.environment}:A", "A", "/workspace", resource.source, 256, 0)
        MediaFrameCache.clear()
        try {
            rule.setContent {
                MaterialTheme {
                    MediaViewerHost("A", actions, MediaContext("A", "/workspace")) {
                        LazyColumn(Modifier.height(240.dp).testTag("conversation")) {
                            item { MessageMedia(listOf(resource), user = true) }
                            items(20) { Text("Row $it", Modifier.height(80.dp)) }
                        }
                    }
                }
            }
            rule.waitUntil(5_000) { MediaFrameCache.preview(key) != null }
            val first = requireNotNull(MediaFrameCache.preview(key))
            val card = rule.onNodeWithTag("media-card:scroll.svg")
            card.assertIsDisplayed()
            val list = rule.onNodeWithTag("conversation")
            list.performScrollToIndex(18)
            card.assertDoesNotExist()
            val before = calls.size
            assertTrue(file.setLastModified(file.lastModified() + 2_000))
            list.performScrollToIndex(0)
            card.assertIsDisplayed()
            rule.runOnIdle {
                assertTrue(calls.size > before)
                assertSame(first, MediaFrameCache.preview(key))
            }
        } finally {
            MediaFrameCache.clear()
        }
    }

    @Test fun failedMessageImagesCollapseCleanlyWhileComposerThumbnailAndPlaceholderStayIntact() {
        val good = MediaResource("good.png", "good.png", "image/png")
        val bad = MediaResource("bad.png", "bad.png", "image/png")
        val codexOpaque = MediaResource("codex-file:file-1", "opaque.png", "image/png")
        val bitmap = mediaFixtureBitmap()
        MediaFrameCache.clear()
        val cacheKey = MediaFrameKey(
            owner = "${previewActions.environment}:A",
            sessionId = "A",
            cwd = "/workspace/A",
            source = good.source,
            maxDimension = 256,
            page = 0,
        )
        MediaFrameCache.put(cacheKey, "file:///tmp/good.png", MediaFrame(bitmap))
        try {
            rule.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalMediaFrameLoader provides { res, maxDim, _ ->
                        if (res.source == bad.source) throw java.io.IOException("不可读")
                        if (maxDim >= 2048) kotlinx.coroutines.delay(5_000)
                        MediaFrame(bitmap)
                    }) {
                        MediaViewerHost("A", previewActions, MediaContext("A", "/workspace/A")) {
                            Column {
                                ImageThumbnail(bad.source, bad.name)
                                UserMessageBubble(
                                    ConversationItem("u1", "user", "文字说明", media = listOf(bad, good, codexOpaque)),
                                    previewActions,
                                )
                                NativeMarkdown("![坏图](bad.png)")
                            }
                        }
                    }
                }
            }
            rule.waitForIdle()
            rule.onAllNodesWithTag("media-card:bad.png").assertCountEquals(2)
            rule.onNodeWithTag("media-card:bad.png:retry").assertIsDisplayed()
            rule.onNodeWithText("无法加载 · 不可读").assertIsDisplayed()
            rule.onNodeWithTag("media-card:codex-file:file-1").assertDoesNotExist()
            rule.onAllNodesWithText("无法预览").assertCountEquals(1)
            rule.onNodeWithTag("media-card:good.png").assertIsDisplayed()

            rule.onNodeWithTag("media-card:good.png").performSemanticsAction(SemanticsActions.OnClick) { it() }
            rule.waitForIdle()
            rule.onNodeWithTag("media-viewer").assertIsDisplayed()
            rule.onNodeWithTag("media-image").assertIsDisplayed()
        } finally {
            MediaFrameCache.clear()
        }
    }

    @Test fun markdownSmallBadgesRenderAtCompactIntrinsicSizeAndFlowHorizontally() {
        rule.setContent {
            MaterialTheme {
                val badgeA = remember { android.graphics.Bitmap.createBitmap(408, 60, android.graphics.Bitmap.Config.ARGB_8888) }
                val badgeB = remember { android.graphics.Bitmap.createBitmap(318, 60, android.graphics.Bitmap.Config.ARGB_8888) }
                CompositionLocalProvider(LocalMediaFrameLoader provides { res, _, _ ->
                    if (res.source.contains("badge-a")) MediaFrame(badgeA, intrinsicWidth = 136, intrinsicHeight = 20)
                    else MediaFrame(badgeB, intrinsicWidth = 106, intrinsicHeight = 20)
                }) {
                    MediaViewerHost("A", previewActions, MediaContext("A", "/workspace/A")) {
                        Column(Modifier.fillMaxWidth().padding(14.dp)) {
                            NativeMarkdown("![License](badge-a.svg)\n![ABI](badge-b.svg)")
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val aBounds = rule.onNodeWithTag("media-card:badge-a.svg").fetchSemanticsNode().boundsInRoot
        val bBounds = rule.onNodeWithTag("media-card:badge-b.svg").fetchSemanticsNode().boundsInRoot
        assertTrue("Badge A height (${aBounds.height}) should stay compact", aBounds.height <= 30f)
        assertTrue("Badge A width (${aBounds.width}) should stay near intrinsic", aBounds.width in 120f..150f)
        assertTrue("Badge B height (${bBounds.height}) should stay compact", bBounds.height <= 30f)
        assertTrue("Badge B (${bBounds.left}) should flow beside Badge A (${aBounds.right})", bBounds.left >= aBounds.right)
        assertEquals(aBounds.top, bBounds.top, 2f)
    }

    @Test fun fullscreenInspectionViewerExitsAndSyncsThumbnailWhenTurnEndsWithoutBackgrounding() {
        val path = "scratch/fullscreen-temp.jpg"
        val inspect = CodexProjection.item(obj("id" to "inspect-fs", "type" to "imageView", "path" to path))
        val bitmap = mediaFixtureBitmap()
        var active by mutableStateOf(true)
        var deleted by mutableStateOf(false)
        val checks = mutableListOf<String>()
        val actions = object : CockpitActions by previewActions {
            override suspend fun inspectMedia(resource: MediaResource): MediaResource {
                checks += resource.source
                if (deleted) throw java.io.FileNotFoundException()
                return resource
            }
        }
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalMediaFrameLoader provides { resource, _, _ ->
                        if (deleted) throw java.io.FileNotFoundException()
                        calls += resource
                        MediaFrame(bitmap)
                    },
                ) {
                    MediaViewerHost("session-fs", actions, MediaContext("session-fs", "/workspace")) {
                        val turnHolder = rememberInspectionTurnActiveHolder(active)
                        CompositionLocalProvider(
                            LocalInspectionTurnActive provides active,
                            LocalInspectionTurnActiveHolder provides turnHolder,
                        ) {
                            ProcessGroup(listOf(inspect))
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("media-card:$path").assertExists()
        rule.onNodeWithTag("media-card:$path").performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithTag("media-viewer").assertIsDisplayed()

        rule.runOnIdle {
            deleted = true
            active = false
        }
        rule.waitForIdle()
        assertTrue(checks.contains(path))
        rule.onNodeWithTag("media-viewer").assertDoesNotExist()
        rule.onNodeWithTag("media-card:$path").assertDoesNotExist()
    }
}
