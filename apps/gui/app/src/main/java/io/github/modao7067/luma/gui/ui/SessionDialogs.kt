package io.github.modao7067.luma.gui.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.i18n.tr
import io.github.modao7067.luma.gui.session.CliCatalog
import io.github.modao7067.luma.gui.session.CockpitActions
import io.github.modao7067.luma.gui.session.SessionView
import io.github.modao7067.luma.gui.session.UserRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LiquidModalDialog(
    title: String,
    subtitle: String = "",
    onDismiss: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!LocalSessionInteractive.current) {
        SideEffect(onDismiss)
        return
    }
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val baseTint = if (dark) scheme.surfaceContainerHigh.copy(alpha = 0.96f) else scheme.surfaceContainerLowest.copy(alpha = 0.97f)
    GuiDialog(onDismissRequest = onDismiss) {
        val inspecting = LocalInspectionMode.current
        val entry = remember { Animatable(if (inspecting) 1f else 0f) }
        LaunchedEffect(inspecting) {
            if (!inspecting) entry.animateTo(1f, PrismSprings.alert())
        }
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
                .graphicsLayer {
                    val p = entry.value.coerceIn(0f, 1f)
                    val s = PrismSprings.ALERT_ENTRY_SCALE + (1f - PrismSprings.ALERT_ENTRY_SCALE) * p
                    scaleX = s
                    scaleY = s
                    alpha = p
                },
            shape = LumaCardShape(28.dp),
            color = Color.Transparent,
            contentColor = scheme.onSurface,
            tonalElevation = 0.dp,
            shadowElevation = 10.dp,
        ) {
            LiquidSurface(
                cornerRadius = 28.dp,
                tonalTint = baseTint,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (subtitle.isNotBlank()) {
                            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = content,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (dismissButton != null) {
                            dismissButton()
                            Spacer(Modifier.width(8.dp))
                        }
                        confirmButton()
                    }
                }
            }
        }
    }
}

internal fun requestConnectionReady(view: SessionView, requestId: String): Boolean =
    view.requests.any { it.id == requestId } &&
        (view.connected || (view.summary.cli in CliCatalog.bridged && view.loading))

internal fun requestDialogPresentation(title: String, body: String): Pair<String, String> {
    val cleanTitle = title.trim()
    val firstLine = cleanTitle.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val isMultilineOrLong = cleanTitle.contains('\n') || cleanTitle.length > 72
    if (!isMultilineOrLong) return cleanTitle.ifEmpty { tr("工具授权", "Tool authorization") } to body
    val header = when {
        firstLine.isEmpty() -> tr("工具授权", "Tool authorization")
        firstLine.length > 72 -> firstLine.take(72) + "…"
        cleanTitle.contains('\n') -> "$firstLine…"
        else -> firstLine
    }
    val redundantSingleCommandJson = body.trim().startsWith("{") && runCatching {
        val obj = org.json.JSONObject(body)
        obj.length() == 1 && (obj.optString("CommandLine") == cleanTitle || obj.optString("command") == cleanTitle)
    }.getOrDefault(false)
    val detailBody = when {
        body.isBlank() || redundantSingleCommandJson -> "```\n$cleanTitle\n```"
        body.contains(cleanTitle) -> body
        else -> "```\n$cleanTitle\n```\n\n$body"
    }
    return header to detailBody
}

