package io.github.modao7067.luma.gui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.modao7067.luma.gui.i18n.LumaI18n
import io.github.modao7067.luma.gui.i18n.tr
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.SubAgentState
import io.github.modao7067.luma.gui.session.TaskPlan
import io.github.modao7067.luma.gui.session.TaskPlanEntry
import io.github.modao7067.luma.gui.session.TaskPlanEntryStatus
import kotlinx.coroutines.flow.collectLatest

internal data class DisplayedTaskPlan(
    val plan: TaskPlan,
    val running: Boolean,
    val targetUserOrdinal: Int,
)

internal data class TaskPlanVisibleWindow(
    val entries: List<TaskPlanEntry>,
    val hiddenBefore: Int,
    val hiddenAfter: Int,
)

internal fun latestTurnHasActiveProcess(
    messages: List<ConversationItem>,
    agents: List<SubAgentState> = emptyList(),
): Boolean {
    val lastUserIdx = messages.indexOfLast { it.role == "user" && it.delivery != "rejected" }
    val tail = if (lastUserIdx >= 0) messages.subList(lastUserIdx + 1, messages.size) else messages
    if (tail.any { it.role == "tool" && it.kind != "task_plan" && processEntryActive(it) }) {
        return true
    }
    if (agents.isEmpty()) return false
    val tailIds = tail.mapTo(HashSet()) { it.id }
    val lastUserId = if (lastUserIdx >= 0) messages[lastUserIdx].id else ""
    val tailTurnIds = tail.mapNotNullTo(HashSet()) { it.turnId.takeIf(String::isNotBlank) }
    if (lastUserId.isNotBlank()) tailTurnIds.add(lastUserId)
    return agents.any { agent ->
        val active = agent.status == "running" || agent.status == "in_progress" || agent.status == "pending"
        if (!active) return@any false
        when {
            agent.itemId.isNotBlank() -> agent.itemId in tailIds
            agent.turnId.isNotBlank() -> agent.turnId in tailTurnIds
            else -> true
        }
    }
}

internal fun resolveDisplayedTaskPlan(
    messages: List<ConversationItem>,
    taskPlan: TaskPlan?,
    activeTurnId: String?,
    loading: Boolean,
    agents: List<SubAgentState> = emptyList(),
): DisplayedTaskPlan? {
    if (taskPlan == null || taskPlan.entries.isEmpty()) return null
    val latestUserOrdinal = messages.count { it.role == "user" && it.delivery != "rejected" }
    val turnActive = !loading && (activeTurnId != null || latestTurnHasActiveProcess(messages, agents))
    if (taskPlan.turnOrdinal <= 0 && !turnActive) {
        return null
    }
    val targetOrdinal = when {
        taskPlan.turnOrdinal > 0 && latestUserOrdinal > 0 -> taskPlan.turnOrdinal.coerceAtMost(latestUserOrdinal)
        taskPlan.turnOrdinal > 0 -> taskPlan.turnOrdinal
        else -> latestUserOrdinal
    }
    val isLatestTurn = latestUserOrdinal == 0 || targetOrdinal == latestUserOrdinal
    val planTurnActive = isLatestTurn && turnActive
    if (!taskPlan.knownStatus && !planTurnActive) {
        return null
    }
    return DisplayedTaskPlan(
        plan = taskPlan,
        running = planTurnActive && !taskPlan.isAllSettled,
        targetUserOrdinal = targetOrdinal,
    )
}

internal fun selectTaskPlanWindow(
    entries: List<TaskPlanEntry>,
    maxVisible: Int = 7,
): TaskPlanVisibleWindow {
    if (entries.size <= maxVisible) {
        return TaskPlanVisibleWindow(entries, hiddenBefore = 0, hiddenAfter = 0)
    }
    val anchor = entries.indexOfFirst { it.status == TaskPlanEntryStatus.InProgress }
        .takeIf { it >= 0 }
        ?: entries.indexOfFirst { it.status == TaskPlanEntryStatus.Failed }.takeIf { it >= 0 }
        ?: entries.indexOfFirst { it.status == TaskPlanEntryStatus.Pending }.takeIf { it >= 0 }
        ?: entries.lastIndex
    val start = (anchor - 2).coerceAtLeast(0).coerceAtMost(entries.size - maxVisible)
    val end = (start + maxVisible).coerceAtMost(entries.size)
    return TaskPlanVisibleWindow(
        entries = entries.subList(start, end),
        hiddenBefore = start,
        hiddenAfter = entries.size - end,
    )
}

