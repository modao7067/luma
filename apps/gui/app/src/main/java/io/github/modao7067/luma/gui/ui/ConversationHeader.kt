package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.tr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import io.github.modao7067.luma.gui.runtime.NativeCliRuntimePolicy
import io.github.modao7067.luma.gui.session.*

internal data class ConversationHeaderState(
    val hasSession: Boolean,
    val sessionId: String? = null,
    val title: String? = null,
    val environment: String = "",
    val cwd: String = "/workspace",
    val model: String = "",
    val modelLabel: String = "",
    val cli: String = "Codex",
    val effort: String = "",
    val connected: Boolean = false,
    val connection: String = tr("未连接", "Disconnected"),
    val isRunning: Boolean = false,
    val hasStartedChat: Boolean = false,
    val canOpenTui: Boolean = false,
    val cliServiceUpdateRequired: Boolean = false,
    val cliServiceUpdateAvailable: Boolean = false,
    val cliServiceUpdateImpact: String = "",
    val metrics: List<Metric> = emptyList(),
    val blankCli: String = "Codex",
    val effectiveError: String? = null,
    val showErrorDot: Boolean = false,
    val hasDismissError: Boolean = false,
    val previewDashboard: Boolean = false,
    val previewMore: Boolean = false,
)

internal fun conversationHeaderState(
    view: SessionView?,
    blankCli: String = "Codex",
    hasError: Boolean = view?.error != null,
    errorText: String? = null,
    hasDismissError: Boolean = false,
    previewDashboard: Boolean = false,
    previewMore: Boolean = false,
): ConversationHeaderState {
    val effectiveError = errorText?.takeIf { it.isNotBlank() } ?: view?.error?.takeIf { it.isNotBlank() }
    val summary = view?.summary
    val hasStartedChat = view != null && !view.workspaceMutable && (
        view.messages.isNotEmpty() ||
            view.activeTurnId != null ||
            view.queue.isNotEmpty() ||
            view.subAgents.isNotEmpty() ||
            view.preparingFirstSend ||
            view.sending ||
            !summary?.threadId.isNullOrBlank()
        )
    return ConversationHeaderState(
        hasSession = view != null,
        sessionId = summary?.id,
        title = summary?.title,
        environment = summary?.environment.orEmpty(),
        cwd = summary?.cwd ?: DEFAULT_WORKSPACE,
        model = summary?.model.orEmpty(),
        modelLabel = summary?.modelLabel.orEmpty(),
        cli = summary?.cli ?: blankCli,
        effort = view?.effort.orEmpty(),
        connected = view?.connected == true,
        connection = view?.connection.orEmpty(),
        isRunning = view?.activeTurnId != null,
        hasStartedChat = hasStartedChat,
        canOpenTui = view?.canOpenTui == true,
        cliServiceUpdateRequired = view?.cliServiceUpdateRequired == true,
        cliServiceUpdateAvailable = view?.cliServiceUpdateAvailable == true,
        cliServiceUpdateImpact = view?.cliServiceUpdateImpact.orEmpty(),
        metrics = view?.metrics.orEmpty(),
        blankCli = blankCli,
        effectiveError = effectiveError,
        showErrorDot = hasError || effectiveError != null,
        hasDismissError = hasDismissError,
        previewDashboard = previewDashboard,
        previewMore = previewMore,
    )
}

@Composable
internal fun ConversationHeader(
    view: SessionView?,
    actions: CockpitActions,
    onDrawer: () -> Unit,
    onNew: () -> Unit,
    onTerminal: () -> Unit = { actions.openShell(actions.environment, "/workspace") },
    onSettings: () -> Unit = {},
    onUsage: () -> Unit = {},
    previewDashboard: Boolean = false,
    previewMore: Boolean = false,
    blankCli: String = "Codex",
    hasError: Boolean = view?.error != null,
    errorText: String? = null,
    onDismissError: (() -> Unit)? = null,
) {
    val header = conversationHeaderState(
        view = view,
        blankCli = blankCli,
        hasError = hasError,
        errorText = errorText,
        hasDismissError = onDismissError != null,
        previewDashboard = previewDashboard,
        previewMore = previewMore,
    )
    ConversationHeader(
        header = header,
        actions = actions,
        onDrawer = onDrawer,
        onNew = onNew,
        onTerminal = onTerminal,
        onSettings = onSettings,
        onUsage = onUsage,
        onDismissError = onDismissError,
    )
}

