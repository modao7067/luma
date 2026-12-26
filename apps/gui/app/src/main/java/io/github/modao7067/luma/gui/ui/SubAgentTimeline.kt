package io.github.modao7067.luma.gui.ui

import androidx.compose.ui.platform.LocalHapticFeedback

import io.github.modao7067.luma.gui.i18n.tr

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import io.github.modao7067.luma.gui.session.CockpitActions
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.SubAgentDetailView
import io.github.modao7067.luma.gui.session.SubAgentState
import io.github.modao7067.luma.gui.ui.thirdparty.miuix.LocalOverScrollState
import io.github.modao7067.luma.gui.ui.thirdparty.miuix.overScrollVertical

internal fun subAgentStatus(status: String) = when (status) {
    "pending" -> tr("等待中", "Pending")
    "running" -> tr("进行中", "Running")
    "succeeded" -> tr("已完成", "Done")
    "failed" -> tr("失败", "Failed")
    "cancelled" -> tr("已取消", "Cancelled")
    "closed" -> tr("已关闭", "Closed")
    else -> tr("状态待确认", "Pending")
}

internal fun subAgentTitle(agent: SubAgentState): String = agent.name.ifBlank {
    if (agent.id.length > 20) tr("子代理 · ${agent.id.takeLast(8)}", "Sub-agent · ${agent.id.takeLast(8)}") else agent.id
}

internal fun subAgentProcessItem(agent: SubAgentState): ConversationItem {
    val startMs = agent.messages.firstOrNull { it.timestampMs > 0L }?.timestampMs ?: 0L
    val endMs = if (subAgentIsHistorical(agent.status)) {
        agent.messages.maxOfOrNull { maxOf(it.completedAtMs, it.timestampMs) } ?: 0L
    } else {
        0L
    }
    return ConversationItem(
        "subagent:${agent.id}", "tool",
        text = subAgentTitle(agent),
        detail = agent.detail, input = agent.task, kind = "subAgent", outcome = agent.status,
        status = subAgentStatus(agent.status), toolName = agent.role, toolKind = agent.id, turnId = agent.turnId,
        timestampMs = startMs, completedAtMs = endMs,
    )
}

@Composable
internal fun SubAgentGroup(agents: List<SubAgentState>, initiallyExpanded: Boolean = false,
                          initiallyOpenItem: String? = null, animateInitialArrival: Boolean = false, previewGroupFraction: Float? = null) {
    ProcessGroup(agents.map(::subAgentProcessItem), initiallyExpanded = initiallyExpanded,
        initiallyOpenItem = initiallyOpenItem?.let { "subagent:$it" },
        animateInitialArrival = animateInitialArrival, previewGroupFraction = previewGroupFraction)
}

