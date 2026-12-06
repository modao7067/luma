package io.github.modao7067.luma.gui.ui

import androidx.compose.ui.platform.LocalHapticFeedback

import io.github.modao7067.luma.gui.i18n.tr

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import io.github.modao7067.luma.gui.LumaApplication
import io.github.modao7067.luma.gui.browser.AgentBrowser
import io.github.modao7067.luma.gui.browser.BrowserPolicy
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

internal val LocalAgentBrowser = staticCompositionLocalOf<AgentBrowser?> { null }
internal val LocalBrowserPreviewFixture = staticCompositionLocalOf<Bitmap?> { null }

private class WebViewHostHolder {
    var host: FrameLayout? = null
    var attachedTab: AgentBrowser.Tab? = null
}

private class BrowserMenuBackdropSnapshot(
    val image: ImageBitmap,
    val offsetX: Int,
    val offsetY: Int,
    val widthPx: Int,
    val heightPx: Int,
)

private class QueuedFileChooser(
    val sessionId: String,
    val tab: AgentBrowser.Tab,
    val request: AgentBrowser.FileChooserRequest,
)

private fun Context.findBrowserActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@Composable
internal fun rememberAgentBrowser(): AgentBrowser? {
    LocalAgentBrowser.current?.let { return it }
    if (LocalInspectionMode.current) return null
    val app = LocalContext.current.applicationContext as? LumaApplication
    return app?.browser
}

@Composable
private fun BrowserAddressGlyph(secure: Boolean) {
    val color = LocalContentColor.current
    Box(
        Modifier
            .size(15.dp)
            .drawWithCache {
                val stroke = 1.4.dp.toPx()
                val strokeStyle = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
                if (secure) {
                    val bodyTop = size.height * 0.46f
                    val bodyLeft = size.width * 0.18f
                    val bodyWidth = size.width * 0.64f
                    val bodyHeight = size.height * 0.44f
                    val shackleWidth = size.width * 0.40f
                    val shackleLeft = (size.width - shackleWidth) / 2f
                    val shackleTop = size.height * 0.12f
                    val shacklePath = Path().apply {
                        moveTo(shackleLeft, bodyTop)
                        lineTo(shackleLeft, shackleTop + shackleWidth / 2f)
                        arcTo(
                            rect = Rect(
                                left = shackleLeft,
                                top = shackleTop,
                                right = shackleLeft + shackleWidth,
                                bottom = shackleTop + shackleWidth,
                            ),
                            startAngleDegrees = 180f,
                            sweepAngleDegrees = 180f,
                            forceMoveTo = false,
                        )
                        lineTo(shackleLeft + shackleWidth, bodyTop)
                    }
                    val corner = CornerRadius(2.dp.toPx())
                    onDrawBehind {
                        drawPath(shacklePath, color, style = strokeStyle)
                        drawRoundRect(
                            color = color,
                            topLeft = Offset(bodyLeft, bodyTop),
                            size = Size(bodyWidth, bodyHeight),
                            cornerRadius = corner,
                            style = strokeStyle,
                        )
                    }
                } else {
                    val radius = size.minDimension * 0.42f
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    onDrawBehind {
                        drawCircle(color, radius = radius, center = Offset(cx, cy), style = strokeStyle)
                        drawLine(color, Offset(cx - radius, cy), Offset(cx + radius, cy), strokeWidth = stroke, cap = StrokeCap.Round)
                        drawOval(
                            color = color,
                            topLeft = Offset(cx - radius * 0.46f, cy - radius),
                            size = Size(radius * 0.92f, radius * 2f),
                            style = strokeStyle,
                        )
                    }
                }
            },
    )
}

@Composable
private fun BrowserMoreGlyph() {
    val color = LocalContentColor.current
    Box(
        Modifier
            .size(20.dp)
            .drawBehind {
                val radius = 1.65.dp.toPx()
                val cx = size.width / 2f
                drawCircle(color, radius = radius, center = Offset(cx, size.height * 0.24f))
                drawCircle(color, radius = radius, center = Offset(cx, size.height * 0.50f))
                drawCircle(color, radius = radius, center = Offset(cx, size.height * 0.76f))
            },
    )
}