@Composable
internal fun ConversationHeader(
    header: ConversationHeaderState,
    actions: CockpitActions,
    onDrawer: () -> Unit,
    onNew: () -> Unit,
    onTerminal: () -> Unit = { actions.openShell(actions.environment, "/workspace") },
    onSettings: () -> Unit = {},
    onUsage: () -> Unit = {},
    onDismissError: (() -> Unit)? = null,
) {
    val normalized = if (header.hasDismissError == (onDismissError != null)) header else header.copy(hasDismissError = onDismissError != null)
    val cached = remember { arrayOfNulls<ConversationHeaderState>(1) }
    val stableHeader = cached[0]?.takeIf { it == normalized } ?: normalized.also { cached[0] = it }
    val latestDrawer = rememberUpdatedState(onDrawer)
    val latestNew = rememberUpdatedState(onNew)
    val latestTerminal = rememberUpdatedState(onTerminal)
    val latestSettings = rememberUpdatedState(onSettings)
    val latestUsage = rememberUpdatedState(onUsage)
    val latestDismissError = rememberUpdatedState(onDismissError)
    val stableDrawer = remember { { latestDrawer.value() } }
    val stableNew = remember { { latestNew.value() } }
    val stableTerminal = remember { { latestTerminal.value() } }
    val stableSettings = remember { { latestSettings.value() } }
    val stableUsage = remember { { latestUsage.value() } }
    val stableDismissError = remember { { latestDismissError.value?.invoke(); Unit } }
    ConversationHeaderContent(
        header = stableHeader,
        actions = actions,
        onDrawer = stableDrawer,
        onNew = stableNew,
        onTerminal = stableTerminal,
        onSettings = stableSettings,
        onUsage = stableUsage,
        onDismissError = stableDismissError,
    )
}