@Composable
internal fun RequestDialog(
    request: UserRequest,
    actions: CockpitActions,
    canRespond: Boolean = true,
    reconnecting: Boolean = false,
    closing: Boolean = false,
    onDismiss: () -> Unit,
) {
    RequestSheet(
        request = request,
        actions = actions,
        canRespond = canRespond,
        reconnecting = reconnecting,
        closing = closing,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun SettingsDialog(
    enabledClis: Set<String>,
    onToggleCli: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
    environment: String = io.github.modao7067.luma.gui.GuiProduct.environment,
    initialPage: String = "main",
    environmentAccess: io.github.modao7067.luma.gui.runtime.EnvironmentSettingsAccess? = null,
    diagnosticsAccess: DiagnosticsSettingsAccess? = null,
) {
    val hasEnvironmentSettings = environment == "noroot"
    var requestedPage by rememberSaveable { mutableStateOf(initialPage) }
    val subPage = requestedPage.takeUnless { it == "environment" && !hasEnvironmentSettings } ?: "main"
    GuiPageDialog(
        onDismissRequest = { if (subPage != "main") requestedPage = "main" else onDismiss() },
    ) {
        SettingsScreen(
            enabledClis = enabledClis,
            onToggleCli = onToggleCli,
            onDismiss = onDismiss,
            environment = environment,
            initialPage = initialPage,
            environmentAccess = environmentAccess,
            controlledPage = requestedPage,
            onControlledPageChange = { requestedPage = it },
            diagnosticsAccess = diagnosticsAccess,
        )
    }
}

@Composable
internal fun SettingsScreen(
    enabledClis: Set<String>,
    onToggleCli: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
    environment: String = io.github.modao7067.luma.gui.GuiProduct.environment,
    initialPage: String = "main",
    environmentAccess: io.github.modao7067.luma.gui.runtime.EnvironmentSettingsAccess? = null,
    controlledPage: String? = null,
    onControlledPageChange: ((String) -> Unit)? = null,
    diagnosticsAccess: DiagnosticsSettingsAccess? = null,
) {
    val hasEnvironmentSettings = environment == "noroot"
    var internalPage by rememberSaveable { mutableStateOf(initialPage) }
    val rawPage = controlledPage ?: internalPage
    val subPage = rawPage.takeUnless { it == "environment" && !hasEnvironmentSettings } ?: "main"
    fun go(page: String) {
        if (onControlledPageChange != null) onControlledPageChange(page) else internalPage = page
    }

    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val transitionState = remember { SeekableTransitionState(subPage) }
    val transition = rememberTransition(transitionState, label = "settings-page-transition")
    val latestSubPage by rememberUpdatedState(subPage)
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LaunchedEffect(subPage) {
        if (transitionState.currentState != subPage || transitionState.targetState != subPage) {
            val resumingSeek = transitionState.targetState == subPage && transitionState.fraction > 0f
            transitionState.animateTo(
                targetState = subPage,
                animationSpec = if (resumingSeek) PrismSprings.pagePush() else null,
            )
        }
    }
    PredictiveBackHandler(enabled = subPage != "main") { progress ->
        val originPage = subPage
        var sawProgress = false
        try {
            progress.collect { event ->
                sawProgress = true
                transitionState.seekTo(event.progress.coerceIn(0f, 0.99f), "main")
            }
            go("main")
        } catch (cancelled: CancellationException) {
            if (sawProgress && latestSubPage == originPage) {
                scope.launch {
                    transitionState.animateTo(originPage, PrismSprings.dragBackRelease())
                }
            }
            throw cancelled
        }
    }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.background,
    ) {
        Column(Modifier.fillMaxSize()) {
            NativeDetailTopBar(
                onBack = { if (subPage != "main") go("main") else onDismiss() },
                title = when (subPage) {
                    "profile" -> tr("CLI 工具", "CLI tools")
                    "environment" -> tr("环境设置", "Environment")
                    "diagnostics" -> tr("诊断与日志", "Diagnostics & logs")
                    else -> tr("设置", "Settings")
                },
                backContentDescription = if (subPage == "main") tr("关闭设置", "Close settings") else tr("返回设置", "Back to settings"),
                backTestTag = "settings-back",
                showDivider = true,
            )
            transition.AnimatedContent(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                transitionSpec = {
                    val pushing = initialState == "main" && targetState != "main"
                    if (pushing) {
                        (slideInHorizontally(PrismSprings.pagePushOffset()) { it / 4 } + fadeIn(tween(220, easing = PrismCurves.EaseOutCubic))) togetherWith
                            (slideOutHorizontally(PrismSprings.pagePushOffset()) { -it / 6 } + fadeOut(tween(180, easing = PrismCurves.EaseInCubic)))
                    } else {
                        (slideInHorizontally(PrismSprings.pagePushOffset()) { -it / 6 } + fadeIn(tween(220, easing = PrismCurves.EaseOutCubic))) togetherWith
                            (slideOutHorizontally(PrismSprings.pagePushOffset()) { it / 4 } + fadeOut(tween(180, easing = PrismCurves.EaseInCubic)))
                    }
                },
            ) { page ->
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = 12.dp,
                            bottom = bottomInset + 24.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (page == "main") {
                        val context = LocalContext.current
                        val realHaptic = LocalHapticFeedback.current
                        val silentHaptic = remember {
                            object : HapticFeedback {
                                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
                            }
                        }
                        var cursorTrailEnabled by remember(context) {
                            mutableStateOf(com.termux.view.TerminalCursorTrailPrefs.isEnabled(context))
                        }
                        var hapticsEnabled by remember(context) {
                            mutableStateOf(isLumaHapticsEnabled(context))
                        }
                        var compactKeysEnabled by remember(context) {
                            mutableStateOf(com.termux.view.TerminalExtraKeysPrefs.isCompact(context))
                        }
                        SettingsNavigationRow(tr("CLI 工具", "CLI tools"), MenuSymbol.TERMINAL) { go("profile") }
                        if (hasEnvironmentSettings) SettingsNavigationRow(tr("环境设置", "Environment"), MenuSymbol.SETTINGS) { go("environment") }
                        SettingsNavigationRow(tr("诊断与日志", "Diagnostics & logs"), MenuSymbol.ARTICLE) { go("diagnostics") }
                        SettingsToggleRow(
                            title = tr("终端光标拖尾", "Terminal cursor trail"),
                            symbol = MenuSymbol.CURSOR_TRAIL,
                            detail = "",
                            checked = cursorTrailEnabled,
                        ) {
                            val next = !cursorTrailEnabled
                            com.termux.view.TerminalCursorTrailPrefs.setEnabled(context, next)
                            cursorTrailEnabled = next
                        }
                        SettingsToggleRow(
                            title = tr("终端紧凑快捷键栏", "Compact terminal keys"),
                            symbol = MenuSymbol.KEYBOARD,
                            detail = "",
                            checked = compactKeysEnabled,
                        ) {
                            val next = !compactKeysEnabled
                            com.termux.view.TerminalExtraKeysPrefs.setCompact(context, next)
                            compactKeysEnabled = next
                        }
                        CompositionLocalProvider(LocalHapticFeedback provides silentHaptic) {
                            SettingsToggleRow(
                                title = tr("震动反馈", "Haptic feedback"),
                                symbol = MenuSymbol.VIBRATE,
                                detail = "",
                                checked = hapticsEnabled,
                            ) {
                                val next = !hapticsEnabled
                                setLumaHapticsEnabled(context, next)
                                hapticsEnabled = next
                                if (next) realHaptic.tick()
                            }
                        }
                    } else if (page == "environment" && hasEnvironmentSettings) {
                        EnvironmentSettingsContent(environmentAccess)
                    } else if (page == "diagnostics") {
                        DiagnosticsSettingsContent(diagnosticsAccess)
                    } else {
                        CliCatalog.visibleSortedIds.forEach { cli ->
                            ProviderSettingsRow(cli, checked = cli in enabledClis) { onToggleCli(cli, it) }
                        }
                    }
                }
            }
        }
    }
}

internal fun requestQuestionCaption(header: String, prompt: String): Pair<String, String> {
    fun normalize(value: String) = value.trim().replace(Regex("^\\d+\\s*[.、:：)）]\\s*"), "").replace(Regex("\\s+"), " ").trim()
    val h = header.trim()
    val p = prompt.trim()
    return when {
        h.isEmpty() -> "" to p
        p.isEmpty() || normalize(h) == normalize(p) -> h to ""
        else -> h to p
    }
}