@Composable
private fun BrowserChevronGlyph(forward: Boolean) {
    val color = LocalContentColor.current
    Box(
        Modifier
            .size(18.dp)
            .drawWithCache {
                val stroke = Stroke(1.85.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val path = Path().apply {
                    if (!forward) {
                        moveTo(11.5.dp.toPx(), 4.dp.toPx())
                        lineTo(6.dp.toPx(), size.height / 2f)
                        lineTo(11.5.dp.toPx(), size.height - 4.dp.toPx())
                    } else {
                        moveTo(6.5.dp.toPx(), 4.dp.toPx())
                        lineTo(12.dp.toPx(), size.height / 2f)
                        lineTo(6.5.dp.toPx(), size.height - 4.dp.toPx())
                    }
                }
                onDrawBehind { drawPath(path, color, style = stroke) }
            },
    )
}

@Composable
private fun BrowserVectorMenuItem(
    label: String,
    enabled: Boolean = true,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val active = LocalMenuActive.current
    val contentAlpha = if (enabled) 1f else 0.38f
    val foreground = colors.onSurface.copy(alpha = contentAlpha)
    val haptic = LocalHapticFeedback.current
    val morphRows = LocalMorphRows.current
    val morphRow = remember(morphRows) { morphRows?.let { MorphRows.Row(active && enabled, onClick) } }
    if (morphRows != null && morphRow != null) {
        DisposableEffect(morphRows, morphRow) {
            morphRows.rows.add(morphRow)
            onDispose { morphRows.rows.remove(morphRow) }
        }
        SideEffect {
            morphRow.enabled = active && enabled
            morphRow.onClick = onClick
        }
    }
    val held = morphRows != null && morphRows.held === morphRow
    val itemCornerRadius = LocalMenuItemCornerRadius.current
    val itemHorizontalPadding = LocalMenuItemHorizontalPadding.current
    val rowShape = LumaCardShape(itemCornerRadius)
    DropdownMenuItem(
        onClick = {
            haptic.tick()
            onClick()
        },
        enabled = active && enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = itemHorizontalPadding, vertical = 1.dp)
            .then(if (morphRow != null) Modifier.onGloballyPositioned { morphRow.coordinates = it } else Modifier)
            .clip(rowShape)
            .then(if (held) Modifier.background(colors.onSurface.copy(alpha = 0.1f), rowShape) else Modifier)
            .semantics(mergeDescendants = true) { this.role = Role.Button },
        contentPadding = PaddingValues(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        colors = MenuDefaults.itemColors(
            textColor = foreground,
            leadingIconColor = foreground,
            disabledTextColor = foreground,
            disabledLeadingIconColor = foreground,
        ),
        leadingIcon = {
            Surface(
                shape = CircleShape,
                color = colors.surfaceContainerHighest.copy(alpha = contentAlpha),
                contentColor = colors.onSurfaceVariant.copy(alpha = contentAlpha),
            ) {
                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    icon()
                }
            }
        },
        text = {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@Composable
internal fun AttachedBrowserPane(
    sessionId: String,
    active: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onQuoteSelection: ((String) -> Unit)? = null,
) {
    val browser = rememberAgentBrowser()
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val addressFocusRequester = remember { FocusRequester() }
    val inspection = LocalInspectionMode.current
    val darkTheme = colors.background.luminance() < 0.5f
    val nightModeFlag = configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    val surfaceArgb = colors.background.toArgb()

    LaunchedEffect(browser, context, darkTheme, nightModeFlag, surfaceArgb) {
        browser?.syncTheme(context, configuration, darkTheme, surfaceArgb)
    }

    DisposableEffect(browser, sessionId, active) {
        if (browser != null && active) {
            browser.setForegroundSession(sessionId)
        }
        onDispose {
            if (browser != null && browser.foregroundSession.value == sessionId) {
                browser.setForegroundSession(null)
            }
        }
    }

    val tabs = browser?.tabs?.filter { it.owner == sessionId && !it.closed }.orEmpty()
    var selectedId by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }
    val tab = tabs.find { it.id == selectedId } ?: browser?.activeTabFor(sessionId) ?: tabs.lastOrNull()
    LaunchedEffect(tab?.id) {
        if (tab != null) {
            selectedId = tab.id
            browser?.selectActiveTab(sessionId, tab.id)
        }
    }

    val tabUrl = tab?.url?.value.orEmpty()
    var address by rememberSaveable(sessionId, tab?.id) {
        mutableStateOf(tabUrl)
    }
    var addressFocused by remember(sessionId) { mutableStateOf(false) }
    LaunchedEffect(tab?.id, tabUrl, addressFocused) {
        if (!addressFocused) {
            address = tabUrl
        }
    }
    var localError by remember(sessionId) { mutableStateOf<String?>(null) }
    var moreOpen by remember(sessionId) { mutableStateOf(false) }
    var requestAddressFocus by remember { mutableStateOf(false) }

    LaunchedEffect(requestAddressFocus) {
        if (requestAddressFocus) {
            requestAddressFocus = false
            runCatching { addressFocusRequester.requestFocus() }
            keyboard?.show()
        }
    }
    LaunchedEffect(active) {
        if (!active) {
            moreOpen = false
            focusManager.clearFocus()
        }
    }

    val navigateAddress = {
        runCatching {
            val url = BrowserPolicy.addressUrl(address)
            val b = requireNotNull(browser) { tr("浏览器服务未初始化", "Browser service is not initialized") }
            if (tab == null) {
                val created = b.newTab(sessionId, url)
                selectedId = created.id
            } else {
                b.navigate(tab, url)
            }
            address = url
            localError = null
            focusManager.clearFocus()
            keyboard?.hide()
        }.onFailure { localError = it.message }
        Unit
    }

    val activeNotice = tab?.notice?.value
    LaunchedEffect(activeNotice, tab?.id) {
        if (activeNotice != null) {
            delay(3200)
            if (tab.notice.value == activeNotice) tab.notice.value = null
        }
    }

    val pendingChooser = tab?.fileChooser?.value
    val latestBrowser by rememberUpdatedState(browser)
    var singleChooserSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var singleChooserRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    var singleLauncherBusy by rememberSaveable { mutableStateOf(false) }
    var multiChooserSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var multiChooserRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    var multiLauncherBusy by rememberSaveable { mutableStateOf(false) }
    var queuedSingleChooser by remember { mutableStateOf<QueuedFileChooser?>(null) }
    var queuedMultiChooser by remember { mutableStateOf<QueuedFileChooser?>(null) }
    DisposableEffect(browser, sessionId) {
        onDispose {
            val changingConfig = context.findBrowserActivity()?.isChangingConfigurations == true
            val pendingSingle = queuedSingleChooser
            if (pendingSingle != null && pendingSingle.sessionId == sessionId) {
                queuedSingleChooser = null
                if (changingConfig && !pendingSingle.tab.closed && !pendingSingle.tab.crashed.value && pendingSingle.tab.fileChooser.value == null) {
                    pendingSingle.tab.fileChooser.value = pendingSingle.request
                } else {
                    pendingSingle.request.complete(null)
                }
            }
            val pendingMulti = queuedMultiChooser
            if (pendingMulti != null && pendingMulti.sessionId == sessionId) {
                queuedMultiChooser = null
                if (changingConfig && !pendingMulti.tab.closed && !pendingMulti.tab.crashed.value && pendingMulti.tab.fileChooser.value == null) {
                    pendingMulti.tab.fileChooser.value = pendingMulti.request
                } else {
                    pendingMulti.request.complete(null)
                }
            }
            if (!changingConfig) {
                val singleToken = singleChooserRequestId.takeIf { singleChooserSessionId == sessionId }
                val multiToken = multiChooserRequestId.takeIf { multiChooserSessionId == sessionId }
                if (singleToken != null) {
                    browser?.clearInFlightFileChooser(sessionId, singleToken)
                }
                if (multiToken != null) {
                    browser?.clearInFlightFileChooser(sessionId, multiToken)
                }
            }
        }
    }
    val multiFileLauncher = if (!inspection) {
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val owner = multiChooserSessionId
            val token = multiChooserRequestId
            multiChooserSessionId = null
            multiChooserRequestId = null
            multiLauncherBusy = false
            if (owner != null) {
                latestBrowser?.completeInFlightFileChooser(owner, token, uris.takeIf { it.isNotEmpty() }?.toTypedArray())
            }
        }
    } else null
    val singleFileLauncher = if (!inspection) {
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val owner = singleChooserSessionId
            val token = singleChooserRequestId
            singleChooserSessionId = null
            singleChooserRequestId = null
            singleLauncherBusy = false
            if (owner != null) {
                latestBrowser?.completeInFlightFileChooser(owner, token, uri?.let { arrayOf(it) })
            }
        }
    } else null
    fun launchChooser(targetTab: AgentBrowser.Tab, request: AgentBrowser.FileChooserRequest) {
        val currentBrowser = browser
        if (currentBrowser == null || targetTab.closed || targetTab.crashed.value) {
            request.complete(null)
            return
        }
        val launcher: ActivityResultLauncher<Array<String>>? =
            if (request.multiple) multiFileLauncher else singleFileLauncher
        if (launcher == null) {
            request.complete(null)
            return
        }
        if (!currentBrowser.beginInFlightFileChooser(sessionId, targetTab.id, request)) {
            return
        }
        val launchToken = request.id
        if (request.multiple) {
            multiChooserSessionId = sessionId
            multiChooserRequestId = launchToken
            multiLauncherBusy = true
        } else {
            singleChooserSessionId = sessionId
            singleChooserRequestId = launchToken
            singleLauncherBusy = true
        }
        val mimeTypes = request.acceptTypes
            .map { if (it.contains('/')) it else "*/*" }
            .distinct()
            .ifEmpty { listOf("*/*") }
            .toTypedArray()
        val launched = runCatching {
            launcher.launch(mimeTypes)
            true
        }.getOrDefault(false)
        if (!launched) {
            if (request.multiple) {
                if (multiChooserRequestId == launchToken) {
                    multiChooserSessionId = null
                    multiChooserRequestId = null
                    multiLauncherBusy = false
                }
            } else {
                if (singleChooserRequestId == launchToken) {
                    singleChooserSessionId = null
                    singleChooserRequestId = null
                    singleLauncherBusy = false
                }
            }
            currentBrowser.clearInFlightFileChooser(sessionId, launchToken)
            request.complete(null)
        }
    }
    val queuedSingleValid = queuedSingleChooser?.let { queued ->
        active &&
            browser != null &&
            queued.sessionId == sessionId &&
            tab?.id == queued.tab.id &&
            !queued.tab.closed &&
            !queued.tab.crashed.value &&
            tabs.any { it.id == queued.tab.id }
    } ?: true
    val queuedMultiValid = queuedMultiChooser?.let { queued ->
        active &&
            browser != null &&
            queued.sessionId == sessionId &&
            tab?.id == queued.tab.id &&
            !queued.tab.closed &&
            !queued.tab.crashed.value &&
            tabs.any { it.id == queued.tab.id }
    } ?: true
    LaunchedEffect(
        pendingChooser,
        active,
        singleLauncherBusy,
        multiLauncherBusy,
        queuedSingleChooser,
        queuedMultiChooser,
        queuedSingleValid,
        queuedMultiValid,
    ) {
        val staleSingle = queuedSingleChooser
        if (staleSingle != null && !queuedSingleValid) {
            queuedSingleChooser = null
            staleSingle.request.complete(null)
        }
        val staleMulti = queuedMultiChooser
        if (staleMulti != null && !queuedMultiValid) {
            queuedMultiChooser = null
            staleMulti.request.complete(null)
        }
        if (!active) return@LaunchedEffect
        val currentTab = tab
        val incoming = pendingChooser
        if (incoming != null) {
            currentTab?.fileChooser?.value = null
            if (browser == null || currentTab == null || currentTab.closed || currentTab.crashed.value) {
                incoming.complete(null)
            } else if (incoming.multiple) {
                if (multiLauncherBusy) {
                    queuedMultiChooser?.request?.complete(null)
                    queuedMultiChooser = QueuedFileChooser(sessionId, currentTab, incoming)
                } else {
                    queuedMultiChooser?.request?.complete(null)
                    queuedMultiChooser = null
                    launchChooser(currentTab, incoming)
                }
            } else {
                if (singleLauncherBusy) {
                    queuedSingleChooser?.request?.complete(null)
                    queuedSingleChooser = QueuedFileChooser(sessionId, currentTab, incoming)
                } else {
                    queuedSingleChooser?.request?.complete(null)
                    queuedSingleChooser = null
                    launchChooser(currentTab, incoming)
                }
            }
        }
        val readySingle = queuedSingleChooser
        if (readySingle != null && !singleLauncherBusy && queuedSingleValid) {
            queuedSingleChooser = null
            launchChooser(readySingle.tab, readySingle.request)
        }
        val readyMulti = queuedMultiChooser
        if (readyMulti != null && !multiLauncherBusy && queuedMultiValid) {
            queuedMultiChooser = null
            launchChooser(readyMulti.tab, readyMulti.request)
        }
    }

    val density = LocalDensity.current
    val hostView = LocalView.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val backdropBlur = rememberPrismBackdropBlur(density.density)
    val backdropLayer = rememberGraphicsLayer()
    val regularLayer = rememberGraphicsLayer()
    val hazeLayer = rememberGraphicsLayer()
    val glassScene = remember(backdropLayer, regularLayer, hazeLayer, backdropBlur) {
        GlassScene(backdropLayer, regularLayer, hazeLayer, backdropBlur.regularScale, backdropBlur.hazeScale)
    }
    val menuHost = remember { MorphMenuHost() }
    val moreAnchor = rememberMorphAnchor()
    val moreElastic = rememberElasticPress()
    val moreFill = colors.surface
    var rootWindowOffset by remember { mutableStateOf(IntOffset.Zero) }
    var rootSizePx by remember { mutableStateOf(IntSize.Zero) }
    var menuBackdrop by remember(sessionId) { mutableStateOf<BrowserMenuBackdropSnapshot?>(null) }
    var capturingBackdrop by remember(sessionId) { mutableStateOf(false) }
    val recordedBackdrop = remember(sessionId) { arrayOfNulls<BrowserMenuBackdropSnapshot>(1) }
    val recordedSize = remember(sessionId) { arrayOf(androidx.compose.ui.geometry.Size.Zero) }
    val captureTicket = remember(sessionId) { intArrayOf(0) }

    LaunchedEffect(active) {
        if (!active) {
            captureTicket[0]++
            capturingBackdrop = false
            menuBackdrop = null
            recordedBackdrop[0] = null
        }
    }

    LaunchedEffect(moreOpen, menuHost.entries.size) {
        if (!moreOpen && menuHost.entries.isEmpty()) {
            captureTicket[0]++
            capturingBackdrop = false
            menuBackdrop = null
            recordedBackdrop[0] = null
        }
    }

    val openMoreMenu: () -> Unit = {
        if (moreOpen || menuHost.entries.isNotEmpty()) {
            moreOpen = true
        } else {
            val ticket = ++captureTicket[0]
            val hasLiveWebView = browser != null && tab != null && !tab.crashed.value
            val window = if (!inspection && hasLiveWebView && Build.VERSION.SDK_INT >= 26 && hostView.isHardwareAccelerated) {
                context.findBrowserActivity()?.window
            } else null
            val decor = window?.decorView
            val decorW = decor?.width ?: 0
            val decorH = decor?.height ?: 0
            val rawLeft = rootWindowOffset.x
            val rawTop = rootWindowOffset.y
            val clippedLeft = rawLeft.coerceIn(0, decorW)
            val clippedTop = rawTop.coerceIn(0, decorH)
            val clippedRight = (rawLeft + rootSizePx.width).coerceIn(0, decorW)
            val clippedBottom = (rawTop + rootSizePx.height).coerceIn(0, decorH)
            val srcW = clippedRight - clippedLeft
            val srcH = clippedBottom - clippedTop
            if (window != null && decor != null && decor.isAttachedToWindow && srcW > 16 && srcH > 16) {
                val dstW = ceil(srcW * backdropBlur.regularScale).toInt().coerceAtLeast(1)
                val dstH = ceil(srcH * backdropBlur.regularScale).toInt().coerceAtLeast(1)
                val srcRect = android.graphics.Rect(clippedLeft, clippedTop, clippedRight, clippedBottom)
                capturingBackdrop = true
                moreOpen = true
                scope.launch {
                    try {
                        val bitmap = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                        val copied = withTimeoutOrNull(80L) {
                            suspendCancellableCoroutine<Boolean> { cont ->
                                runCatching {
                                    PixelCopy.request(window, srcRect, bitmap, { code ->
                                        if (cont.isActive) cont.resume(code == PixelCopy.SUCCESS)
                                    }, mainHandler)
                                }.onFailure {
                                    if (cont.isActive) cont.resume(false)
                                }
                            }
                        } == true
                        if (ticket != captureTicket[0]) return@launch
                        if (copied) {
                            recordedBackdrop[0] = null
                            menuBackdrop = BrowserMenuBackdropSnapshot(
                                image = bitmap.asImageBitmap(),
                                offsetX = clippedLeft - rawLeft,
                                offsetY = clippedTop - rawTop,
                                widthPx = srcW,
                                heightPx = srcH,
                            )
                        } else {
                            menuBackdrop = null
                        }
                    } finally {
                        if (ticket == captureTicket[0]) {
                            capturingBackdrop = false
                        }
                    }
                }
            } else {
                capturingBackdrop = false
                menuBackdrop = null
                moreOpen = true
            }
        }
    }

    CompositionLocalProvider(LocalMorphMenuHost provides menuHost) {
        Box(
            modifier
                .fillMaxSize()
                .onGloballyPositioned {
                    menuHost.root = it
                    glassScene.rootCoordinates = it
                    rootSizePx = it.size
                    val pos = it.positionInWindow()
                    rootWindowOffset = IntOffset(pos.x.roundToInt(), pos.y.roundToInt())
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background)
                    .testTag("attached-browser-pane"),
            ) {
        val topBarSurface = colors.surface
        val topBarBorder = colors.outlineVariant.copy(alpha = 0.5f)
        val tabHaptic = LocalHapticFeedback.current
        Surface(
            color = topBarSurface,
            contentColor = colors.onSurface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    NativeDetailTopBar(
                        onBack = {
                            focusManager.clearFocus()
                            keyboard?.hide()
                            onBack()
                        },
                        backContentDescription = tr("返回会话", "Back to session"),
                        backTestTag = "browser-back-button",
                        showDivider = false,
                        containerColor = Color.Transparent,
                        centerContent = {
                            val addressShape = CircleShape
                            val fieldFill = if (addressFocused) colors.surfaceContainerHigh else colors.surfaceContainerLow
                            val fieldBorderColor = if (addressFocused) colors.primary else colors.outlineVariant.copy(alpha = 0.55f)
                            val glyphColor = if (addressFocused) colors.primary else colors.onSurfaceVariant
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(38.dp)
                                    .clip(addressShape)
                                    .background(fieldFill, addressShape)
                                    .border(
                                        BorderStroke(if (addressFocused) 1.5.dp else 0.5.dp, fieldBorderColor),
                                        addressShape,
                                    )
                                    .padding(horizontal = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CompositionLocalProvider(LocalContentColor provides glyphColor) {
                                    BrowserAddressGlyph(secure = address.startsWith("https://", ignoreCase = true))
                                }
                                BasicTextField(
                                    value = address,
                                    onValueChange = { address = it },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Uri,
                                        imeAction = ImeAction.Go,
                                    ),
                                    keyboardActions = KeyboardActions(onGo = { navigateAddress() }),
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                                    cursorBrush = SolidColor(colors.primary),
                                    modifier = Modifier
                                        .weight(1f)
                                        .focusRequester(addressFocusRequester)
                                        .onFocusChanged { addressFocused = it.isFocused }
                                        .semantics { contentDescription = tr("网址输入", "URL input") }
                                        .testTag("browser-address-field"),
                                    decorationBox = { inner ->
                                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                                            inner()
                                        }
                                    },
                                )
                            }
                        },
                        trailing = {
                            Box {
                                Box(
                                    Modifier
                                        .size(NativeDetailTopBarButtonSize)
                                        .morphAnchor(
                                            moreAnchor,
                                            enabled = true,
                                            elastic = moreElastic,
                                            sourceColor = moreFill,
                                            onOpen = openMoreMenu,
                                        )
                                        .semantics { contentDescription = tr("更多", "More") }
                                        .testTag("browser-more-button"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BrowserMoreGlyph()
                                }

                                val isLoading = tab?.loading?.value == true
                                MorphMenu(
                                    moreOpen,
                                    { moreOpen = false },
                                    moreAnchor,
                                    width = 228.dp,
                                    placement = MorphPlacement.End,
                                ) {
                                    BrowserVectorMenuItem(
                                        label = tr("后退", "Back"),
                                        enabled = tab != null && tab.canGoBack.value && !tab.crashed.value,
                                        icon = { BrowserChevronGlyph(forward = false) },
                                        onClick = {
                                            moreOpen = false
                                            if (browser != null && tab != null) browser.goBack(tab)
                                        },
                                    )
                                    BrowserVectorMenuItem(
                                        label = tr("前进", "Forward"),
                                        enabled = tab != null && tab.canGoForward.value && !tab.crashed.value,
                                        icon = { BrowserChevronGlyph(forward = true) },
                                        onClick = {
                                            moreOpen = false
                                            if (browser != null && tab != null) browser.goForward(tab)
                                        },
                                    )
                                    ActionMenuItem(
                                        label = if (isLoading) tr("停止", "Stop") else tr("刷新", "Reload"),
                                        icon = if (isLoading) MenuSymbol.STOP else MenuSymbol.REFRESH,
                                        iconContainer = true,
                                        enabled = tab != null && !tab.crashed.value,
                                        onClick = {
                                            moreOpen = false
                                            if (browser != null && tab != null && !tab.crashed.value) {
                                                if (isLoading) browser.stopLoading(tab) else browser.reload(tab)
                                            }
                                        },
                                    )
                                    HorizontalDivider(
                                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                        color = colors.outlineVariant.copy(alpha = 0.4f),
                                    )
                                    BrowserVectorMenuItem(
                                        label = tr("新建标签页", "New tab"),
                                        enabled = browser != null,
                                        icon = { ComposerGlyph("plus") },
                                        onClick = {
                                            moreOpen = false
                                            if (browser != null) {
                                                val created = browser.newTab(sessionId)
                                                selectedId = created.id
                                                address = ""
                                                requestAddressFocus = true
                                            }
                                        },
                                    )
                                    if (onQuoteSelection != null) {
                                        ActionMenuItem(
                                            label = tr("引用选中内容", "Quote selection"),
                                            icon = MenuSymbol.NEW_CHAT,
                                            iconContainer = true,
                                            enabled = browser != null && tab != null && !tab.loading.value && !tab.crashed.value,
                                            onClick = {
                                                moreOpen = false
                                                val currentTab = tab
                                                if (browser != null && currentTab != null) {
                                                    scope.launch {
                                                        val quote = browser.extractSelectionQuote(currentTab)
                                                        if (quote != null) {
                                                            onQuoteSelection(quote)
                                                        } else {
                                                            currentTab.notice.value = tr("请先在网页中选中要引用的文字", "Select text on the page first to quote it")
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    }
                                    ActionMenuItem(
                                        label = tr("桌面版网站", "Desktop site"),
                                        icon = MenuSymbol.BROWSER,
                                        iconContainer = true,
                                        selected = tab?.desktopMode?.value == true,
                                        enabled = browser != null && tab != null && !tab.crashed.value,
                                        onClick = {
                                            moreOpen = false
                                            if (browser != null && tab != null && !tab.crashed.value) {
                                                browser.setDesktopMode(tab, !tab.desktopMode.value)
                                            }
                                        },
                                    )
                                    ActionMenuItem(
                                        label = tr("允许 AI 现场操作", "Allow live AI control"),
                                        icon = MenuSymbol.MODEL,
                                        iconContainer = true,
                                        selected = browser?.allowLiveAgent?.value == true,
                                        enabled = browser != null,
                                        onClick = {
                                            moreOpen = false
                                            if (browser != null) {
                                                browser.allowLiveAgent.value = !browser.allowLiveAgent.value
                                            }
                                        },
                                    )
                                }
                            }
                        },
                    )

                    if (tabs.isNotEmpty()) {
                        val tabShape = remember { LumaCardShape(10.dp) }
                        LazyRow(
                            Modifier
                                .fillMaxWidth()
                                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                                .height(40.dp)
                                .padding(start = 10.dp, end = 10.dp, bottom = 6.dp)
                                .testTag("browser-tab-bar"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(tabs, key = { it.id }, contentType = { "browser-tab" }) { t ->
                                val isSelected = tab?.id == t.id
                                val tabFill = if (isSelected) colors.secondaryContainer else colors.surfaceContainerLow
                                val tabContentColor = if (isSelected) colors.onSecondaryContainer else colors.onSurfaceVariant
                                val tabBorder = if (isSelected) null else BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.5f))
                                Surface(
                                    shape = tabShape,
                                    color = tabFill,
                                    contentColor = tabContentColor,
                                    border = tabBorder,
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(tabShape)
                                        .clickable(role = Role.Tab) {
                                            tabHaptic.tick()
                                            selectedId = t.id
                                            browser?.selectActiveTab(sessionId, t.id)
                                        },
                                ) {
                                    Row(
                                        Modifier
                                            .fillMaxHeight()
                                            .padding(start = 10.dp, end = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            t.title.value.let { if (it.isBlank() || it == "新标签页" || it == "New tab") tr("新标签页", "New tab") else it }.take(22),
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = tabContentColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Box(
                                            Modifier
                                                .size(26.dp)
                                                .clip(CircleShape)
                                                .clickable {
                                                    tabHaptic.tick()
                                                    browser?.close(t)
                                                }
                                                .semantics { contentDescription = tr("关闭标签页", "Close tab") },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            CompositionLocalProvider(LocalContentColor provides tabContentColor) {
                                                ComposerGlyph("close")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = topBarBorder,
                    )
                }

                if (tab?.loading?.value == true) {
                    val prog = (tab.progress.intValue / 100f).coerceIn(0.06f, 0.98f)
                    LinearProgressIndicator(
                        progress = { prog },
                        color = colors.primary,
                        trackColor = colors.surfaceContainerHighest,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(2.dp),
                    )
                }
            }
        }

        var contentSize by remember { mutableStateOf(IntSize.Zero) }
        LaunchedEffect(contentSize, browser) {
            if (browser != null && contentSize.width > 0 && contentSize.height > 64) {
                browser.updateContentViewportGeometry(
                    widthPx = contentSize.width,
                    contentHeightPx = contentSize.height,
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .background(colors.background)
                .onSizeChanged { contentSize = it },
        ) {
            if (browser != null && tab != null && !tab.crashed.value) {
                val hostHolder = remember { WebViewHostHolder() }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        FrameLayout(ctx).also { frame ->
                            frame.clipChildren = true
                            hostHolder.host = frame
                        }
                    },
                    update = { frame ->
                        hostHolder.host = frame
                        if (hostHolder.attachedTab !== tab) {
                            hostHolder.attachedTab?.let { prev -> browser.detach(prev, frame) }
                            browser.attach(tab, frame)
                            hostHolder.attachedTab = tab
                        }
                    },
                )
                DisposableEffect(browser) {
                    onDispose {
                        val host = hostHolder.host
                        val current = hostHolder.attachedTab
                        if (host != null && current != null) {
                            browser.detach(current, host)
                        }
                        hostHolder.attachedTab = null
                    }
                }
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (tab?.crashed?.value == true) {
                        Text(
                            tr("网页渲染进程已退出", "WebView renderer exited"),
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.onSurface,
                        )
                    } else {
                        CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant.copy(alpha = 0.24f)) {
                            MenuIcon(MenuSymbol.BROWSER, size = 32.dp)
                        }
                    }
                }
            }

            val activeError = localError ?: tab?.error?.value
            var retainedError by remember(sessionId) { mutableStateOf(activeError.orEmpty()) }
            SideEffect { if (activeError != null) retainedError = activeError }
            Column(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AnimatedVisibility(
                    visible = activeError != null,
                    enter = collapsibleEnter(),
                    exit = collapsibleExit(),
                ) {
                    ErrorNotice(activeError ?: retainedError) {
                        localError = null
                        tab?.error?.value = null
                    }
                }
                AnimatedVisibility(
                    visible = activeNotice != null,
                    enter = collapsibleEnter(),
                    exit = collapsibleExit(),
                ) {
                    LiquidSurface(
                        tonalTint = colors.secondaryContainer.copy(alpha = 0.92f),
                        cornerRadius = 16.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                    ) {
                        Text(
                            activeNotice.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
            }
            val activeBackdrop = menuBackdrop
            if (activeBackdrop != null) {
                val backdropFill = colors.background
                Box(
                    Modifier
                        .fillMaxSize()
                        .drawBehind {
                            if (recordedBackdrop[0] !== activeBackdrop || recordedSize[0] != size) {
                                val regSize = IntSize(
                                    ceil(size.width * backdropBlur.regularScale).toInt().coerceAtLeast(1),
                                    ceil(size.height * backdropBlur.regularScale).toInt().coerceAtLeast(1),
                                )
                                val hzSize = IntSize(
                                    ceil(size.width * backdropBlur.hazeScale).toInt().coerceAtLeast(1),
                                    ceil(size.height * backdropBlur.hazeScale).toInt().coerceAtLeast(1),
                                )
                                val hazeStepScale = backdropBlur.hazeScale / backdropBlur.regularScale
                                regularLayer.renderEffect = backdropBlur.regularEffect
                                hazeLayer.renderEffect = backdropBlur.hazeEffect
                                regularLayer.record(size = regSize) {
                                    drawRect(backdropFill)
                                    drawImage(
                                        image = activeBackdrop.image,
                                        dstOffset = IntOffset(
                                            (activeBackdrop.offsetX * backdropBlur.regularScale).roundToInt(),
                                            (activeBackdrop.offsetY * backdropBlur.regularScale).roundToInt(),
                                        ),
                                        dstSize = IntSize(
                                            ceil(activeBackdrop.widthPx * backdropBlur.regularScale).toInt().coerceAtLeast(1),
                                            ceil(activeBackdrop.heightPx * backdropBlur.regularScale).toInt().coerceAtLeast(1),
                                        ),
                                    )
                                }
                                hazeLayer.record(size = hzSize) {
                                    scale(hazeStepScale, hazeStepScale, pivot = Offset.Zero) {
                                        drawLayer(regularLayer)
                                    }
                                }
                                recordedBackdrop[0] = activeBackdrop
                                recordedSize[0] = size
                            }
                        },
                )
            }
            MorphMenuLayer(
                menuHost,
                if (activeBackdrop != null) glassScene else null,
                WindowInsets.safeDrawing.union(WindowInsets.ime),
                readyToReveal = !capturingBackdrop,
            )
        }
    }

    val dialog = tab?.jsDialog?.value
    if (dialog != null && active) {
        var promptText by remember(dialog) { mutableStateOf(dialog.defaultPrompt) }
        LiquidModalDialog(
            title = when (dialog.kind) {
                AgentBrowser.JsDialogKind.ALERT -> tr("网页提示", "Page alert")
                AgentBrowser.JsDialogKind.CONFIRM -> tr("网页确认", "Page confirm")
                AgentBrowser.JsDialogKind.PROMPT -> tr("网页输入", "Page prompt")
            },
            subtitle = dialog.url.take(64),
            onDismiss = { dialog.cancel() },
            confirmButton = {
                TextButton(onClick = { dialog.confirm(promptText) }) { Text(tr("确定", "OK")) }
            },
            dismissButton = if (dialog.kind != AgentBrowser.JsDialogKind.ALERT) {
                { TextButton(onClick = { dialog.cancel() }) { Text(tr("取消", "Cancel")) } }
            } else null,
        ) {
            if (dialog.message.isNotBlank()) {
                Text(
                    dialog.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            if (dialog.kind == AgentBrowser.JsDialogKind.PROMPT) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = promptText,
                    onValueChange = { promptText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun BoxScope.BrowserFloatingPreview(
    sessionId: String,
    browserOpen: Boolean,
    padding: PaddingValues,
    activeTurnId: String? = null,
    tailAssistantSignature: String? = null,
    onOpenBrowser: () -> Unit,
) {
    val browser = rememberAgentBrowser()
    val fixtureBitmap = LocalBrowserPreviewFixture.current
    val activeTab = browser?.activeTabFor(sessionId)
    val bitmap = fixtureBitmap ?: activeTab?.previewBitmap?.value
    val agentOperating = if (fixtureBitmap != null) true else (browser?.isAgentOperating(sessionId) == true)
    val agentSeq = browser?.agentSeqFor(sessionId) ?: 0
    val inFlight = browser?.isAgentCommandInFlight(sessionId) == true

    var dismissed by rememberSaveable(sessionId) { mutableStateOf(false) }
    var lastObservedSeq by rememberSaveable(sessionId) { mutableIntStateOf(agentSeq) }
    var baselineAssistantSig by rememberSaveable(sessionId) { mutableStateOf<String?>(tailAssistantSignature) }
    var sawTurnActive by rememberSaveable(sessionId) { mutableStateOf(activeTurnId != null) }

    LaunchedEffect(agentSeq, activeTurnId, tailAssistantSignature, agentOperating, inFlight) {
        if (agentSeq != lastObservedSeq) {
            lastObservedSeq = agentSeq
            dismissed = false
            baselineAssistantSig = tailAssistantSignature
            sawTurnActive = activeTurnId != null
        }
        if (activeTurnId != null) {
            sawTurnActive = true
        }
        if (fixtureBitmap == null && agentOperating && !inFlight) {
            val startedFinalReply = tailAssistantSignature != null && tailAssistantSignature != baselineAssistantSig
            val turnFinished = sawTurnActive && activeTurnId == null
            if (startedFinalReply || turnFinished) {
                browser?.stopAgentOperating(sessionId)
            }
        }
    }

    val visible = !browserOpen && !dismissed && agentOperating && bitmap != null
    var retainedBitmap by remember(sessionId) { mutableStateOf(bitmap) }
    if (bitmap != null) retainedBitmap = bitmap

    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()

    var hostSize by remember { mutableStateOf(IntSize.Zero) }
    val statusTopPx = WindowInsets.safeDrawing.getTop(density)
    val topBarRowPx = with(density) { NativeDetailTopBarHeight.roundToPx() }
    val tabBarRowPx = with(density) { 40.dp.roundToPx() }
    val dividerPx = with(density) { 0.5.dp.roundToPx().coerceAtLeast(1) }
    val viewportWidthPx = hostSize.width
    val viewportHeightPx = (hostSize.height - statusTopPx - topBarRowPx - tabBarRowPx - dividerPx).coerceAtLeast(1)

    LaunchedEffect(viewportWidthPx, viewportHeightPx, browserOpen, browser) {
        if (!browserOpen && browser != null && viewportWidthPx > 0 && viewportHeightPx > 64) {
            browser.updateContentViewportGeometry(
                widthPx = viewportWidthPx,
                contentHeightPx = viewportHeightPx,
            )
        }
    }

    val cardWidthDp = 136.dp
    val edgeMarginPx = with(density) { 14.dp.toPx() }
    val cardWidthPx = with(density) { cardWidthDp.toPx() }
    val displayBitmap = bitmap ?: retainedBitmap
    val aspect = if (viewportWidthPx > 0 && viewportHeightPx > 64) {
        viewportWidthPx.toFloat() / viewportHeightPx.toFloat()
    } else {
        displayBitmap?.let { it.width.toFloat() / it.height.toFloat().coerceAtLeast(1f) } ?: 0.52f
    }
    val cardHeightPx = cardWidthPx / aspect

    val topLimitPx = with(density) { (padding.calculateTopPadding() + 8.dp).toPx() }
    val bottomReservedPx = with(density) {
        (padding.calculateBottomPadding() + FloatingChromeSize + FloatingOverlayBottomGap * 2 + 12.dp).toPx()
    }

    var initialized by remember(sessionId) { mutableStateOf(false) }
    var dockedLeft by rememberSaveable(sessionId) { mutableStateOf(false) }
    var dragging by remember(sessionId) { mutableStateOf(false) }
    val offsetX = remember(sessionId) { Animatable(0f) }
    val offsetY = remember(sessionId) { Animatable(0f) }

    LaunchedEffect(hostSize, cardHeightPx, topLimitPx, bottomReservedPx) {
        if (hostSize.width > 0 && hostSize.height > 0) {
            val rightX = (hostSize.width - cardWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
            val minY = topLimitPx
            val maxY = max(minY, hostSize.height - cardHeightPx - bottomReservedPx)
            if (!initialized) {
                dockedLeft = false
                offsetX.snapTo(rightX)
                offsetY.snapTo(maxY)
                initialized = true
            } else if (visible && !dragging) {
                val snappedX = if (dockedLeft) edgeMarginPx else rightX
                offsetX.snapTo(snappedX)
                offsetY.snapTo(offsetY.value.coerceIn(minY, maxY))
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { hostSize = it },
    ) {
        AnimatedVisibility(
            visible = visible && initialized,
            enter = slideInHorizontally(spatialOffsetSpring()) { fullWidth ->
                (hostSize.width - offsetX.value + edgeMarginPx).roundToInt().coerceAtLeast(fullWidth)
            },
            exit = slideOutHorizontally(spatialOffsetSpring()) { fullWidth ->
                val currentX = offsetX.value
                val flyLeft = currentX + fullWidth / 2f < hostSize.width / 2f
                if (flyLeft) {
                    (-fullWidth - edgeMarginPx - currentX).roundToInt().coerceAtMost(-1)
                } else {
                    (hostSize.width + edgeMarginPx - currentX).roundToInt().coerceAtLeast(1)
                }
            },
            modifier = Modifier.offset {
                IntOffset(offsetX.value.roundToInt(), offsetY.value.roundToInt())
            },
        ) {
            val latestHostSize by rememberUpdatedState(hostSize)
            val latestCardWidthPx by rememberUpdatedState(cardWidthPx)
            val latestEdgeMarginPx by rememberUpdatedState(edgeMarginPx)
            DisposableEffect(Unit) {
                onDispose {
                    dockedLeft = false
                    val currentSize = latestHostSize
                    if (currentSize.width > 0) {
                        val rightX = (currentSize.width - latestCardWidthPx - latestEdgeMarginPx).coerceAtLeast(latestEdgeMarginPx)
                        scope.launch { offsetX.snapTo(rightX) }
                    }
                }
            }

            val currentBitmap = displayBitmap
            if (currentBitmap != null) {
                val shape = LumaCardShape(16.dp)
                val borderColor = colors.outlineVariant.copy(alpha = 0.65f)
                val previewHaptic = LocalHapticFeedback.current
                Surface(
                    shape = shape,
                    color = colors.surface,
                    shadowElevation = 10.dp,
                    border = BorderStroke(0.75.dp, borderColor),
                    modifier = Modifier
                        .width(cardWidthDp)
                        .aspectRatio(aspect)
                        .clip(shape)
                        .blockHorizontalPageSwipe()
                        .clickable {
                            previewHaptic.tick()
                            onOpenBrowser()
                        }
                        .pointerInput(hostSize, topLimitPx, bottomReservedPx) {
                            val tracker = VelocityTracker()
                            var trackedOffset = Offset.Zero
                            detectDragGestures(
                                onDragStart = {
                                    dragging = true
                                    tracker.resetTracking()
                                    trackedOffset = Offset(offsetX.value, offsetY.value)
                                },
                                onDragCancel = {
                                    dragging = false
                                    scope.launch {
                                        val rightX = (hostSize.width - cardWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
                                        dockedLeft = offsetX.value + cardWidthPx / 2f < hostSize.width / 2f
                                        val targetX = if (dockedLeft) edgeMarginPx else rightX
                                        offsetX.animateTo(targetX, PrismSprings.sheetPx())
                                    }
                                },
                                onDragEnd = {
                                    dragging = false
                                    val velocity = tracker.calculateVelocity()
                                    val vx = velocity.x
                                    val isLeftHalf = offsetX.value + cardWidthPx / 2f < hostSize.width / 2f
                                    val pastLeft = isLeftHalf && (
                                        offsetX.value < -cardWidthPx * 0.22f ||
                                            (offsetX.value < edgeMarginPx * 1.5f && vx < -650f)
                                        )
                                    val pastRight = !isLeftHalf && (
                                        offsetX.value + cardWidthPx > hostSize.width + cardWidthPx * 0.22f ||
                                            (offsetX.value + cardWidthPx > hostSize.width - edgeMarginPx * 1.5f && vx > 650f)
                                        )
                                    if (pastLeft || pastRight) {
                                        dismissed = true
                                    } else {
                                        val rightX = (hostSize.width - cardWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
                                        dockedLeft = isLeftHalf
                                        val targetX = if (dockedLeft) edgeMarginPx else rightX
                                        val minY = topLimitPx
                                        val maxY = max(minY, hostSize.height - cardHeightPx - bottomReservedPx)
                                        val targetY = offsetY.value.coerceIn(minY, maxY)
                                        scope.launch { offsetX.animateTo(targetX, PrismSprings.sheetPx(), initialVelocity = velocity.x) }
                                        scope.launch { offsetY.animateTo(targetY, PrismSprings.sheetPx(), initialVelocity = velocity.y) }
                                    }
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    trackedOffset += dragAmount
                                    tracker.addPosition(change.uptimeMillis, trackedOffset)
                                    val minX = -cardWidthPx
                                    val maxX = hostSize.width.toFloat()
                                    val minY = topLimitPx
                                    val maxY = max(minY, hostSize.height - cardHeightPx - with(density) { 24.dp.toPx() })
                                    scope.launch {
                                        offsetX.snapTo((offsetX.value + dragAmount.x).coerceIn(minX, maxX))
                                        offsetY.snapTo((offsetY.value + dragAmount.y).coerceIn(minY, maxY))
                                    }
                                },
                            )
                        }
                        .semantics {
                            contentDescription = tr("网页预览悬浮窗", "Floating browser preview")
                            role = Role.Button
                        }
                        .testTag("browser-floating-preview"),
                ) {
                    Image(
                        bitmap = currentBitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("browser-floating-preview-image"),
                    )
                }
            }
        }
    }
}