@Composable
private fun ConversationHeaderContent(
    header: ConversationHeaderState,
    actions: CockpitActions,
    onDrawer: () -> Unit,
    onNew: () -> Unit,
    onTerminal: () -> Unit,
    onSettings: () -> Unit,
    onUsage: () -> Unit,
    onDismissError: () -> Unit,
) {
    val effectiveError = header.effectiveError
    val showErrorDot = header.showErrorDot
    val chromeHeight = FloatingChromeSize
    val chromeRadius = FloatingChromeRadius
    var more by remember { mutableStateOf(header.previewMore) }
    var dashboard by remember { mutableStateOf(header.previewDashboard) }
    var renaming by remember(header.sessionId) { mutableStateOf(false) }
    var bridgeUpdateConfirm by remember(header.sessionId) { mutableStateOf(false) }
    val bridgeUpdateOffered = header.hasSession && (header.cliServiceUpdateRequired || header.cliServiceUpdateAvailable)
    if (!bridgeUpdateOffered && bridgeUpdateConfirm) {
        SideEffect { bridgeUpdateConfirm = false }
    }
    val colors = MaterialTheme.colorScheme
    val drawerElastic = rememberElasticPress()
    val dashboardAnchor = rememberMorphAnchor()
    val dashboardElastic = rememberElasticPress()
    val moreAnchor = rememberMorphAnchor()
    val moreElastic = rememberElasticPress()
    val drawerOpen = LocalDrawerOpen.current
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LiquidGlass(
            Modifier
                .size(chromeHeight)
                .liquidClickable(blockDrawerSwipe = false, press = drawerElastic, onClick = onDrawer)
                .semantics { contentDescription = tr("打开会话侧边栏", "Open session sidebar") },
            cornerRadius = chromeRadius,
            press = drawerElastic,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(Modifier.glyphPulse(drawerOpen)) {
                    HeaderGlyph(false)
                }
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .morphAnchor(dashboardAnchor, enabled = true, elastic = dashboardElastic, onOpen = {
                        dashboard = true
                        if (header.connected) actions.refreshDashboard()
                    })
                    .semantics { contentDescription = tr("会话 Dashboard", "Session dashboard") },
            ) {
            LiquidGlass(
                Modifier
                    .fillMaxWidth()
                    .height(chromeHeight),
                cornerRadius = chromeRadius,
                press = dashboardElastic,
            ) {
                Row(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                        Text(
                            header.title?.let { if (it == "未命名会话" || it == "Untitled session") tr("未命名会话", "Untitled session") else it } ?: tr("新会话", "New session"),
                            style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp, lineHeight = 20.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = if (header.hasSession && header.hasStartedChat) {
                            workspaceDisplayName(header.cwd)
                        } else {
                            modelEffortLabel(
                                if (header.hasSession) header.modelLabel.ifBlank { header.model } else "",
                                header.effort,
                            ).ifBlank { cliDisplayLabel(if (header.hasSession) header.cli else header.blankCli) }
                        }
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 14.sp),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (header.hasSession || showErrorDot) {
                        val dotState = when {
                            showErrorDot -> 3
                            header.isRunning -> 2
                            header.connected -> 1
                            else -> 0
                        }
                        val dotColor = when (dotState) {
                            3 -> Color(0xFFEF4444)
                            2 -> colors.primary
                            1 -> colors.tertiary
                            else -> colors.outline
                        }
                        Box(
                            Modifier
                                .padding(start = 8.dp)
                                .glyphPulse(dotState)
                                .size(7.dp)
                                .background(dotColor, CircleShape)
                                .semantics { stateDescription = if (showErrorDot) tr("连接异常", "Connection error") else if (header.connected) tr("已连接", "Connected") else tr("连接中", "Connecting") },
                        )
                    }
                }
            }
            }
            MorphMenu(dashboard, { dashboard = false }, dashboardAnchor, width = 300.dp, placement = MorphPlacement.Center) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Dashboard", style = MaterialTheme.typography.titleMedium)
                    if (header.hasSession) {
                        Surface(
                            color = if (header.connected) colors.secondaryContainer.copy(alpha = 0.7f) else colors.surfaceContainerHighest,
                            shape = LumaCardShape(10.dp),
                        ) {
                            Text(
                                header.connection,
                                Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (header.connected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (effectiveError != null) {
                    val dangerColor = Color(0xFFEF4444)
                    Surface(
                        color = dangerColor.copy(alpha = 0.12f),
                        border = BorderStroke(0.5.dp, dangerColor.copy(alpha = 0.32f)),
                        shape = LumaCardShape(22.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Column(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                effectiveError,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 160.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                            if (header.hasDismissError) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = {
                                            onDismissError()
                                            if (!header.hasSession) dashboard = false
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                        modifier = Modifier.height(30.dp),
                                        colors = ButtonDefaults.textButtonColors(contentColor = dangerColor),
                                    ) {
                                        Text(
                                            tr("忽略", "Dismiss"),
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (header.hasSession) {
                    val visibleMetrics = dashboardMetrics(header.metrics)
                    Surface(
                        color = colors.surfaceContainer.copy(alpha = 0.55f),
                        shape = LumaCardShape(22.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Column(
                            Modifier.heightIn(max = 240.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(tr("工作区", "Workspace"), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                Text(
                                    header.cwd,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                    maxLines = 2,
                                    overflow = TextOverflow.MiddleEllipsis,
                                )
                            }
                            visibleMetrics.forEach { metric ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(metric.label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                    Text(metric.value, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
                                }
                            }
                        }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.outlineVariant.copy(alpha = 0.4f))
                    ActionMenuItem(tr("刷新", "Reconnect"), MenuSymbol.REFRESH, iconContainer = true, onClick = actions::reconnect)
                }
                ActionMenuItem(tr("终端", "Terminal"), MenuSymbol.TERMINAL, iconContainer = true, enabled = header.canOpenTui, onClick = { dashboard = false; actions.openTui() })
            }
        }
        Box {
            Box(
                Modifier
                    .morphAnchor(moreAnchor, enabled = true, elastic = moreElastic, onOpen = { more = true })
                    .semantics { contentDescription = tr("更多", "More") },
            ) {
                LiquidGlass(Modifier.size(chromeHeight), cornerRadius = chromeRadius, press = moreElastic) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.glyphPulse(bridgeUpdateOffered)) {
                            HeaderGlyph(true)
                        }
                    }
                }
            }
            MorphMenu(
                more,
                { more = false },
                moreAnchor,
                width = if (bridgeUpdateOffered) 224.dp else 180.dp,
                placement = MorphPlacement.End,
            ) {
                if (bridgeUpdateOffered) {
                    ActionMenuItem(tr("更新CLI桥服务", "Update CLI bridge"), MenuSymbol.REFRESH, warning = true, iconContainer = true,
                        description = if (header.cliServiceUpdateRequired) tr("CLI 桥需要更新", "CLI bridge update required") else tr("可选 · 新版 CLI 桥可用", "Optional · Newer CLI bridge available"),
                        onClick = { more = false; bridgeUpdateConfirm = true })
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                ActionMenuItem(tr("重命名", "Rename"), MenuSymbol.EDIT, iconContainer = true, enabled = header.hasSession, onClick = { more = false; renaming = true })
                ActionMenuItem(tr("终端", "Terminal"), MenuSymbol.TERMINAL, iconContainer = true, enabled = true, onClick = { more = false; onTerminal() })
                ActionMenuItem(tr("浏览器", "Browser"), MenuSymbol.BROWSER, iconContainer = true, enabled = header.hasSession, onClick = { more = false; actions.openBrowser() })
                ActionMenuItem(tr("文件", "Files"), MenuSymbol.FOLDER, iconContainer = true, enabled = header.hasSession, onClick = { more = false; actions.browseFiles(header.cwd) })
                ActionMenuItem(tr("用量", "Usage"), MenuSymbol.SPEED, iconContainer = true, enabled = true, onClick = { more = false; onUsage() })
                ActionMenuItem(tr("设置", "Settings"), MenuSymbol.SETTINGS, iconContainer = true, enabled = true, onClick = { more = false; onSettings() })
                HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.outlineVariant.copy(alpha = 0.4f))
                ActionMenuItem(tr("新建会话", "New session"), MenuSymbol.NEW_CHAT, iconContainer = true, enabled = true, onClick = { more = false; onNew() })
            }
        }
    }
    if (bridgeUpdateConfirm && bridgeUpdateOffered) {
        AlertDialog(
            onDismissRequest = { bridgeUpdateConfirm = false },
            title = { Text(tr("更新CLI桥服务", "Update CLI bridge service")) },
            text = {
                val window = (LocalView.current.parent as? DialogWindowProvider)?.window
                ActionWindowPolicy(window, enabled = true, filterImeInsets = true)
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(NativeCliRuntimePolicy.restartWarning)
                    if (header.cliServiceUpdateImpact.isNotBlank()) Text(header.cliServiceUpdateImpact)
                }
            },
            confirmButton = {
                TextButton(onClick = { bridgeUpdateConfirm = false; actions.restartCliBridge() }) {
                    Text(tr("停止并更新CLI桥", "Stop & update CLI bridge"))
                }
            },
            dismissButton = { TextButton(onClick = { bridgeUpdateConfirm = false }) { Text(tr("取消", "Cancel")) } },
        )
    }
    if (renaming && header.hasSession && header.sessionId != null) {
        SessionRenameDialog(
            SessionSummary(
                id = header.sessionId,
                title = header.title.orEmpty(),
                environment = header.environment,
                cwd = header.cwd,
                model = header.model,
                cli = header.cli,
                modelLabel = header.modelLabel,
            ),
            actions::renameSession,
            onDismiss = { renaming = false },
        )
    }
}

private val HeaderGlyphFractions = floatArrayOf(0.24f, 0.5f, 0.76f)

@Composable
private fun HeaderGlyph(more: Boolean) {
    val color = LocalContentColor.current
    Canvas(Modifier.size(20.dp)) {
        val stroke = 1.9.dp.toPx()
        for (index in HeaderGlyphFractions.indices) {
            val fraction = HeaderGlyphFractions[index]
            if (more) {
                drawCircle(color, radius = 1.65.dp.toPx(), center = Offset(size.width / 2f, size.height * fraction))
            } else {
                val endPadding = if (index == 1) 4.dp.toPx() else 2.5.dp.toPx()
                drawLine(
                    color,
                    Offset(2.5.dp.toPx(), size.height * fraction),
                    Offset(size.width - endPadding, size.height * fraction),
                    stroke,
                    StrokeCap.Round,
                )
            }
        }
    }
}