internal fun taskPlanHeaderText(
    plan: TaskPlan,
    collapsed: Boolean,
    running: Boolean,
): String {
    val label = tr("执行计划", "Plan")
    val ratio = "${plan.settledCount}/${plan.entries.size}"
    if (plan.failedCount > 0) {
        val failPart = tr("${plan.failedCount} 失败", "${plan.failedCount} failed")
        return "$label · $ratio · $failPart"
    }
    if (!running && plan.hasIncomplete) {
        return "$label · $ratio ${tr("未完成", "incomplete")}"
    }
    if (collapsed && running) {
        val active = plan.entries.firstOrNull { it.status == TaskPlanEntryStatus.InProgress }
        if (active != null) {
            val activeLabel = active.activeText.ifBlank { active.text }
            return "$label · $ratio · $activeLabel"
        }
    }
    return "$label · $ratio"
}

private const val TASK_PLAN_SPIN_DURATION_MS = 1050

@Composable
private fun rememberTaskPlanSpinPhase(enabled: Boolean): State<Float> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val inspection = LocalInspectionMode.current
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val active = enabled && resumed && !inspection
    val phase = remember { Animatable(0f) }
    LaunchedEffect(active) {
        val scale = coroutineContext[MotionDurationScale]
        snapshotFlow { (scale?.scaleFactor ?: 1f) > 0f }.collectLatest { motionEnabled ->
            phase.snapTo(0f)
            if (active && motionEnabled) {
                phase.animateTo(1f, infiniteRepeatable(tween(TASK_PLAN_SPIN_DURATION_MS, easing = LinearEasing)))
            }
        }
    }
    return phase.asState()
}