@Composable
internal fun SubAgentEntry(
    item: ConversationItem,
    initiallyExpanded: Boolean,
    previewDetailFraction: Float?,
    expandedOverride: Boolean? = null,
    onToggle: (() -> Unit)? = null,
) {
    var localExpanded by rememberSaveable(item.id) { mutableStateOf(initiallyExpanded) }
    val expanded = expandedOverride ?: localExpanded
    val colors = MaterialTheme.colorScheme
    val palette = remember(colors) { processRowPalette(colors) }
    val running = item.outcome == "running" || item.outcome == "pending"
    val failed = item.outcome == "failed"
    val labelColor = if (failed) palette.error else palette.emphasis
    val contextColor = if (failed) palette.error.copy(alpha = 0.82f) else palette.text
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val anchorHost = LocalConversationViewportAnchor.current
    val haptic = LocalHapticFeedback.current
    val headerCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    DisposableEffect(Unit) {
        onDispose { headerCoords[0] = null }
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .onGloballyPositioned { headerCoords[0] = it }
                .clip(RoundedCornerShape(8.dp))
                .blockHorizontalPageSwipe(allowVerticalScroll = true)
                .clickable {
                    haptic.tick()
                    onManualLayoutToggle?.invoke()
                    if (onToggle != null) onToggle() else localExpanded = !localExpanded
                }
                .semantics {
                    this[ProcessRowIconKey] = MenuSymbol.MODEL
                    this[ProcessRowTintKey] = labelColor
                    stateDescription = "${item.status} · ${if (expanded) tr("收起子代理详情", "Collapse sub-agent details") else tr("展开子代理详情", "Expand sub-agent details")}"
                }
                .processRowShimmer(active = running, shimmerPeak = palette.shimmerPeak)
                .padding(horizontal = 4.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CompositionLocalProvider(LocalContentColor provides labelColor) {
                MenuIcon(MenuSymbol.MODEL, size = 16.dp)
            }
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    item.text,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = labelColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.toolName.isNotBlank() && !item.toolName.equals(item.text, ignoreCase = true)) {
                    Text(
                        item.toolName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = contextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        ProcessDetailReveal(expanded, previewFraction = previewDetailFraction) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
            ) {
                SubAgentDetails(
                    task = item.input,
                    detail = item.detail,
                    status = item.outcome,
                    id = item.toolKind,
                    bodyTapEnabled = expanded,
                    onCollapse = { inlineFolds ->
                        collapseProcessBody(anchorHost, onManualLayoutToggle, headerCoords, inlineFolds) {
                            if (onToggle != null) onToggle() else localExpanded = !localExpanded
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun FoldedSubAgentMarkdown(
    text: String,
    foldKey: String,
    cardColors: ProcessCardColors,
    viewerTitle: String,
    leadingIcon: MenuSymbol? = null,
    leadingIconTint: Color = cardColors.primaryText,
    inlineFolds: MutableList<ProcessInlineFoldEntry>? = null,
) {
    val fold = remember(text) { computeProcessTextFold(text) }
    var expanded by rememberSaveable(foldKey) { mutableStateOf(false) }
    val canExpandInline = fold.truncated && !fold.exceedsInlineLimit
    val latestInlineExpanded by rememberUpdatedState(canExpandInline && expanded)
    if (inlineFolds != null) {
        DisposableEffect(inlineFolds, foldKey) {
            val entry = ProcessInlineFoldEntry(
                isExpanded = { latestInlineExpanded },
                collapse = { expanded = false },
            )
            inlineFolds.add(entry)
            onDispose { inlineFolds.remove(entry) }
        }
    }
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val viewerActions = LocalProcessViewerActions.current

    Column(Modifier.fillMaxWidth()) {
        ProcessFoldHeightContainer(expanded = canExpandInline && expanded) { showFullContent ->
            val displayedText = if (!fold.truncated || showFullContent) text else fold.foldedText
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (leadingIcon != null) {
                    Box(Modifier.padding(top = 3.dp)) {
                        CompositionLocalProvider(LocalContentColor provides leadingIconTint) {
                            MenuIcon(leadingIcon, size = 14.dp)
                        }
                    }
                }
                Box(Modifier.weight(1f)) {
                    NativeMarkdown(displayedText)
                }
            }
        }
        if (fold.truncated) {
            if (!fold.exceedsInlineLimit) {
                ProcessCardFooterButton(
                    label = if (expanded) {
                        tr("收起", "Collapse")
                    } else {
                        tr("显示全部 ${fold.totalLines} 行", "Show all ${fold.totalLines} lines")
                    },
                    tint = cardColors.secondaryText,
                    dividerColor = cardColors.divider,
                    modifier = Modifier.testTag("subagent-fold-toggle"),
                    onClick = {
                        onManualLayoutToggle?.invoke()
                        expanded = !expanded
                    },
                )
            } else {
                ProcessCardFooterButton(
                    label = tr(
                        "在查看器中查看全部 ${fold.totalLines} 行",
                        "View all ${fold.totalLines} lines in viewer",
                    ),
                    tint = cardColors.linkText,
                    dividerColor = cardColors.divider,
                    background = cardColors.footerSurface,
                    icon = MenuSymbol.OPEN_EXTERNAL,
                    trailingChevron = true,
                    modifier = Modifier.testTag("subagent-fold-open-viewer"),
                    onClick = {
                        viewerActions?.previewTextContent(
                            title = viewerTitle,
                            subtitle = "",
                            text = text,
                            languageHint = "md",
                        )
                    },
                )
            }
        }
    }
}

@Composable
internal fun SubAgentDetails(
    task: String,
    detail: String,
    status: String,
    id: String,
    bodyTapEnabled: Boolean = false,
    onCollapse: (List<ProcessInlineFoldEntry>) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val cardColors = remember(colors) { processCardColors(colors) }
    val hasTask = task.isNotBlank()
    val hasDetail = detail.isNotBlank()
    val failed = status == "failed"
    val outputBg = if (failed) cardColors.errorOutputSurface else cardColors.outputSurface
    val inlineFolds = remember(id) { ArrayList<ProcessInlineFoldEntry>() }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (hasTask) cardColors.inputSurface else outputBg,
        border = BorderStroke(0.5.dp, cardColors.border),
        modifier = Modifier
            .fillMaxWidth()
            .tapToCollapseToolBody(enabled = bodyTapEnabled) { onCollapse(inlineFolds) }
            .testTag("subagent-detail-card"),
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (hasTask) {
                Box(Modifier.fillMaxWidth().background(cardColors.inputSurface)) {
                    FoldedSubAgentMarkdown(
                        text = task,
                        foldKey = "subagent:$id:task",
                        cardColors = cardColors,
                        viewerTitle = tr("任务", "Task"),
                        inlineFolds = inlineFolds,
                    )
                }
            }
            if (hasTask && hasDetail) {
                HorizontalDivider(thickness = 0.5.dp, color = cardColors.divider)
            }
            if (hasDetail) {
                Box(Modifier.fillMaxWidth().background(outputBg)) {
                    FoldedSubAgentMarkdown(
                        text = detail,
                        foldKey = "subagent:$id:detail",
                        cardColors = cardColors,
                        viewerTitle = if (failed) tr("错误", "Error") else tr("结果", "Result"),
                        leadingIcon = if (failed) MenuSymbol.WARNING else null,
                        leadingIconTint = cardColors.errorText,
                        inlineFolds = inlineFolds,
                    )
                }
            } else if (!hasTask) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(outputBg)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (failed) {
                        CompositionLocalProvider(LocalContentColor provides cardColors.errorText) {
                            MenuIcon(MenuSymbol.WARNING, size = 14.dp)
                        }
                    }
                    Text(
                        subAgentStatus(status),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failed) cardColors.errorText else cardColors.secondaryText,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SubAgentDetailHeader(
    detail: SubAgentDetailView,
    onBack: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val statusLabel = subAgentStatus(detail.agent.status)
    DetailPageHeader(
        title = subAgentTitle(detail.agent),
        subtitle = modelEffortLabel(detail.modelLabel, detail.effort),
        backLabel = tr("返回父会话", "Back to parent session"),
        onBack = onBack,
    ) {
        LiquidGlass(
            Modifier
                .size(FloatingChromeSize)
                .semantics {
                    contentDescription = statusLabel
                    stateDescription = statusLabel
                },
            cornerRadius = FloatingChromeRadius,
        ) {
            val dotColor = when (detail.agent.status) {
                "failed" -> colors.error
                "running", "pending" -> colors.primary
                "succeeded" -> colors.tertiary
                else -> colors.outline
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .glyphPulse(detail.agent.status)
                        .size(8.dp)
                        .background(dotColor, CircleShape),
                )
            }
        }
    }
}

@Composable
internal fun SubAgentDetailScreen(
    detail: SubAgentDetailView,
    cli: String,
    actions: CockpitActions,
    onBack: () -> Unit,
) = ConversationTypography {
    val identity = remember(detail.parentSessionId, detail.agent.id) {
        subAgentIdentityKey(detail.parentSessionId, detail.agent.id)
    }
    val subAgentTurnActive = !detail.loading && (detail.agent.status == "running" || detail.agent.status == "pending")
    val rows = remember(detail.messages, subAgentTurnActive, detail.agent.detail) {
        val summaryText = detail.agent.detail.trim()
        val hasTrailingSummary = summaryText.isNotBlank() && detail.messages.lastOrNull()?.text?.trim() != summaryText
        val base = conversationRows(detail.messages)
        val tail = base.lastOrNull()
        if (subAgentTurnActive && !hasTrailingSummary &&
            (tail == null || (!tail.process && tail.entries.firstOrNull()?.role == "user"))
        ) {
            base + ConversationRow("process:turn-open:${tail?.id ?: "root"}", emptyList())
        } else {
            base
        }
    }
    val openProcessRowId = if (subAgentTurnActive) rows.lastOrNull()?.takeIf { it.process }?.id else null
    val nativeProcessDurations = remember(rows, openProcessRowId) {
        buildMap<String, Long> {
            rows.forEachIndexed { idx, r ->
                if (r.process) {
                    nativeProcessGroupDurationMs(rows, idx, turnOpen = r.id == openProcessRowId)?.let { put(r.id, it) }
                }
            }
        }
    }
    val anchoring = rememberConversationRowAnchoring(identity, rows, detail.loading, heightKeyPrefix = "$identity:", openProcessRowId = openProcessRowId, cli = cli)
    val list = anchoring.list
    val tailFollow = anchoring.tailFollow
    val arrivingRowIds = anchoring.arrivingRowIds
    val rowHeights = anchoring.rowHeights
    val measuredRowHeights = anchoring.measuredRowHeights
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val task = detail.agent.task.trim()
    val showTask = task.isNotBlank() && detail.messages.firstOrNull()?.let { it.role == "user" && it.text.trim() == task } != true
    val summary = detail.agent.detail.trim()
    val showSummary = summary.isNotBlank() && detail.messages.lastOrNull()?.text?.trim() != summary
    val parentMediaContext = LocalMediaContext.current
    val processViewerActions = rememberProcessViewerActions(actions)
    val turnLayoutReaders = remember(identity) { ObservableReaderSet<() -> Any?>() }
    val turnAnimatingReaders = remember(identity) { ObservableReaderSet<() -> Boolean>() }
    val listWindowBoundsY = remember(identity) { FloatArray(2) }
    var lazyViewportHeightPx by rememberSaveable(identity) { mutableIntStateOf(0) }
    val isListScrolling = list.isScrollInProgress
    LaunchedEffect(tailFollow, turnAnimatingReaders) {
        snapshotFlow {
            turnAnimatingReaders.revision
            turnAnimatingReaders.any { it.invoke() }
        }.collect { animating ->
            if (tailFollow.anyRevealAnimating != animating) {
                tailFollow.anyRevealAnimating = animating
            }
        }
    }
    val subAgentTurnHolder = rememberInspectionTurnActiveHolder(subAgentTurnActive)
    CompositionLocalProvider(
        LocalInspectionTurnActive provides subAgentTurnActive,
        LocalInspectionTurnActiveHolder provides subAgentTurnHolder,
        LocalMediaContext provides MediaContext(detail.parentSessionId, detail.cwd.ifBlank { parentMediaContext.cwd.orEmpty() }),
        LocalProcessViewerActions provides processViewerActions,
        LocalConversationScrolling provides isListScrolling,
        LocalOverScrollState provides tailFollow.overscrollState,
        LocalManualLayoutToggle provides tailFollow::notifyManualLayoutToggle,
        LocalTurnLayoutReaders provides turnLayoutReaders,
        LocalTurnAnimatingReaders provides turnAnimatingReaders,
    ) {
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        LiquidScaffold(
            floatingBottomClearance = floatingConversationClearance(false),
            wrapTop = false,
            wrapBottom = false,
            topBar = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubAgentDetailHeader(detail, onBack)
                    if (detail.loading) {
                        LinearProgressIndicator(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp)
                                .height(2.dp)
                                .clip(LumaCardShape(2.dp)),
                        )
                    }
                }
            },
            bottomBar = {},
            overlay = { padding ->
                ConversationScrollOverlay(
                    visible = !tailFollow.atTail,
                    padding = padding,
                    onJump = { scope.launch { tailFollow.jumpToTail(list) } },
                )
            },
        ) { padding ->
            val topPadPx = with(density) { padding.calculateTopPadding().roundToPx() }
            val bottomPadPx = with(density) { padding.calculateBottomPadding().roundToPx() }
            val usableViewportPx = (lazyViewportHeightPx - topPadPx - bottomPadPx).coerceAtLeast(0)
            val latestTopPadPx by rememberUpdatedState(topPadPx)
            val latestBottomPadPx by rememberUpdatedState(bottomPadPx)
            val viewportAnchorHost = remember(list, tailFollow, scope, identity, density) {
                ConversationViewportAnchorHost(
                    list = list,
                    tailFollow = tailFollow,
                    scope = scope,
                    viewportTopWindowY = { listWindowBoundsY[0] + latestTopPadPx },
                    viewportBottomWindowY = { listWindowBoundsY[1] - latestBottomPadPx },
                    topChromeGapPx = with(density) { FloatingChromeTopContentGap.roundToPx() },
                )
            }
            val currentItemKeys = remember(rows, anchoring, showTask, showSummary, identity) {
                HashSet<String>(rows.size * 2 + 4).apply {
                    if (showTask) add("subagent-task:$identity")
                    rows.forEach { add(anchoring.key(it.id)) }
                    if (showSummary) add("subagent-summary:$identity")
                }
            }
            measuredRowHeights.keys.retainAll(currentItemKeys)
            @Composable
            fun MeasuredSubAgentItem(itemKey: String, isTrailing: Boolean, content: @Composable () -> Unit) {
                Box(
                    Modifier.layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints.copy(minHeight = 0))
                        val prevMeasured = measuredRowHeights.put(itemKey, placeable.height)
                        if (prevMeasured == null && (tailFollow.anyRevealAnimating || tailFollow.collapseSettling || tailFollow.collapseHoldPx > 0)) {
                            tailFollow.heldTotalPx += placeable.height
                        }
                        val extraBottomPx = if (isTrailing && usableViewportPx > 0) {
                            tailFollow.manualLayoutPulse.intValue
                            turnLayoutReaders.revision
                            turnAnimatingReaders.revision
                            turnLayoutReaders.forEach { it.invoke() }
                            val currentlyAnimating = turnAnimatingReaders.any { it.invoke() }
                            val wasAnimating = tailFollow.anyRevealAnimating
                            tailFollow.readingSpaceActive = false
                            val naturalTotalPx = measuredRowHeights.values.sum()
                            val holdPx = when {
                                currentlyAnimating -> {
                                    if (tailFollow.heldTotalPx < naturalTotalPx) {
                                        tailFollow.heldTotalPx = naturalTotalPx
                                    }
                                    val computedHold = (tailFollow.heldTotalPx - naturalTotalPx).coerceAtLeast(0)
                                    if (tailFollow.collapseHoldPx != computedHold) {
                                        tailFollow.collapseHoldPx = computedHold
                                    }
                                    computedHold
                                }
                                wasAnimating && tailFollow.heldTotalPx > naturalTotalPx -> {
                                    val computedHold = (tailFollow.heldTotalPx - naturalTotalPx).coerceAtLeast(0)
                                    if (tailFollow.collapseHoldPx != computedHold) {
                                        tailFollow.collapseHoldPx = computedHold
                                    }
                                    computedHold
                                }
                                tailFollow.collapseSettling || tailFollow.collapseHoldPx > 0 -> {
                                    val prevNatural = (tailFollow.heldTotalPx - tailFollow.collapseHoldPx).coerceAtLeast(0)
                                    val growth = (naturalTotalPx - prevNatural).coerceAtLeast(0)
                                    val adjustedHold = (tailFollow.collapseHoldPx - growth).coerceAtLeast(0)
                                    if (tailFollow.collapseHoldPx != adjustedHold) {
                                        tailFollow.collapseHoldPx = adjustedHold
                                    }
                                    tailFollow.heldTotalPx = naturalTotalPx + adjustedHold
                                    adjustedHold
                                }
                                else -> {
                                    tailFollow.heldTotalPx = naturalTotalPx
                                    0
                                }
                            }
                            if (tailFollow.anyRevealAnimating != currentlyAnimating) {
                                tailFollow.anyRevealAnimating = currentlyAnimating
                            }
                            holdPx
                        } else {
                            if (!isTrailing && !tailFollow.anyRevealAnimating && !tailFollow.collapseSettling && tailFollow.collapseHoldPx == 0) {
                                tailFollow.heldTotalPx = measuredRowHeights.values.sum()
                            }
                            0
                        }
                        if (isTrailing) {
                            tailFollow.readingSpaceBottomPx = extraBottomPx
                        }
                        val totalHeight = (placeable.height + extraBottomPx).coerceIn(constraints.minHeight, constraints.maxHeight)
                        layout(placeable.width, totalHeight) {
                            placeable.placeRelative(0, 0)
                        }
                    },
                ) {
                    content()
                }
            }
            CompositionLocalProvider(LocalConversationViewportAnchor provides viewportAnchorHost) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { coords ->
                            if (coords.isAttached) {
                                val topY = coords.positionInWindow().y
                                listWindowBoundsY[0] = topY
                                listWindowBoundsY[1] = topY + coords.size.height
                            }
                        }
                        .onSizeChanged { lazyViewportHeightPx = it.height },
                ) {
                    LazyColumn(
                        state = list,
                        overscrollEffect = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("subagent-detail-list")
                            .nestedScroll(tailFollow.nestedScrollConnection)
                            .overScrollVertical(),
                        contentPadding = PaddingValues(
                            start = 18.dp,
                            end = 18.dp,
                            top = padding.calculateTopPadding(),
                            bottom = padding.calculateBottomPadding(),
                        ),
                        verticalArrangement = Arrangement.Top,
                    ) {
                        if (showTask) {
                            val taskItemKey = "subagent-task:$identity"
                            item(key = taskItemKey) {
                                MeasuredSubAgentItem(itemKey = taskItemKey, isTrailing = rows.isEmpty() && !showSummary) {
                                    SubAgentTaskBlock(identity, task, actions::previewFile)
                                }
                            }
                        }
                        itemsIndexed(rows, key = { _, it -> anchoring.key(it.id) }) { index, row ->
                            val rowKey = anchoring.key(row.id)
                            val topSpacing = if (index > 0 || showTask) 16.dp else 0.dp
                            val animateRowArrival = remember(rowKey) { rowKey in arrivingRowIds }
                            SideEffect { anchoring.markRowComposed(rowKey) }
                            val isTrailing = !showSummary && index == rows.lastIndex
                            MeasuredSubAgentItem(itemKey = rowKey, isTrailing = isTrailing) {
                                if (row.process) {
                                    ConversationProcessRowItem(
                                        identity = identity,
                                        rowKey = rowKey,
                                        animateArrival = animateRowArrival,
                                        topSpacing = topSpacing,
                                        entries = row.entries,
                                        cli = cli,
                                        fallbackDurationMs = nativeProcessDurations[row.id],
                                        turnOpen = row.id == openProcessRowId,
                                        expansionState = anchoring.processExpansionState(rowKey),
                                    )
                                } else {
                                    val entry = row.entries.first()
                                    val animateMessagePop = animateRowArrival && entry.role == "user"
                                    val isAssistantComplete = detail.agent.status != "running" || detail.messages.lastOrNull { it.role == "assistant" }?.id != entry.id
                                    val displayedEntry = entry.copy(delivery = "")
                                    SmoothTailGrowth(
                                        rowId = "$identity:$rowKey",
                                        knownHeights = rowHeights,
                                        animateArrival = animateRowArrival,
                                        animatePop = animateMessagePop,
                                        topSpacing = topSpacing,
                                    ) {
                                        StreamingConversationRowMessage(
                                            identity = "$identity:$rowKey",
                                            entry = displayedEntry,
                                            complete = isAssistantComplete,
                                            actions = actions,
                                            cli = cli,
                                        )
                                    }
                                }
                            }
                        }
                        if (showSummary) {
                            val summaryItemKey = "subagent-summary:$identity"
                            item(key = summaryItemKey) {
                                MeasuredSubAgentItem(itemKey = summaryItemKey, isTrailing = true) {
                                    val topSpacing = if (showTask || rows.isNotEmpty()) 16.dp else 0.dp
                                    val failed = detail.agent.status == "failed"
                                    Column(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(top = topSpacing),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            if (failed) tr("错误", "Error") else tr("结果", "Result"),
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (failed) colors.error else colors.onSurfaceVariant,
                                        )
                                        NativeMarkdown(summary, actions::previewFile)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

}

@Composable
internal fun SubAgentTaskBlock(
    identity: String,
    task: String,
    onFileLink: ((String) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val lines = remember(task) { task.lines() }
    val collapsible = task.length > 220 || lines.size > 5
    var expanded by rememberSaveable(identity, "task-expanded") { mutableStateOf(false) }
    val excerpt = remember(task, collapsible) {
        if (!collapsible) task else safeUtf16Prefix(lines.take(4).joinToString("\n"), 200).trimEnd() + "…"
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                tr("任务", "Task"),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurfaceVariant,
            )
            if (collapsible) {
                val haptic = LocalHapticFeedback.current
                val onManualLayoutToggle = LocalManualLayoutToggle.current
                TextButton(
                    onClick = {
                        haptic.tick()
                        onManualLayoutToggle?.invoke()
                        expanded = !expanded
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp).blockHorizontalPageSwipe(allowVerticalScroll = true),
                ) {
                    Text(
                        if (expanded) tr("收起任务", "Collapse task") else tr("展开任务", "Expand task"),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        if (collapsible) {
            ProcessDetailReveal(
                expanded = expanded,
                collapsedContent = { NativeMarkdown(excerpt, onFileLink) },
            ) {
                NativeMarkdown(task, onFileLink)
            }
        } else {
            NativeMarkdown(task, onFileLink)
        }
    }
}

internal fun subAgentIsHistorical(status: String) = status in setOf("succeeded", "failed", "cancelled", "closed")
internal fun orderedCurrentAgents(agents: List<SubAgentState>) = agents.filterNot { subAgentIsHistorical(it.status) }.sortedBy { if (it.status == "running") 0 else 1 }

@Composable
internal fun SubAgentPopupItems(
    agents: List<SubAgentState>, selectedAgentId: String?, historyExpanded: Boolean,
    onToggleHistory: () -> Unit, enabled: Boolean, onSelect: (SubAgentState) -> Unit,
) {
    val menuActive = LocalMenuActive.current
    val current = orderedCurrentAgents(agents)
    val history = agents.filter { subAgentIsHistorical(it.status) }
    @Composable fun AgentRow(agent: SubAgentState) {
        val subtitle = agent.task.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().ifBlank { agent.role }
        ActionMenuItem(label = subAgentTitle(agent), icon = MenuSymbol.MODEL,
            description = subtitle, selected = selectedAgentId == agent.id,
            warning = agent.status == "failed", iconContainer = true, enabled = enabled,
            statusAtEdge = true, statusContent = { SubAgentMenuStatus(agent.status) },
            onClick = { onSelect(agent) })
    }
    current.forEach { agent -> key(agent.id) { AgentRow(agent) } }
    if (history.isNotEmpty()) {
        ActionMenuItem(label = tr("历史", "History"), icon = MenuSymbol.FOLDER, badge = history.size.toString(),
            trailing = if (historyExpanded) MenuSymbol.UP else MenuSymbol.DOWN, enabled = enabled, onClick = onToggleHistory)
        AnimatedVisibility(
            visible = historyExpanded,
            enter = expandVertically(
                animationSpec = spatialSizeSpring(),
                expandFrom = Alignment.Top,
                clip = true,
            ) + fadeIn(revealSpring()),
            exit = shrinkVertically(
                animationSpec = spatialSizeSpring(),
                shrinkTowards = Alignment.Top,
                clip = true,
            ) + fadeOut(revealSpring()),
        ) {
            CompositionLocalProvider(LocalMenuActive provides (menuActive && enabled && historyExpanded)) {
                MenuChoiceList(history, key = { it.id }) { AgentRow(it) }
            }
        }
    }
}

@Composable
internal fun SubAgentMenuStatus(status: String) {
    val statusInkInset = when (status) {
        "running" -> 4.6f
        "succeeded" -> 5f + 14f * 3f / 24f
        "failed" -> 5f + 14f / 24f
        "cancelled", "closed" -> 9f
        else -> 0f
    }.dp
    val colors = MaterialTheme.colorScheme
    val tint = when (status) {
        "running" -> colors.primary
        "failed" -> colors.error
        else -> colors.onSurfaceVariant
    }.copy(alpha = .85f)
    Box {
        CompositionLocalProvider(LocalContentColor provides tint) {
            if (status == "running" || subAgentIsHistorical(status)) {
                ProcessStatus(status, Modifier.offset(x = statusInkInset))
            } else {
                Text(subAgentStatus(status), style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    }
}