@Composable
internal fun TaskPlanTree(
    identity: String,
    plan: TaskPlan,
    running: Boolean,
    indented: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val palette = remember(colors) { processRowPalette(colors) }
    val langCode = LumaI18n.langCode()
    val haptic = LocalHapticFeedback.current
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    var manualExpanded by rememberSaveable(identity, plan.turnOrdinal, plan.source) { mutableStateOf<Boolean?>(null) }
    var lastRunning by rememberSaveable(identity, plan.turnOrdinal, plan.source) { mutableStateOf(running) }
    var showAll by rememberSaveable(identity, plan.turnOrdinal, plan.source) { mutableStateOf(false) }
    LaunchedEffect(running) {
        if (running != lastRunning) {
            lastRunning = running
            manualExpanded = null
        }
    }
    val expanded = manualExpanded ?: running
    val hasInProgress = plan.entries.any { it.status == TaskPlanEntryStatus.InProgress }
    val spinPhase = rememberTaskPlanSpinPhase(expanded && running && hasInProgress)
    val headerIconTint = if (running) palette.emphasis else palette.text
    val window = remember(plan.entries, showAll) {
        if (showAll) TaskPlanVisibleWindow(plan.entries, 0, 0) else selectTaskPlanWindow(plan.entries)
    }
    val headerLabel = remember(plan, expanded, running, langCode) {
        buildAnnotatedString {
            val title = tr("执行计划", "Plan")
            val ratio = "${plan.settledCount}/${plan.entries.size}"
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = if (running) palette.emphasis else palette.text)) {
                append(title)
            }
            withStyle(SpanStyle(color = palette.separator)) { append(" · ") }
            withStyle(SpanStyle(color = palette.text)) { append(ratio) }
            if (plan.failedCount > 0) {
                withStyle(SpanStyle(color = palette.separator)) { append(" · ") }
                withStyle(SpanStyle(color = palette.emphasis, fontWeight = FontWeight.Medium)) {
                    append(tr("${plan.failedCount} 失败", "${plan.failedCount} failed"))
                }
            } else if (!running && plan.hasIncomplete) {
                withStyle(SpanStyle(color = palette.text)) {
                    append(tr(" 未完成", " incomplete"))
                }
            } else if (!expanded && running) {
                val active = plan.entries.firstOrNull { it.status == TaskPlanEntryStatus.InProgress }
                if (active != null) {
                    withStyle(SpanStyle(color = palette.separator)) { append(" · ") }
                    withStyle(SpanStyle(color = palette.text)) {
                        append(active.activeText.ifBlank { active.text })
                    }
                }
            }
        }
    }
    val guideColor = palette.separator.copy(alpha = if (palette.dark) 0.42f else 0.48f)
    Column(
        modifier
            .fillMaxWidth()
            .padding(start = if (indented) 10.dp else 0.dp)
            .testTag("task-plan-tree"),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable {
                    haptic.tick()
                    onManualLayoutToggle?.invoke()
                    manualExpanded = !expanded
                }
                .semantics {
                    stateDescription = if (expanded) tr("已展开执行计划", "Expanded task plan") else tr("已折叠执行计划", "Collapsed task plan")
                }
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TaskPlanHeaderIcon(color = headerIconTint)
            Text(
                headerLabel,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            CompositionLocalProvider(LocalContentColor provides palette.separator) {
                MenuIcon(if (expanded) MenuSymbol.UP else MenuSymbol.DOWN, size = 14.dp)
            }
        }
        TopReveal(expanded = expanded) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 11.dp, end = 4.dp, bottom = 4.dp),
            ) {
                if (plan.explanation.isNotBlank()) {
                    Text(
                        plan.explanation,
                        modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                        color = palette.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val totalRows = (if (window.hiddenBefore > 0) 1 else 0) +
                    window.entries.size +
                    (if (window.hiddenAfter > 0) 1 else 0)
                var rowIndex = 0
                if (window.hiddenBefore > 0) {
                    val isLast = rowIndex == totalRows - 1
                    rowIndex++
                    TaskPlanOverflowRow(
                        label = tr("较早 ${window.hiddenBefore} 项", "${window.hiddenBefore} earlier"),
                        isLast = isLast,
                        guideColor = guideColor,
                        textColor = palette.text,
                        onClick = {
                            haptic.tick()
                            onManualLayoutToggle?.invoke()
                            showAll = true
                        },
                    )
                }
                window.entries.forEach { entry ->
                    val isLast = rowIndex == totalRows - 1
                    rowIndex++
                    TaskPlanEntryRow(
                        entry = entry,
                        isLast = isLast,
                        running = running,
                        spinPhaseProvider = { spinPhase.value },
                        palette = palette,
                        guideColor = guideColor,
                    )
                }
                if (window.hiddenAfter > 0) {
                    TaskPlanOverflowRow(
                        label = tr("还有 ${window.hiddenAfter} 项", "${window.hiddenAfter} more"),
                        isLast = true,
                        guideColor = guideColor,
                        textColor = palette.text,
                        onClick = {
                            haptic.tick()
                            onManualLayoutToggle?.invoke()
                            showAll = true
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TaskPlanHeaderIcon(color: Color) {
    Canvas(Modifier.size(16.dp)) {
        val stroke = 1.4.dp.toPx()
        val w = size.width
        val h = size.height
        drawLine(
            color = color,
            start = Offset(w * 0.10f, h * 0.24f),
            end = Offset(w * 0.84f, h * 0.24f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.10f, h * 0.50f),
            end = Offset(w * 0.60f, h * 0.50f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.10f, h * 0.76f),
            end = Offset(w * 0.44f, h * 0.76f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.56f, h * 0.67f),
            end = Offset(w * 0.70f, h * 0.81f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.70f, h * 0.81f),
            end = Offset(w * 0.92f, h * 0.51f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

private fun Modifier.taskPlanBranchRail(
    isLast: Boolean,
    guideColor: Color,
): Modifier = drawBehind {
    val x = 3.dp.toPx()
    val branchEnd = 13.dp.toPx()
    val midY = 10.5.dp.toPx().coerceAtMost(size.height / 2f)
    val strokePx = 1.dp.toPx()
    drawLine(
        color = guideColor,
        start = Offset(x, 0f),
        end = Offset(x, if (isLast) midY else size.height),
        strokeWidth = strokePx,
        cap = StrokeCap.Round,
    )
    drawLine(
        color = guideColor,
        start = Offset(x, midY),
        end = Offset(branchEnd, midY),
        strokeWidth = strokePx,
        cap = StrokeCap.Round,
    )
}

@Composable
private fun TaskPlanOverflowRow(
    label: String,
    isLast: Boolean,
    guideColor: Color,
    textColor: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .taskPlanBranchRail(isLast = isLast, guideColor = guideColor)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(start = 18.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 18.sp),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TaskPlanEntryRow(
    entry: TaskPlanEntry,
    isLast: Boolean,
    running: Boolean,
    spinPhaseProvider: () -> Float,
    palette: ProcessRowPalette,
    guideColor: Color,
) {
    val isInProgress = entry.status == TaskPlanEntryStatus.InProgress
    val isCompleted = entry.status == TaskPlanEntryStatus.Completed
    val isSkipped = entry.status == TaskPlanEntryStatus.Skipped || entry.status == TaskPlanEntryStatus.Cancelled
    val isFailed = entry.status == TaskPlanEntryStatus.Failed
    val displayText = if (isInProgress && running && entry.activeText.isNotBlank()) entry.activeText else entry.text
    val textColor = when {
        isFailed -> palette.emphasis
        isInProgress -> palette.emphasis
        isCompleted -> palette.text.copy(alpha = 0.78f)
        isSkipped -> palette.text.copy(alpha = 0.62f)
        else -> palette.text
    }
    Row(
        Modifier
            .fillMaxWidth()
            .taskPlanBranchRail(isLast = isLast, guideColor = guideColor)
            .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .padding(top = 4.dp)
                .size(13.dp),
            contentAlignment = Alignment.Center,
        ) {
            TaskPlanStatusGlyph(
                status = entry.status,
                running = running,
                spinPhaseProvider = spinPhaseProvider,
                palette = palette,
            )
        }
        Text(
            displayText,
            modifier = Modifier
                .weight(1f)
                .padding(start = 6.dp, top = 1.dp, bottom = 3.dp)
                .processRowShimmer(
                    active = running && isInProgress,
                    shimmerPeak = palette.shimmerPeak,
                ),
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 13.sp,
                lineHeight = 19.sp,
                fontWeight = if (isInProgress || isFailed) FontWeight.Medium else FontWeight.Normal,
                textDecoration = if (isSkipped) TextDecoration.LineThrough else TextDecoration.None,
            ),
            color = textColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TaskPlanStatusGlyph(
    status: TaskPlanEntryStatus,
    running: Boolean,
    spinPhaseProvider: () -> Float,
    palette: ProcessRowPalette,
) {
    val checkPath = remember { Path() }
    Canvas(Modifier.size(13.dp)) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radius = 4.8.dp.toPx()
        val ringStroke = 1.15.dp.toPx()
        val innerStroke = 1.2.dp.toPx()
        when (status) {
            TaskPlanEntryStatus.Completed -> {
                drawCircle(
                    color = palette.text.copy(alpha = if (palette.dark) 0.16f else 0.12f),
                    radius = radius,
                    center = Offset(cx, cy),
                )
                drawCircle(
                    color = palette.text.copy(alpha = 0.72f),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = ringStroke),
                )
                checkPath.reset()
                checkPath.moveTo(cx - radius * 0.40f, cy + radius * 0.02f)
                checkPath.lineTo(cx - radius * 0.10f, cy + radius * 0.34f)
                checkPath.lineTo(cx + radius * 0.44f, cy - radius * 0.30f)
                drawPath(
                    path = checkPath,
                    color = palette.text.copy(alpha = 0.94f),
                    style = Stroke(width = innerStroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            TaskPlanEntryStatus.InProgress -> {
                val diameter = radius * 2f
                val topLeft = Offset(cx - radius, cy - radius)
                drawCircle(
                    color = palette.separator.copy(alpha = 0.38f),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = ringStroke),
                )
                val startAngle = if (running) spinPhaseProvider() * 360f - 90f else -90f
                drawArc(
                    color = palette.emphasis,
                    startAngle = startAngle,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = Size(diameter, diameter),
                    style = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round),
                )
            }
            TaskPlanEntryStatus.Pending -> {
                drawCircle(
                    color = palette.separator,
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = ringStroke),
                )
            }
            TaskPlanEntryStatus.Failed -> {
                drawCircle(
                    color = palette.emphasis.copy(alpha = 0.85f),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = ringStroke),
                )
                val d = radius * 0.34f
                drawLine(
                    color = palette.emphasis,
                    start = Offset(cx - d, cy - d),
                    end = Offset(cx + d, cy + d),
                    strokeWidth = innerStroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = palette.emphasis,
                    start = Offset(cx + d, cy - d),
                    end = Offset(cx - d, cy + d),
                    strokeWidth = innerStroke,
                    cap = StrokeCap.Round,
                )
            }
            TaskPlanEntryStatus.Skipped, TaskPlanEntryStatus.Cancelled -> {
                drawCircle(
                    color = palette.separator.copy(alpha = 0.65f),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = ringStroke),
                )
                val d = radius * 0.42f
                drawLine(
                    color = palette.separator,
                    start = Offset(cx - d, cy),
                    end = Offset(cx + d, cy),
                    strokeWidth = innerStroke,
                    cap = StrokeCap.Round,
                )
            }
            TaskPlanEntryStatus.Unknown -> {
                drawCircle(
                    color = palette.separator.copy(alpha = 0.72f),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = ringStroke),
                )
                drawCircle(
                    color = palette.completedDot,
                    radius = 1.4.dp.toPx(),
                    center = Offset(cx, cy),
                )
            }
        }
    }
}
