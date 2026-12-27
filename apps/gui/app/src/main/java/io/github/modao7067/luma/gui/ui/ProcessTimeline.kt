package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.LumaI18n
import io.github.modao7067.luma.gui.i18n.tr

import android.net.Uri
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.exp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.modao7067.luma.gui.runtime.SessionMediaResolver
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.gui.session.SubAgentState
import io.github.modao7067.luma.gui.session.TaskPlan

internal interface ProcessViewerActions {
    fun previewFile(path: String, focusLine: Int? = null, focusEndLine: Int? = null, diffOverlay: String? = null)
    fun previewDiffContent(title: String, displayPath: String, rawDiff: String, sourceResource: MediaResource? = null)
    fun previewTextContent(title: String, subtitle: String, text: String, languageHint: String = "")
}

internal val LocalProcessViewerActions = compositionLocalOf<ProcessViewerActions?> { null }

internal data class ConversationRow(
    val id: String,
    val entries: List<ConversationItem>,
    val agents: List<SubAgentState> = emptyList(),
    val taskPlan: TaskPlan? = null,
    val taskPlanRunning: Boolean = false,
) {
    val process: Boolean get() = id.startsWith("process:") || entries.firstOrNull()?.role == "tool" || agents.isNotEmpty() || taskPlan != null
}

internal fun conversationRows(messages: List<ConversationItem>, agents: List<SubAgentState> = emptyList()): List<ConversationRow> {
    val rows = mutableListOf<ConversationRow>()
    var process = mutableListOf<ConversationItem>()
    fun flush() {
        if (process.isNotEmpty()) {
            rows += ConversationRow("process:${process.first().id}", process.toList())
            process = mutableListOf()
        }
    }
    messages.forEach { item ->
        if (item.role == "tool") {
            if (item.kind == "task_plan") return@forEach
            if (item.turnId.isNotBlank() && process.lastOrNull()?.turnId?.let { it.isNotBlank() && it != item.turnId } == true) flush()
            process += item
        }
        else {
            flush()
            rows += ConversationRow("message:${item.id}", listOf(item))
        }
    }
    flush()
    agents.associateBy { it.id }.values.forEach { agent ->
        val itemMatches = rows.withIndex().filter { (_, row) -> agent.itemId.isNotBlank() && row.entries.any { it.id == agent.itemId } }
        val exact = itemMatches.firstOrNull { (_, row) -> row.entries.any {
            it.id == agent.itemId && (agent.turnId.isBlank() || it.turnId.isBlank() || agent.turnId == it.turnId)
        } }?.index ?: -1
        val turns = rows.withIndex().filter { (_, row) -> row.process && agent.turnId.isNotBlank() && row.entries.any { it.turnId == agent.turnId } }
        val index = when {
            exact >= 0 && rows[exact].process -> exact
            itemMatches.isNotEmpty() -> -1
            turns.size == 1 -> turns.single().index
            else -> -1
        }
        if (index >= 0) rows[index] = rows[index].copy(agents = rows[index].agents + agent)
        else {
            val key = "agents:${agent.itemId.ifBlank { agent.turnId.ifBlank { agent.id } }}"
            val existing = rows.indexOfFirst { it.id == key }
            if (existing >= 0) rows[existing] = rows[existing].copy(agents = rows[existing].agents + agent)
            else {
                val parent = if (exact >= 0) exact else rows.indexOfLast { row -> agent.turnId.isNotBlank() && row.entries.any { it.turnId == agent.turnId } }
                rows.add(if (parent >= 0) parent + 1 else rows.size, ConversationRow(key, emptyList(), listOf(agent)))
            }
        }
    }
    return rows
}

internal fun processGroupEntries(row: ConversationRow): List<ConversationItem> =
    if (row.agents.isEmpty()) row.entries else row.entries + row.agents.associateBy { it.id }.values.map(::subAgentProcessItem)

private val CLAUDE_REDUNDANT_SPAWN_TOOL_NAMES = setOf("Agent", "Task")
private val NON_DEDUPLICABLE_SPAWN_OUTCOMES = setOf("failed", "cancelled")

internal fun processGroupDisplayEntries(
    row: ConversationRow,
    cli: String = "Codex",
): List<ConversationItem> {
    if (row.agents.isEmpty()) return row.entries
    val uniqueAgents = row.agents.associateBy { it.id }.values
    if (cli != "Claude Code") {
        return row.entries + uniqueAgents.map(::subAgentProcessItem)
    }
    val agentsByItemId = HashMap<String, MutableList<SubAgentState>>()
    uniqueAgents.forEach { agent ->
        if (agent.itemId.isNotBlank()) {
            agentsByItemId.getOrPut(agent.itemId) { mutableListOf() }.add(agent)
        }
    }
    if (agentsByItemId.isEmpty()) {
        return row.entries + uniqueAgents.map(::subAgentProcessItem)
    }
    val entryIdCounts = HashMap<String, Int>(row.entries.size * 2)
    row.entries.forEach { entry ->
        if (entry.id.isNotBlank()) {
            entryIdCounts[entry.id] = (entryIdCounts[entry.id] ?: 0) + 1
        }
    }
    val inlinedAgentIds = HashSet<String>()
    val result = ArrayList<ConversationItem>(row.entries.size + uniqueAgents.size)
    row.entries.forEach { item ->
        val linkedAgent = if (
            item.role == "tool" &&
            item.kind == "tool" &&
            item.toolName in CLAUDE_REDUNDANT_SPAWN_TOOL_NAMES &&
            item.id.isNotBlank() &&
            entryIdCounts[item.id] == 1 &&
            item.outcome !in NON_DEDUPLICABLE_SPAWN_OUTCOMES &&
            item.media.isEmpty() &&
            item.images.isEmpty()
        ) {
            agentsByItemId[item.id]?.singleOrNull()
        } else {
            null
        }
        if (linkedAgent != null && inlinedAgentIds.add(linkedAgent.id)) {
            result.add(subAgentProcessItem(linkedAgent))
        } else {
            result.add(item)
        }
    }
    uniqueAgents.forEach { agent ->
        if (agent.id !in inlinedAgentIds) {
            result.add(subAgentProcessItem(agent))
        }
    }
    return result
}

internal fun sessionConversationRows(
    messages: List<ConversationItem>,
    agents: List<SubAgentState>,
    loading: Boolean,
    activeTurnId: String?,
    taskPlan: TaskPlan? = null,
): Pair<List<ConversationRow>, String?> {
    val base = conversationRows(messages, agents)
    val tail = base.lastOrNull()
    val withOpen = if (!loading && activeTurnId != null && tail != null && !tail.process &&
        tail.entries.firstOrNull()?.let { it.role == "user" && it.delivery.isEmpty() } == true
    ) {
        base + ConversationRow("process:turn-open:${tail.id}", emptyList())
    } else {
        base
    }
    val displayedPlan = resolveDisplayedTaskPlan(messages, taskPlan, activeTurnId, loading, agents)
    val allRows = if (displayedPlan == null) {
        withOpen
    } else {
        val mutable = withOpen.toMutableList()
        val userRowIndices = mutable.indices.filter { idx ->
            val row = mutable[idx]
            !row.process && row.entries.firstOrNull()?.let { e -> e.role == "user" && e.delivery != "rejected" } == true
        }
        val targetOrdinal = displayedPlan.targetUserOrdinal
        val targetUserPos = if (targetOrdinal > 0 && targetOrdinal <= userRowIndices.size) targetOrdinal - 1 else userRowIndices.lastIndex
        val turnStartIdx = if (targetUserPos >= 0) userRowIndices[targetUserPos] + 1 else 0
        val turnEndIdx = if (targetUserPos >= 0 && targetUserPos + 1 < userRowIndices.size) userRowIndices[targetUserPos + 1] else mutable.size
        val lastProcessIdx = (turnEndIdx - 1 downTo turnStartIdx).firstOrNull { mutable[it].process }
        if (lastProcessIdx != null) {
            mutable[lastProcessIdx] = mutable[lastProcessIdx].copy(
                taskPlan = displayedPlan.plan,
                taskPlanRunning = displayedPlan.running,
            )
        } else {
            val firstAssistantIdx = (turnStartIdx until turnEndIdx).firstOrNull { !mutable[it].process && mutable[it].entries.firstOrNull()?.role == "assistant" }
            val synthetic = ConversationRow(
                id = "process:task-plan:$targetOrdinal",
                entries = emptyList(),
                taskPlan = displayedPlan.plan,
                taskPlanRunning = displayedPlan.running,
            )
            if (firstAssistantIdx != null) {
                mutable.add(firstAssistantIdx, synthetic)
            } else {
                mutable.add(turnEndIdx, synthetic)
            }
        }
        mutable
    }
    val openProcessRowId = if (!loading && activeTurnId != null) {
        allRows.lastOrNull()?.takeIf { it.process }?.id
    } else {
        null
    }
    return allRows to openProcessRowId
}

internal fun processGroupSlotKeys(rows: List<ConversationRow>): Map<String, String> {
    if (rows.isEmpty()) return emptyMap()
    val slots = LinkedHashMap<String, String>(rows.size)
    var userOrdinal = 0
    var groupInTurn = 0
    rows.forEach { row ->
        if (row.process) {
            slots[row.id] = "u$userOrdinal:g$groupInTurn"
            groupInTurn++
        } else {
            val first = row.entries.firstOrNull()
            if (first?.role == "user" && first.delivery != "rejected") {
                userOrdinal++
                groupInTurn = 0
            }
        }
    }
    return slots
}

private const val NATIVE_PROCESS_GAP_CAP_MS = 30L * 60_000L

internal fun nativeProcessGroupDurationMs(
    rows: List<ConversationRow>,
    rowIndex: Int,
    turnOpen: Boolean = false,
): Long? {
    val row = rows.getOrNull(rowIndex) ?: return null
    if (!row.process) return null
    val entries = processGroupEntries(row)
    if (entries.isEmpty() || processGroupHasActive(entries, turnOpen = turnOpen)) return null
    var minEntryTs = 0L
    var maxEntryEndTs = 0L
    var anyCompletedTs = false
    entries.forEach { entry ->
        if (entry.timestampMs > 0L && (minEntryTs == 0L || entry.timestampMs < minEntryTs)) {
            minEntryTs = entry.timestampMs
        }
        if (entry.completedAtMs > 0L) {
            anyCompletedTs = true
            if (entry.completedAtMs > maxEntryEndTs) maxEntryEndTs = entry.completedAtMs
        }
        if (entry.timestampMs > maxEntryEndTs) {
            maxEntryEndTs = entry.timestampMs
        }
    }
    val prevItem = rows.getOrNull(rowIndex - 1)?.takeIf { !it.process }?.entries?.firstOrNull()
    val userStartTs = prevItem?.takeIf {
        it.role == "user" && it.timestampMs > 0L &&
            (minEntryTs == 0L || (it.timestampMs <= minEntryTs && minEntryTs - it.timestampMs <= NATIVE_PROCESS_GAP_CAP_MS))
    }?.timestampMs ?: 0L
    val startMs = when {
        userStartTs > 0L -> userStartTs
        minEntryTs > 0L -> minEntryTs
        else -> return null
    }
    var endMs = maxEntryEndTs
    val nextItem = rows.getOrNull(rowIndex + 1)?.takeIf { !it.process }?.entries?.firstOrNull()
    val assistantNextTs = nextItem?.takeIf {
        it.role == "assistant" && it.timestampMs > 0L
    }?.timestampMs ?: 0L
    val baselineEnd = maxOf(startMs, endMs)
    val hasNextAssistantTs = assistantNextTs >= baselineEnd && assistantNextTs - baselineEnd <= NATIVE_PROCESS_GAP_CAP_MS
    if (hasNextAssistantTs) {
        endMs = assistantNextTs
    }
    val hasEndEvidence = anyCompletedTs || hasNextAssistantTs || (maxEntryEndTs > startMs)
    if (!hasEndEvidence || endMs < startMs) return null
    return (endMs - startMs).coerceAtLeast(1L)
}

internal data class SessionRowProjectionResult(
    val rows: List<ConversationRow>,
    val openProcessRowId: String?,
    val slotKeys: Map<String, String>,
    val nativeProcessDurations: Map<String, Long>,
    val topologyVersion: Int,
)

internal class SessionRowsIncrementalCache {
    private var prevMessages: List<ConversationItem> = emptyList()
    private var prevAgents: List<SubAgentState> = emptyList()
    private var prevLoading: Boolean = false
    private var prevActiveTurnId: String? = null
    private var prevTaskPlan: TaskPlan? = null
    private var prevResult: SessionRowProjectionResult? = null
    private var topologyVersion: Int = 0
    var cacheHits: Int = 0
        private set
    var fastPathHits: Int = 0
        private set
    var fullRecomputes: Int = 0
        private set

    fun update(
        messages: List<ConversationItem>,
        agents: List<SubAgentState>,
        loading: Boolean,
        activeTurnId: String?,
        taskPlan: TaskPlan?,
    ): SessionRowProjectionResult {
        val cached = prevResult
        if (cached != null &&
            messages === prevMessages &&
            agents === prevAgents &&
            loading == prevLoading &&
            activeTurnId == prevActiveTurnId &&
            taskPlan === prevTaskPlan
        ) {
            cacheHits++
            return cached
        }
        if (cached != null &&
            messages.size == prevMessages.size &&
            messages.isNotEmpty() &&
            agents === prevAgents &&
            loading == prevLoading &&
            activeTurnId == prevActiveTurnId &&
            taskPlan === prevTaskPlan
        ) {
            val lastIdx = messages.lastIndex
            val prevLast = prevMessages[lastIdx]
            val currLast = messages[lastIdx]
            if (currLast.id == prevLast.id &&
                currLast.role == prevLast.role &&
                currLast.kind == prevLast.kind &&
                currLast.turnId == prevLast.turnId &&
                currLast.delivery == prevLast.delivery &&
                currLast.role != "user" &&
                currLast.kind != "task_plan" &&
                prefixRefEqual(prevMessages, messages, lastIdx)
            ) {
                if (currLast === prevLast) {
                    prevMessages = messages
                    cacheHits++
                    return cached
                }
                val prevRows = cached.rows
                val prevTail = prevRows.lastOrNull()
                if (currLast.role != "tool" &&
                    prevTail != null &&
                    !prevTail.process &&
                    prevTail.entries.size == 1 &&
                    prevTail.entries[0] === prevLast &&
                    prevTail.agents.isEmpty() &&
                    prevTail.taskPlan == null
                ) {
                    val nextRows = ArrayList<ConversationRow>(prevRows.size)
                    for (i in 0 until prevRows.lastIndex) nextRows.add(prevRows[i])
                    nextRows.add(ConversationRow(prevTail.id, listOf(currLast)))
                    val nextDurations = if (currLast.timestampMs == prevLast.timestampMs) {
                        cached.nativeProcessDurations
                    } else {
                        val predIdx = nextRows.lastIndex - 1
                        if (predIdx >= 0 && nextRows[predIdx].process) {
                            updateSingleProcessDuration(
                                existing = cached.nativeProcessDurations,
                                rows = nextRows,
                                rowIndex = predIdx,
                                openProcessRowId = cached.openProcessRowId,
                            )
                        } else {
                            cached.nativeProcessDurations
                        }
                    }
                    val next = SessionRowProjectionResult(
                        rows = nextRows,
                        openProcessRowId = cached.openProcessRowId,
                        slotKeys = cached.slotKeys,
                        nativeProcessDurations = nextDurations,
                        topologyVersion = topologyVersion,
                    )
                    store(messages, agents, loading, activeTurnId, taskPlan, next)
                    fastPathHits++
                    return next
                }
                if (currLast.role == "tool" &&
                    prevTail != null &&
                    prevTail.process &&
                    prevTail.entries.isNotEmpty() &&
                    prevTail.entries[prevTail.entries.lastIndex] === prevLast &&
                    !(taskPlan != null && activeTurnId == null && currLast.outcome != prevLast.outcome)
                ) {
                    val nextEntries = ArrayList<ConversationItem>(prevTail.entries.size)
                    for (i in 0 until prevTail.entries.lastIndex) nextEntries.add(prevTail.entries[i])
                    nextEntries.add(currLast)
                    val nextTail = prevTail.copy(entries = nextEntries)
                    val nextRows = ArrayList<ConversationRow>(prevRows.size)
                    for (i in 0 until prevRows.lastIndex) nextRows.add(prevRows[i])
                    nextRows.add(nextTail)
                    val nextDurations = updateSingleProcessDuration(
                        existing = cached.nativeProcessDurations,
                        rows = nextRows,
                        rowIndex = nextRows.lastIndex,
                        openProcessRowId = cached.openProcessRowId,
                    )
                    val next = SessionRowProjectionResult(
                        rows = nextRows,
                        openProcessRowId = cached.openProcessRowId,
                        slotKeys = cached.slotKeys,
                        nativeProcessDurations = nextDurations,
                        topologyVersion = topologyVersion,
                    )
                    store(messages, agents, loading, activeTurnId, taskPlan, next)
                    fastPathHits++
                    return next
                }
            }
        }
        fullRecomputes++
        val (freshRows, openProcessRowId) = sessionConversationRows(messages, agents, loading, activeTurnId, taskPlan)
        val reconciledRows = reconcileRowReferences(freshRows, cached?.rows)
        val topologyChanged = cached == null || !rowTopologyEquals(cached.rows, reconciledRows)
        if (topologyChanged) {
            topologyVersion++
        }
        val slotKeys = if (topologyChanged) processGroupSlotKeys(reconciledRows) else cached!!.slotKeys
        val computedDurations = computeNativeProcessDurations(reconciledRows, openProcessRowId)
        val durations = if (cached != null && computedDurations == cached.nativeProcessDurations) {
            cached.nativeProcessDurations
        } else {
            computedDurations
        }
        val next = SessionRowProjectionResult(
            rows = reconciledRows,
            openProcessRowId = openProcessRowId,
            slotKeys = slotKeys,
            nativeProcessDurations = durations,
            topologyVersion = topologyVersion,
        )
        store(messages, agents, loading, activeTurnId, taskPlan, next)
        return next
    }

    private fun store(
        messages: List<ConversationItem>,
        agents: List<SubAgentState>,
        loading: Boolean,
        activeTurnId: String?,
        taskPlan: TaskPlan?,
        result: SessionRowProjectionResult,
    ) {
        prevMessages = messages
        prevAgents = agents
        prevLoading = loading
        prevActiveTurnId = activeTurnId
        prevTaskPlan = taskPlan
        prevResult = result
    }

    private fun prefixRefEqual(a: List<ConversationItem>, b: List<ConversationItem>, count: Int): Boolean {
        for (i in 0 until count) {
            if (a[i] !== b[i]) return false
        }
        return true
    }

    private fun listRefEqual(a: List<ConversationItem>, b: List<ConversationItem>): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i] !== b[i]) return false
        }
        return true
    }

    private fun agentsRefEqual(a: List<SubAgentState>, b: List<SubAgentState>): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i] !== b[i]) return false
        }
        return true
    }

    private fun reconcileRowReferences(
        fresh: List<ConversationRow>,
        previous: List<ConversationRow>?,
    ): List<ConversationRow> {
        if (previous.isNullOrEmpty() || fresh.isEmpty()) return fresh
        val prevById = HashMap<String, ConversationRow>(previous.size * 2)
        for (i in previous.indices) {
            prevById.putIfAbsent(previous[i].id, previous[i])
        }
        var reusedAny = false
        val out = ArrayList<ConversationRow>(fresh.size)
        for (i in fresh.indices) {
            val row = fresh[i]
            val old = prevById[row.id]
            val same = old != null && (
                (old.taskPlan === row.taskPlan &&
                    old.taskPlanRunning == row.taskPlanRunning &&
                    listRefEqual(old.entries, row.entries) &&
                    agentsRefEqual(old.agents, row.agents)) ||
                    old == row
                )
            if (same) {
                out.add(old!!)
                reusedAny = true
            } else {
                out.add(row)
            }
        }
        if (reusedAny && out.size == previous.size) {
            var allSameRef = true
            for (i in out.indices) {
                if (out[i] !== previous[i]) {
                    allSameRef = false
                    break
                }
            }
            if (allSameRef) return previous
        }
        return if (reusedAny) out else fresh
    }

    private fun rowTopologyEquals(a: List<ConversationRow>, b: List<ConversationRow>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            val ra = a[i]
            val rb = b[i]
            if (ra === rb) continue
            if (ra.id != rb.id || ra.process != rb.process) return false
            val ea = ra.entries.firstOrNull()
            val eb = rb.entries.firstOrNull()
            if (ea?.role != eb?.role || ea?.delivery != eb?.delivery) return false
        }
        return true
    }

    private fun computeNativeProcessDurations(
        rows: List<ConversationRow>,
        openProcessRowId: String?,
    ): Map<String, Long> = buildMap {
        rows.forEachIndexed { idx, row ->
            if (row.process) {
                nativeProcessGroupDurationMs(rows, idx, turnOpen = row.id == openProcessRowId)?.let { put(row.id, it) }
            }
        }
    }

    private fun updateSingleProcessDuration(
        existing: Map<String, Long>,
        rows: List<ConversationRow>,
        rowIndex: Int,
        openProcessRowId: String?,
    ): Map<String, Long> {
        val row = rows[rowIndex]
        val computed = nativeProcessGroupDurationMs(rows, rowIndex, turnOpen = row.id == openProcessRowId)
        val prev = existing[row.id]
        if (computed == prev) return existing
        val updated = LinkedHashMap<String, Long>(existing.size + 1)
        updated.putAll(existing)
        if (computed != null) {
            updated[row.id] = computed
        } else {
            updated.remove(row.id)
        }
        return updated
    }
}

internal data class ProcessPresentationRun(
    val entries: List<ConversationItem>,
    val retained: Boolean,
    val fraction: Float,
)

internal fun processPresentationRuns(
    entries: List<ConversationItem>,
    retentionFractions: Map<String, Float>,
    groupFraction: Float,
    arrivalFractions: Map<String, Float> = emptyMap(),
): List<ProcessPresentationRun> = buildList {
    processRevealRuns(entries).forEach { run ->
        run.entries.forEach { entry ->
            val retained = if (run.retained) 1f else maxOf(groupFraction, retentionFractions[entry.id] ?: 0f)
            val fraction = retained * (arrivalFractions[entry.id] ?: 1f)
            val previous = lastOrNull()
            if (previous?.retained == run.retained && previous.fraction == fraction) {
                this[lastIndex] = previous.copy(entries = previous.entries + entry)
            } else {
                add(ProcessPresentationRun(listOf(entry), run.retained, fraction))
            }
        }
    }
}

internal class ProcessGroupExpansionState(
    initialGroupExpanded: Boolean = false,
    initialOpenItem: String? = null,
) {
    var groupExpanded by mutableStateOf(initialGroupExpanded)
    var expandedItemIds by mutableStateOf(
        if (initialOpenItem != null) setOf(initialOpenItem) else emptySet(),
    )
    var pinnedItemIds by mutableStateOf(emptySet<String>())
    var selectedBatchItemIds by mutableStateOf(emptyMap<String, String>())

    fun toggleGroup() {
        val next = !groupExpanded
        groupExpanded = next
        if (!next) {
            pinnedItemIds = emptySet()
        }
    }

    fun isItemExpanded(id: String): Boolean = id in expandedItemIds

    fun isItemPinned(id: String): Boolean = id in pinnedItemIds

    fun isAnyExpanded(ids: Collection<String>): Boolean = ids.any { it in expandedItemIds }

    fun isAnyPinned(ids: Collection<String>): Boolean = ids.any { it in pinnedItemIds }

    fun toggleItem(id: String, pinWhenOpen: Boolean = !groupExpanded) {
        if (id in expandedItemIds) {
            expandedItemIds = expandedItemIds - id
            pinnedItemIds = pinnedItemIds - id
        } else {
            expandedItemIds = expandedItemIds + id
            if (pinWhenOpen) {
                pinnedItemIds = pinnedItemIds + id
            }
        }
    }

    fun toggleItems(
        ids: Collection<String>,
        anchorId: String = ids.first(),
        pinWhenOpen: Boolean = !groupExpanded,
    ) {
        if (ids.any { it in expandedItemIds }) {
            val idSet = ids.toSet()
            expandedItemIds = expandedItemIds - idSet
            pinnedItemIds = pinnedItemIds - idSet
        } else {
            expandedItemIds = expandedItemIds + anchorId
            if (pinWhenOpen) {
                pinnedItemIds = pinnedItemIds + anchorId
            }
        }
    }

    fun selectedBatchItem(ids: List<String>, initiallyOpenItem: String? = null): String {
        val first = ids.first()
        val existingKey = ids.firstOrNull { it in selectedBatchItemIds }
        val saved = existingKey?.let { selectedBatchItemIds[it] }
        if (saved != null && saved in ids) return saved
        val expandedMatch = ids.firstOrNull { it in expandedItemIds }
        if (expandedMatch != null) return expandedMatch
        val initialMatch = initiallyOpenItem?.takeIf { it in ids }
        return initialMatch ?: first
    }

    fun selectBatchItem(batchIds: List<String>, selectedId: String) {
        val anchor = batchIds.firstOrNull { it in selectedBatchItemIds } ?: batchIds.firstOrNull() ?: return
        if (selectedBatchItemIds[anchor] != selectedId) {
            selectedBatchItemIds = selectedBatchItemIds + (anchor to selectedId)
        }
    }

    fun remapEntryId(oldId: String, newId: String) {
        if (oldId == newId) return
        if (oldId in expandedItemIds) {
            expandedItemIds = (expandedItemIds - oldId) + newId
        }
        if (oldId in pinnedItemIds) {
            pinnedItemIds = (pinnedItemIds - oldId) + newId
        }
        if (selectedBatchItemIds.containsKey(oldId) || selectedBatchItemIds.values.any { it == oldId }) {
            selectedBatchItemIds = buildMap(selectedBatchItemIds.size) {
                selectedBatchItemIds.forEach { (k, v) ->
                    put(if (k == oldId) newId else k, if (v == oldId) newId else v)
                }
            }
        }
    }
}

private val nextStandaloneDurationId = AtomicLong(0L)
private val jsonScalarNumberRegex = Regex("""^-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?$""")
private val LocalProcessHeaderMeasurer = compositionLocalOf<TextMeasurer?> { null }

private class HeaderLayoutMemo {
    var measuredTitle: String = ""
    var maxWidthPx: Int = 0
    var hasVisualOverflow: Boolean = false
    var lineEndFits: Boolean = true
    var notEllipsized: Boolean = true
    var valid: Boolean = false
}

internal val ProcessFooterIconKey = SemanticsPropertyKey<MenuSymbol>("ProcessFooterIcon")
internal val ProcessRowIconKey = SemanticsPropertyKey<MenuSymbol>("ProcessRowIcon")
internal val ProcessRowTintKey = SemanticsPropertyKey<Color>("ProcessRowTint")
internal val ProcessBandVisibleKey = SemanticsPropertyKey<Boolean>("ProcessBandVisible")
private const val TOOL_BODY_TAP_COLLAPSE_GUARD_MS = 220L
private const val PROCESS_REVEAL_EPSILON = 0.001f

internal class ProcessInlineFoldEntry(
    val isExpanded: () -> Boolean,
    val collapse: () -> Unit,
)

internal fun collapseProcessBody(
    anchorHost: ConversationViewportAnchorHost?,
    onManualLayoutToggle: (() -> Unit)?,
    headerCoords: Array<LayoutCoordinates?>,
    inlineFolds: List<ProcessInlineFoldEntry> = emptyList(),
    onClose: () -> Unit,
) {
    val expandedFolds = inlineFolds.filter { it.isExpanded() }
    val collapse = if (expandedFolds.isEmpty()) onClose else {
        { expandedFolds.forEach { it.collapse() } }
    }
    if (anchorHost != null) {
        anchorHost.collapseToolBody(
            readHeaderTopWindowY = { headerCoords[0]?.takeIf { it.isAttached }?.localToWindow(Offset.Zero)?.y },
            onCollapse = collapse,
        )
    } else {
        onManualLayoutToggle?.invoke()
        collapse()
    }
}

@Composable
internal fun Modifier.tapToCollapseToolBody(
    enabled: Boolean,
    onCollapse: () -> Unit,
): Modifier {
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnCollapse by rememberUpdatedState(onCollapse)
    val anchorHost = LocalConversationViewportAnchor.current
    val selectionRegistry = LocalActiveTextSelectionRegistry.current
    val selectionWindow = LocalSelectionWindow.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val pendingCollapse = remember { arrayOfNulls<Job>(1) }
    val lastTapUpUptime = remember { LongArray(1) }

    DisposableEffect(Unit) {
        onDispose {
            pendingCollapse[0]?.cancel()
            pendingCollapse[0] = null
        }
    }
    LaunchedEffect(enabled) {
        if (!enabled) {
            pendingCollapse[0]?.cancel()
            pendingCollapse[0] = null
            lastTapUpUptime[0] = 0L
        }
    }

    return this
        .pointerInput(selectionRegistry, selectionWindow, anchorHost) {
            fun hasSelection(): Boolean =
                selectionRegistry?.hasActiveSelection == true ||
                    selectionWindow?.hasShownToolbar == true

            awaitEachGesture {
                val downInitial = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pendingCollapse[0]?.cancel()
                pendingCollapse[0] = null
                if (!latestEnabled) return@awaitEachGesture

                val downId = downInitial.id
                val downUptime = downInitial.uptimeMillis
                val hadSelectionAtDown = hasSelection()
                val gestureRevisionAtDown = anchorHost?.gestureRevision
                val doubleTapWindowMs = maxOf(TOOL_BODY_TAP_COLLAPSE_GUARD_MS, viewConfiguration.doubleTapTimeoutMillis)
                val isSubsequentRapidTap = lastTapUpUptime[0] > 0L &&
                    downUptime >= lastTapUpUptime[0] &&
                    (downUptime - lastTapUpUptime[0]) <= doubleTapWindowMs

                val downFinalEvent = awaitPointerEvent(PointerEventPass.Final)
                var validTap = !hadSelectionAtDown &&
                    !isSubsequentRapidTap &&
                    downFinalEvent.changes.size == 1
                var movedOrLong = downFinalEvent.changes.size != 1
                var movement = Offset.Zero

                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    if (event.changes.size != 1) {
                        validTap = false
                        movedOrLong = true
                    }
                    val change = event.changes.firstOrNull { it.id == downId } ?: break
                    movement += change.positionChangeIgnoreConsumed()
                    if (movement.getDistance() > viewConfiguration.touchSlop) {
                        validTap = false
                        movedOrLong = true
                    }
                    if (change.uptimeMillis - downUptime >= viewConfiguration.longPressTimeoutMillis) {
                        validTap = false
                        movedOrLong = true
                    }
                    if (change.changedToUpIgnoreConsumed()) {
                        val upConsumed = change.isConsumed
                        val selectionNow = hasSelection()
                        if (!movedOrLong && !upConsumed && !hadSelectionAtDown) {
                            lastTapUpUptime[0] = change.uptimeMillis
                        }
                        if (validTap && !upConsumed && !selectionNow && latestEnabled &&
                            anchorHost?.gestureRevision == gestureRevisionAtDown
                        ) {
                            pendingCollapse[0] = scope.launch {
                                delay(TOOL_BODY_TAP_COLLAPSE_GUARD_MS)
                                pendingCollapse[0] = null
                                if (latestEnabled && !hasSelection() && anchorHost?.gestureRevision == gestureRevisionAtDown) {
                                    haptic.tick()
                                    latestOnCollapse()
                                }
                            }
                        }
                        break
                    }
                    if (!change.pressed) {
                        break
                    }
                }
            }
        }
}

@Composable
internal fun ProcessFoldHeightContainer(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (showFullContent: Boolean) -> Unit,
) {
    if (LocalInspectionMode.current) {
        Box(modifier.fillMaxWidth()) { content(expanded) }
        return
    }
    val parentSelectionEnabled = LocalCodeSelectionEnabled.current
    val parentViewportFrozen = LocalCodeViewportFrozen.current
    var showFullContent by remember { mutableStateOf(expanded) }
    var animating by remember { mutableStateOf(false) }
    var targetExpanded by remember { mutableStateOf(expanded) }
    var foldedHeightPx by remember { mutableIntStateOf(0) }
    var fullHeightPx by remember { mutableIntStateOf(0) }
    var currentHeightPx by remember { mutableFloatStateOf(-1f) }
    var toggleEpoch by remember { mutableIntStateOf(0) }
    val anim = remember { Animatable(0f, Float.VectorConverter, 0.5f) }

    if (expanded != targetExpanded) {
        targetExpanded = expanded
        toggleEpoch++
        if (expanded) {
            if (!showFullContent) {
                showFullContent = true
                fullHeightPx = 0
            }
            if (foldedHeightPx > 0) {
                if (currentHeightPx < 0f) currentHeightPx = foldedHeightPx.toFloat()
                animating = true
            }
        } else {
            val activeHeight = currentHeightPx.takeIf { it >= 0f } ?: fullHeightPx.toFloat()
            if (foldedHeightPx > 0 && activeHeight > foldedHeightPx.toFloat()) {
                currentHeightPx = activeHeight
                animating = true
            } else {
                showFullContent = false
                animating = false
                currentHeightPx = -1f
            }
        }
    }

    val turnReaders = LocalTurnLayoutReaders.current
    val lastFoldState = remember { IntArray(1) { -1 } }
    val foldStateBits = (if (showFullContent) 1 else 0) or (if (animating) 2 else 0)
    if (turnReaders != null && lastFoldState[0] != foldStateBits) {
        SideEffect {
            lastFoldState[0] = foldStateBits
            (turnReaders as? ObservableReaderSet<*>)?.invalidate()
        }
    }
    if (turnReaders != null) {
        DisposableEffect(turnReaders) {
            val reader: () -> Any? = { currentHeightPx }
            turnReaders.add(reader)
            onDispose { turnReaders.remove(reader) }
        }
    }
    val turnAnimReaders = LocalTurnAnimatingReaders.current
    if (turnAnimReaders != null) {
        DisposableEffect(turnAnimReaders) {
            val animReader: () -> Boolean = { animating }
            turnAnimReaders.add(animReader)
            onDispose { turnAnimReaders.remove(animReader) }
        }
    }

    LaunchedEffect(toggleEpoch) {
        if (!animating) return@LaunchedEffect
        val goal = if (targetExpanded) {
            snapshotFlow { fullHeightPx }.first { it > 0 }.toFloat()
        } else {
            foldedHeightPx.toFloat()
        }
        val start = currentHeightPx.takeIf { it >= 0f } ?: if (targetExpanded) foldedHeightPx.toFloat() else goal
        if (abs(start - goal) > 0.5f) {
            anim.snapTo(start)
            anim.animateTo(goal, revealPxSpring()) {
                currentHeightPx = value
            }
        }
        currentHeightPx = goal
        if (!targetExpanded) {
            showFullContent = false
        }
        animating = false
    }

    Layout(
        content = {
            CompositionLocalProvider(
                LocalCodeSelectionEnabled provides (parentSelectionEnabled && !animating),
                LocalCodeViewportFrozen provides (parentViewportFrozen || animating),
            ) {
                Box(Modifier.fillMaxWidth()) {
                    content(showFullContent)
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds(),
    ) { measurables, constraints ->
        toggleEpoch
        val placeable = measurables.single().measure(constraints.copy(minHeight = 0))
        if (!animating) {
            if (showFullContent) {
                fullHeightPx = placeable.height
            } else {
                foldedHeightPx = placeable.height
            }
            currentHeightPx = placeable.height.toFloat()
            layout(placeable.width, constraints.constrainHeight(placeable.height)) {
                placeable.placeRelative(0, 0)
            }
        } else {
            if (showFullContent) {
                fullHeightPx = placeable.height
            }
            val h = currentHeightPx.roundToInt().coerceIn(0, maxOf(placeable.height, foldedHeightPx))
            layout(placeable.width, constraints.constrainHeight(h)) {
                placeable.placeRelative(0, 0)
            }
        }
    }
}

internal fun detectProcessArgumentLanguage(key: String, value: String, fileLanguageHint: String = ""): String {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return "text"
    if ((trimmed.startsWith("{") && trimmed.endsWith("}")) ||
        (trimmed.startsWith("[") && trimmed.endsWith("]")) ||
        trimmed == "true" ||
        trimmed == "false" ||
        trimmed == "null" ||
        jsonScalarNumberRegex.matches(trimmed)
    ) {
        return "json"
    }
    val lowerKey = key.lowercase(Locale.ROOT)
    if (lowerKey in setOf("command", "commandline", "cmd", "script", "shell")) return "bash"
    if (lowerKey in setOf("diff", "patch")) return "diff"
    if (fileLanguageHint.isNotBlank() &&
        lowerKey in setOf("code", "content", "new_string", "old_string", "newstring", "oldstring", "replacement", "target")
    ) {
        return fileLanguageHint
    }
    return "text"
}

internal fun detectProcessOutputLanguage(item: ConversationItem, text: String): String {
    if (item.kind == "fileChange") return "diff"
    val trimmed = text.trimStart()
    if (trimmed.startsWith("diff --git ") ||
        (trimmed.contains("\n@@ -") && (trimmed.contains("\n+++ ") || trimmed.contains("\n--- ")))
    ) {
        return "diff"
    }
    return "output"
}

private fun detectProcessRawInputLanguage(item: ConversationItem, cli: String, text: String): String {
    val trimmed = text.trim()
    if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
        return "json"
    }
    val lang = processInputLanguage(item, cli)
    return if (lang == "params" || lang == "参数") "text" else lang
}

private val ZERO_VIEWPORT_PROVIDER: () -> Float = { 0f }

internal class WindowViewportTracker(
    private val fallbackHeightPx: Float,
) {
    var windowTopPx by mutableFloatStateOf(0f)
        private set
    var windowHeightPx by mutableFloatStateOf(0f)
        private set
    private var initialized = false
    private var lastCoords: LayoutCoordinates? = null

    fun update(coords: LayoutCoordinates, frozen: Boolean) {
        lastCoords = coords
        if (!coords.isAttached) return
        if (frozen && initialized) return
        applyCoordinates(coords)
    }

    fun refreshIfAttached() {
        val coords = lastCoords ?: return
        if (coords.isAttached) applyCoordinates(coords)
    }

    private fun applyCoordinates(coords: LayoutCoordinates) {
        val nextTop = coords.positionInWindow().y
        val nextHeight = coords.findRootCoordinates().size.height.toFloat()
        if (!initialized || abs(nextTop - windowTopPx) >= 2f) {
            windowTopPx = nextTop
        }
        if (!initialized || abs(nextHeight - windowHeightPx) >= 2f) {
            windowHeightPx = nextHeight
        }
        initialized = true
    }

    fun viewportTopPx(): Float = (-windowTopPx).coerceAtLeast(0f)

    fun viewportHeightPx(): Float {
        val h = if (windowHeightPx > 1f) windowHeightPx else fallbackHeightPx
        return if (windowTopPx > 0f) (h - windowTopPx).coerceAtLeast(h * 0.25f) else h
    }
}

@Composable
internal fun rememberWindowViewportTracker(): WindowViewportTracker {
    val density = LocalDensity.current
    val fallbackHeightPx = with(density) { 640.dp.toPx() }
    return remember(fallbackHeightPx) { WindowViewportTracker(fallbackHeightPx) }
}

@Composable
private fun ProcessSpringReveal(
    expanded: Boolean,
    previewFraction: Float? = null,
    collapsedContent: (@Composable () -> Unit)? = null,
    fractionProvider: (() -> Float)? = null,
    keepDetailComposed: Boolean = false,
    slide: Boolean = true,
    suspendSelectionAndViewport: Boolean = true,
    content: @Composable () -> Unit,
) {
    val parentSelectionEnabled = LocalCodeSelectionEnabled.current
    val parentViewportFrozen = LocalCodeViewportFrozen.current
    val parentInteractive = LocalSessionInteractive.current
    val wasInitiallyCollapsed = remember { !expanded && (previewFraction ?: 0f) <= 0f }
    var retainedCollapsed by remember { mutableStateOf(collapsedContent) }
    if (collapsedContent != null) retainedCollapsed = collapsedContent
    var detailEverVisible by remember {
        mutableStateOf(expanded || (previewFraction ?: 0f) > 0f)
    }
    if (expanded) detailEverVisible = true
    if (!detailEverVisible && !expanded && collapsedContent == null && retainedCollapsed == null && previewFraction == null && fractionProvider == null) {
        return
    }
    val revealAnim = if (previewFraction == null && fractionProvider == null) {
        val anim = remember { Animatable(if (wasInitiallyCollapsed) 0f else 1f, Float.VectorConverter, PROCESS_REVEAL_EPSILON) }
        LaunchedEffect(expanded) {
            val target = if (expanded) 1f else 0f
            if (abs(anim.value - target) > PROCESS_REVEAL_EPSILON) {
                anim.animateTo(target, revealSpring())
            } else if (anim.value != target) {
                anim.snapTo(target)
            }
        }
        anim
    } else null
    val currentFraction: () -> Float = remember(previewFraction, fractionProvider, revealAnim) {
        {
            (previewFraction ?: fractionProvider?.invoke() ?: revealFraction(revealAnim?.value ?: 0f)).coerceIn(0f, 1f)
        }
    }
    val excerptAnim = remember { Animatable(0f, Float.VectorConverter, 0.5f) }
    var excerptTargetPx by remember { mutableIntStateOf(0) }
    var excerptCurrentPx by remember { mutableFloatStateOf(0f) }
    val hasCollapsedNow = collapsedContent != null
    val excerptVisible = hasCollapsedNow || retainedCollapsed != null
    val latestCollapsed by rememberUpdatedState(collapsedContent)
    if (excerptVisible && previewFraction == null) {
        LaunchedEffect(Unit) {
            snapshotFlow { (latestCollapsed != null) to excerptTargetPx }
                .distinctUntilChanged()
                .collectLatest { (hasCollapsed, targetPx) ->
                    val targetFloat = if (hasCollapsed) targetPx.toFloat() else 0f
                    if (abs(excerptAnim.value - excerptCurrentPx) > 1f) {
                        excerptAnim.snapTo(excerptCurrentPx)
                    }
                    if (abs(excerptCurrentPx - targetFloat) > 0.5f) {
                        excerptAnim.animateTo(targetFloat, revealPxSpring()) {
                            excerptCurrentPx = value
                        }
                    }
                    excerptCurrentPx = targetFloat
                    if (!hasCollapsed && excerptCurrentPx <= 0.5f) {
                        retainedCollapsed = null
                    }
                }
        }
    }
    val detailShowing by remember(expanded, previewFraction, currentFraction) {
        derivedStateOf { spatialContentVisible(expanded, currentFraction()) }
    }
    if (detailShowing) detailEverVisible = true
    val composeDetail = if (keepDetailComposed && detailEverVisible) true else detailShowing
    val settledVisible by remember(expanded, currentFraction) {
        derivedStateOf { expanded && currentFraction() >= 0.99f }
    }
    val turnReaders = LocalTurnLayoutReaders.current
    val lastLayoutState = remember { IntArray(1) { -1 } }
    val layoutStateBits = (if (expanded) 1 else 0) or (if (hasCollapsedNow) 2 else 0) or (if (composeDetail) 4 else 0) or (if (excerptVisible) 8 else 0)
    if (turnReaders != null && lastLayoutState[0] != layoutStateBits) {
        SideEffect {
            lastLayoutState[0] = layoutStateBits
            (turnReaders as? ObservableReaderSet<*>)?.invalidate()
        }
    }
    if (turnReaders != null && (composeDetail || excerptVisible)) {
        DisposableEffect(turnReaders, currentFraction) {
            val reader: () -> Any? = { currentFraction() + excerptCurrentPx }
            turnReaders.add(reader)
            onDispose { turnReaders.remove(reader) }
        }
    }
    val turnAnimReaders = LocalTurnAnimatingReaders.current
    if (turnAnimReaders != null && (composeDetail || excerptVisible)) {
        val latestExpanded by rememberUpdatedState(expanded)
        val latestPreview by rememberUpdatedState(previewFraction)
        DisposableEffect(turnAnimReaders, currentFraction) {
            val animReader: () -> Boolean = {
                if (latestPreview != null) {
                    false
                } else {
                    val targetF = if (latestExpanded) 1f else 0f
                    val mainAnimating = abs(currentFraction() - targetF) > PROCESS_REVEAL_EPSILON
                    val targetExcerpt = if (latestCollapsed != null) excerptTargetPx.toFloat() else 0f
                    val hasExcerpt = latestCollapsed != null || retainedCollapsed != null
                    val excerptAnimating = hasExcerpt && abs(excerptCurrentPx - targetExcerpt) > 0.5f
                    mainAnimating || excerptAnimating
                }
            }
            turnAnimReaders.add(animReader)
            onDispose { turnAnimReaders.remove(animReader) }
        }
    }
    val slideRangePx = remember { IntArray(1) }
    if (composeDetail || excerptVisible) {
        Layout(
            content = {
                if (composeDetail) {
                    Box(
                        Modifier
                            .layoutId("detail")
                            .graphicsLayer {
                                val f = currentFraction()
                                alpha = if (!excerptVisible) f else ((f - .25f) / .75f).coerceIn(0f, 1f)
                                translationY = if (slide) -(1f - f) * slideRangePx[0] else 0f
                            }
                            .then(if (detailShowing) Modifier else Modifier.clearAndSetSemantics {}),
                    ) {
                        if (suspendSelectionAndViewport) {
                            CompositionLocalProvider(
                                LocalSessionInteractive provides (parentInteractive && expanded),
                                LocalCodeSelectionEnabled provides (parentSelectionEnabled && settledVisible),
                                LocalCodeViewportFrozen provides (parentViewportFrozen || !settledVisible),
                            ) {
                                content()
                            }
                        } else {
                            CompositionLocalProvider(
                                LocalSessionInteractive provides (parentInteractive && expanded),
                            ) {
                                content()
                            }
                        }
                    }
                }
                val activeCollapsed = collapsedContent ?: retainedCollapsed
                if (activeCollapsed != null) {
                    Box(
                        Modifier
                            .layoutId("excerpt")
                            .graphicsLayer {
                                val f = currentFraction()
                                val collapseFade = if (!hasCollapsedNow && excerptTargetPx > 0 && previewFraction == null) {
                                    (excerptCurrentPx / excerptTargetPx.toFloat()).coerceIn(0f, 1f)
                                } else 1f
                                alpha = (1f - f / .25f).coerceIn(0f, 1f) * collapseFade
                            }
                            .then(if (expanded) Modifier.clearAndSetSemantics {} else Modifier),
                    ) { activeCollapsed() }
                }
            },
            modifier = Modifier.clipToBounds(),
        ) { children, constraints ->
            val loose = constraints.copy(minHeight = 0)
            val f = currentFraction()
            val measureDetail = expanded || f > 0f
            val child = if (measureDetail) children.firstOrNull { it.layoutId == "detail" }?.measure(loose) else null
            val excerpt = children.firstOrNull { it.layoutId == "excerpt" }?.measure(loose)
            val measuredExcerptH = excerpt?.height ?: 0
            if (hasCollapsedNow) {
                excerptTargetPx = measuredExcerptH
                excerptCurrentPx = measuredExcerptH.toFloat()
            }
            val collapsedHeight = if (previewFraction != null) {
                if (hasCollapsedNow) measuredExcerptH else 0
            } else {
                excerptCurrentPx.roundToInt().coerceIn(0, maxOf(measuredExcerptH, excerptTargetPx))
            }
            val detailHeight = child?.height ?: collapsedHeight
            val height = (collapsedHeight + (detailHeight - collapsedHeight) * f).roundToInt()
            val width = maxOf(child?.width ?: 0, excerpt?.width ?: 0, constraints.minWidth)
            val detailAlpha = if (!excerptVisible) f else ((f - .25f) / .75f).coerceIn(0f, 1f)
            val excerptAlpha = (1f - f / .25f).coerceIn(0f, 1f)
            val maxSlidePx = if (slide) minOf((detailHeight - collapsedHeight).coerceAtLeast(0), 20.dp.roundToPx()) else 0
            slideRangePx[0] = maxSlidePx
            layout(width, constraints.constrainHeight(height)) {
                if (excerptAlpha > 0f && collapsedHeight > 0) excerpt?.placeRelative(0, 0)
                if (child != null && (detailAlpha > 0f || (keepDetailComposed && !excerptVisible && f > 0f))) {
                    child.placeRelative(0, 0)
                }
            }
        }
    }
}

@Composable
internal fun ProcessDetailReveal(
    expanded: Boolean,
    previewFraction: Float? = null,
    collapsedContent: (@Composable () -> Unit)? = null,
    externalFractionProvider: (() -> Float)? = null,
    content: @Composable () -> Unit,
) {
    val existingRegistry = LocalActiveTextSelectionRegistry.current
    val revealBody: @Composable () -> Unit = {
        ProcessSpringReveal(
            expanded = expanded,
            previewFraction = previewFraction,
            collapsedContent = collapsedContent,
            fractionProvider = externalFractionProvider,
            slide = true,
            suspendSelectionAndViewport = true,
            content = content,
        )
    }
    if (existingRegistry == null) {
        val fallbackRegistry = remember { ActiveTextSelectionRegistry() }
        CompositionLocalProvider(LocalActiveTextSelectionRegistry provides fallbackRegistry) {
            revealBody()
        }
    } else {
        revealBody()
    }
}

@Composable
internal fun ProcessGroup(
    entries: List<ConversationItem>,
    initiallyExpanded: Boolean = false,
    initiallyOpenItem: String? = null,
    previewDetailFraction: Float? = null,
    previewDetailClosing: Boolean = false,
    previewGroupFraction: Float? = null,
    cli: String = "Codex",
    animateInitialArrival: Boolean = false,
    durationKey: String? = null,
    durationMsOverride: Long? = null,
    fallbackDurationMs: Long? = null,
    turnOpen: Boolean = false,
    expansionState: ProcessGroupExpansionState? = null,
    taskPlan: TaskPlan? = null,
    taskPlanRunning: Boolean = false,
    taskPlanIdentity: String = "",
) {
    val expansion = expansionState ?: remember(initiallyExpanded, initiallyOpenItem, previewDetailClosing) {
        ProcessGroupExpansionState(
            initialGroupExpanded = initiallyExpanded,
            initialOpenItem = initiallyOpenItem.takeUnless { previewDetailClosing },
        )
    }
    val expanded = expansion.groupExpanded
    val entryState = rememberSaveableStateHolder()
    val langCode = LumaI18n.langCode()
    val colors = MaterialTheme.colorScheme
    val palette = remember(colors) { processRowPalette(colors) }
    val inspection = LocalInspectionMode.current
    val localDurationId = remember { nextStandaloneDurationId.incrementAndGet() }
    val effectiveDurationKey = durationKey ?: "standalone:$localDurationId"
    val hasActiveEntries = processGroupHasActive(entries, turnOpen = turnOpen)
    val liveStoreDurationMs = if (inspection) null else ProcessDurationStore.observe(effectiveDurationKey, hasActiveEntries)
    val recordedDurationMs = durationMsOverride ?: liveStoreDurationMs ?: fallbackDurationMs
    val summaryEmphasis = if (hasActiveEntries) palette.activeGroupTitle else palette.emphasis
    val summary = remember(entries, cli, langCode, recordedDurationMs, turnOpen, summaryEmphasis) {
        processSummaryText(
            processGroupSummary(entries, cli, recordedDurationMs, turnOpen),
            summaryEmphasis,
        )
    }
    var groupIntroduced by rememberSaveable { mutableStateOf(!animateInitialArrival) }
    LaunchedEffect(Unit) { groupIntroduced = true }
    val animatedFractionState = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = revealSpring(),
        label = "process-group-reveal",
    )
    val groupFractionProvider: () -> Float = remember(previewGroupFraction, animatedFractionState) {
        { (previewGroupFraction ?: revealFraction(animatedFractionState.value)).coerceIn(0f, 1f) }
    }
    val entryRenderKeys = remember(entries) { uniqueProcessRenderKeys(entries.map { it.id }) }
    val settledEntryIds = remember { HashSet<String>().apply { addAll(entryRenderKeys) } }
    val prevEntryIds = remember { ArrayList<String>(entryRenderKeys.size).apply { addAll(entryRenderKeys) } }
    val entryKeysChanged = prevEntryIds.isNotEmpty() && prevEntryIds != entryRenderKeys
    if (entryKeysChanged) {
        val currentIds = entryRenderKeys.toHashSet()
        val prevIdSet = prevEntryIds.toHashSet()
        entries.forEachIndexed { idx, entry ->
            val oldId = prevEntryIds.getOrNull(idx)
            val currentKey = entryRenderKeys[idx]
            if (oldId != null && oldId != currentKey && oldId !in currentIds && currentKey !in prevIdSet) {
                settledEntryIds.add(currentKey)
                expansion.remapEntryId(oldId, entry.id)
            }
        }
    }
    SideEffect {
        if (entryKeysChanged || prevEntryIds.size != entryRenderKeys.size) {
            settledEntryIds.addAll(entryRenderKeys)
            prevEntryIds.clear()
            prevEntryIds.addAll(entryRenderKeys)
        }
    }
    val hasPinnedEntries by remember(entries, expansion) {
        derivedStateOf { entries.any { expansion.isItemPinned(it.id) } }
    }
    val planRetained = taskPlan != null && taskPlanRunning
    val bandTargetVisible by remember(entries, expansion, expanded, initiallyOpenItem, previewDetailFraction) {
        derivedStateOf {
            expanded || entries.any { entry ->
                val retained = processEntryRetained(entry) || expansion.isItemPinned(entry.id)
                retained && (
                    expansion.isItemExpanded(entry.id) ||
                        (initiallyOpenItem == entry.id && (previewDetailFraction ?: 0f) > 0f)
                    )
            }
        }
    }
    val bandAlphaState = animateFloatAsState(
        targetValue = if (bandTargetVisible) 1f else 0f,
        animationSpec = revealSpring(),
        label = "process-band-alpha",
    )
    val bandAlphaProvider: () -> Float = remember(previewGroupFraction, bandTargetVisible, bandAlphaState) {
        {
            if (previewGroupFraction != null) {
                if (bandTargetVisible) previewGroupFraction.coerceIn(0f, 1f) else 0f
            } else {
                bandAlphaState.value.coerceIn(0f, 1f)
            }
        }
    }
    val everVisibleHolder = remember { BooleanArray(1) }
    if (!everVisibleHolder[0] && (
            expanded ||
                (previewGroupFraction ?: 0f) > 0f ||
                hasPinnedEntries ||
                entries.any { processEntryRetained(it) } ||
                planRetained
            )
    ) {
        everVisibleHolder[0] = true
    }
    val childrenEverVisible = everVisibleHolder[0]
    val entryRenderKeyByRef = if (childrenEverVisible) {
        remember(entries, entryRenderKeys) {
            IdentityHashMap<ConversationItem, String>(entries.size).apply {
                entries.forEachIndexed { idx, item -> put(item, entryRenderKeys[idx]) }
            }
        }
    } else null
    fun renderKeyOf(entry: ConversationItem): String = entryRenderKeyByRef?.get(entry) ?: entry.id
    val arrivalStates: Map<String, State<Float>> = if (childrenEverVisible) {
        var dynamicArrivals: HashMap<String, State<Float>>? = null
        for (idx in entries.indices) {
            val renderKey = entryRenderKeys[idx]
            key(renderKey) {
                val initiallySettled = remember(renderKey) { renderKey in settledEntryIds }
                if (!initiallySettled) {
                    var introduced by rememberSaveable(renderKey) { mutableStateOf(false) }
                    val arrivalState = animateFloatAsState(
                        targetValue = if (introduced) 1f else 0f,
                        animationSpec = revealSpring(),
                        label = "process-arrival-reveal",
                    )
                    LaunchedEffect(Unit) { introduced = true }
                    val map = dynamicArrivals ?: HashMap<String, State<Float>>(4).also { dynamicArrivals = it }
                    map[renderKey] = arrivalState
                }
            }
        }
        dynamicArrivals ?: emptyMap()
    } else emptyMap()
    val retentionStates: Map<String, State<Float>> = if (childrenEverVisible) {
        var dynamicRetentions: HashMap<String, State<Float>>? = null
        for (idx in entries.indices) {
            val entry = entries[idx]
            val renderKey = entryRenderKeys[idx]
            key(renderKey) {
                val targetRetained = processEntryRetained(entry) || expansion.isItemPinned(entry.id)
                var everDynamic by remember(renderKey) { mutableStateOf(targetRetained) }
                if (targetRetained) everDynamic = true
                if (everDynamic) {
                    val retainedState = animateFloatAsState(
                        targetValue = if (targetRetained) 1f else 0f,
                        animationSpec = revealSpring(),
                        label = "process-completion-reveal",
                    )
                    val map = dynamicRetentions ?: HashMap<String, State<Float>>(4).also { dynamicRetentions = it }
                    map[renderKey] = retainedState
                }
            }
        }
        dynamicRetentions ?: emptyMap()
    } else emptyMap()
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val groupBody: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(LumaCardShape(10.dp))
                    .clickable {
                        onManualLayoutToggle?.invoke()
                        expansion.toggleGroup()
                    }
                    .semantics { stateDescription = (if (hasActiveEntries) tr("进行中 · ", "Running · ") else "") + if (expanded) tr("已展开执行过程", "Expanded steps") else tr("已折叠执行过程", "Collapsed steps") }
                    .padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ProcessGroupIndicator(active = hasActiveEntries, palette = palette)
                Text(
                    summary,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .processRowShimmer(
                            active = hasActiveEntries,
                            shimmerPeak = palette.shimmerPeak,
                            durationMillis = PROCESS_GROUP_TITLE_SHIMMER_DURATION_MS,
                            minBandWidth = 40.dp,
                        ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
                    color = palette.text,
                )
            }
            if (childrenEverVisible) {
                val sharedHeaderMeasurer = rememberTextMeasurer(cacheSize = 64)
                val allSlices = remember(entries, cli, initiallyOpenItem) {
                    groupProcessRunSlices(entries, cli, initiallyOpenItem)
                }
                val latestRetentionStates by rememberUpdatedState(retentionStates)
                val latestArrivalStates by rememberUpdatedState(arrivalStates)
                val sliceSignatures by remember(allSlices, previewGroupFraction, expansion, entryRenderKeyByRef) {
                    derivedStateOf {
                        allSlices.map { slice ->
                            val sliceEntries = slice.entriesList()
                            val retained = sliceEntries.any { processEntryRetained(it) || expansion.isItemPinned(it.id) }
                            val retiring = !retained && sliceEntries.any { revealFraction(latestRetentionStates[renderKeyOf(it)]?.value ?: 0f) > 0f }
                            val arriving = sliceEntries.all { revealFraction(latestArrivalStates[renderKeyOf(it)]?.value ?: 1f) < 1f }
                            Triple(retained, retiring, arriving)
                        }
                    }
                }
                val dynamicRuns = remember(allSlices, sliceSignatures, previewGroupFraction) {
                    buildList<Pair<Boolean, List<ProcessRunSlice>>> {
                        allSlices.forEachIndexed { index, slice ->
                            val (retained, retiring, arriving) = sliceSignatures[index]
                            val previous = lastOrNull()
                            if (!retained && !retiring && !arriving && previous != null && !previous.first &&
                                !sliceSignatures[index - 1].second && !sliceSignatures[index - 1].third
                            ) {
                                this[lastIndex] = previous.copy(second = previous.second + slice)
                            } else {
                                add(retained to listOf(slice))
                            }
                        }
                    }
                }
                val groupTurnReaders = LocalTurnLayoutReaders.current
                val lastDynamicRunsRef = remember { arrayOfNulls<Any>(1) }
                if (groupTurnReaders != null && lastDynamicRunsRef[0] !== dynamicRuns) {
                    SideEffect {
                        lastDynamicRunsRef[0] = dynamicRuns
                        (groupTurnReaders as? ObservableReaderSet<*>)?.invalidate()
                    }
                }
                val cardColors = remember(colors) { processCardColors(colors) }
                val bandStrokeDp = with(LocalDensity.current) { 1f.toDp() }
                CompositionLocalProvider(LocalProcessHeaderMeasurer provides sharedHeaderMeasurer) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .testTag("process-group-band")
                        .semantics { this[ProcessBandVisibleKey] = bandTargetVisible }
                        .drawBehind {
                            val alpha = bandAlphaProvider()
                            if (alpha <= 0.001f || size.width <= 1f || size.height <= 1f) return@drawBehind
                            val radiusPx = 10.dp.toPx()
                            val strokePx = bandStrokeDp.toPx()
                            val half = strokePx / 2f
                            val rectSize = Size(
                                (size.width - strokePx).coerceAtLeast(0f),
                                (size.height - strokePx).coerceAtLeast(0f),
                            )
                            drawRoundRect(
                                color = cardColors.bandSurface.copy(alpha = cardColors.bandSurface.alpha * alpha),
                                cornerRadius = CornerRadius(radiusPx),
                            )
                            drawRoundRect(
                                color = cardColors.bandBorder.copy(alpha = cardColors.bandBorder.alpha * alpha),
                                topLeft = Offset(half, half),
                                size = rectSize,
                                cornerRadius = CornerRadius((radiusPx - half).coerceAtLeast(0f)),
                                style = Stroke(width = strokePx),
                            )
                        }
                        .layout { measurable, constraints ->
                            val hPadPx = 10.dp.roundToPx()
                            val baseVPadPx = 4.dp.roundToPx()
                            val innerMaxW = if (constraints.hasBoundedWidth) {
                                (constraints.maxWidth - hPadPx * 2).coerceAtLeast(0)
                            } else {
                                constraints.maxWidth
                            }
                            val innerMinW = (constraints.minWidth - hPadPx * 2).coerceAtLeast(0).coerceAtMost(innerMaxW)
                            val placeable = measurable.measure(
                                constraints.copy(minWidth = innerMinW, maxWidth = innerMaxW),
                            )
                            val totalW = if (constraints.hasBoundedWidth) {
                                constraints.maxWidth
                            } else {
                                placeable.width + hPadPx * 2
                            }
                            val vPadPx = if (placeable.height == 0) {
                                0
                            } else {
                                minOf(baseVPadPx, (placeable.height / 4).coerceAtLeast(0))
                            }
                            val totalH = if (placeable.height == 0) {
                                0
                            } else {
                                (placeable.height + vPadPx * 2).coerceIn(constraints.minHeight, constraints.maxHeight)
                            }
                            layout(totalW, totalH) {
                                placeable.placeRelative(hPadPx, vPadPx)
                            }
                        },
                ) {
                    dynamicRuns.forEachIndexed { _, (runRetained, runSlices) ->
                        val runRenderKeys = remember(runSlices, entryRenderKeyByRef) {
                            buildList {
                                runSlices.forEach { slice ->
                                    slice.entriesList().forEach { entry ->
                                        add(renderKeyOf(entry))
                                    }
                                }
                            }
                        }
                        val firstId = runRenderKeys.first()
                        key(firstId) {
                            val runVisible = expanded || runRetained
                            val runFractionProvider = remember(firstId, runRenderKeys, runRetained, previewGroupFraction, groupFractionProvider) {
                                {
                                    val gf = groupFractionProvider()
                                    val retMap = latestRetentionStates
                                    val arrMap = latestArrivalStates
                                    var maxRetention = 0f
                                    var maxArrival = 0f
                                    var anyArrival = false
                                    for (i in runRenderKeys.indices) {
                                        val rk = runRenderKeys[i]
                                        val r = revealFraction(retMap[rk]?.value ?: 0f)
                                        if (r > maxRetention) maxRetention = r
                                        val a = revealFraction(arrMap[rk]?.value ?: 1f)
                                        if (!anyArrival || a > maxArrival) {
                                            maxArrival = a
                                            anyArrival = true
                                        }
                                    }
                                    val rf = if (runRetained) 1f else maxOf(gf, maxRetention)
                                    val af = if (anyArrival) maxArrival else 1f
                                    (rf * af).coerceIn(0f, 1f)
                                }
                            }
                            ProcessSpringReveal(
                                expanded = runVisible,
                                previewFraction = previewGroupFraction?.let { runFractionProvider() },
                                fractionProvider = if (previewGroupFraction == null) runFractionProvider else null,
                                keepDetailComposed = false,
                                slide = false,
                                suspendSelectionAndViewport = true,
                            ) {
                                Column(Modifier.fillMaxWidth()) {
                                    runSlices.forEach { slice ->
                                        when (slice) {
                                            is ProcessRunSlice.ReadBatch -> {
                                                val batchId = "read-batch:${renderKeyOf(slice.entries.first())}"
                                                key(batchId) {
                                                    ProcessReadBatchSliceSlot(
                                                        entries = slice.entries,
                                                        batchId = batchId,
                                                        cli = cli,
                                                        entryState = entryState,
                                                        expansion = expansion,
                                                        initiallyOpenItem = initiallyOpenItem,
                                                        previewDetailFraction = previewDetailFraction,
                                                    )
                                                }
                                            }
                                            is ProcessRunSlice.EditGroup -> {
                                                val editGroupId = "edit-group:${renderKeyOf(slice.entries.first())}"
                                                key(editGroupId) {
                                                    Column(Modifier.padding(bottom = 2.dp)) {
                                                        ProcessEditCardGroup(
                                                            entries = slice.entries,
                                                            cli = cli,
                                                            entryState = entryState,
                                                            initiallyOpenItem = initiallyOpenItem,
                                                            previewDetailClosing = previewDetailClosing,
                                                            previewDetailFraction = previewDetailFraction,
                                                            expansion = expansion,
                                                        )
                                                    }
                                                }
                                            }
                                            is ProcessRunSlice.Single -> {
                                                val entry = slice.entry
                                                val entryKey = renderKeyOf(entry)
                                                key(entryKey) {
                                                    ProcessSingleSliceSlot(
                                                        entry = entry,
                                                        entryKey = entryKey,
                                                        cli = cli,
                                                        entryState = entryState,
                                                        expansion = expansion,
                                                        runRetained = runRetained,
                                                        entryRetention = retentionStates[entryKey],
                                                        initiallyOpenItem = initiallyOpenItem,
                                                        previewDetailFraction = previewDetailFraction,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (taskPlan != null) {
                        val planVisible = expanded || planRetained
                        val planFractionProvider = remember(planRetained, groupFractionProvider) {
                            { (if (planRetained) 1f else groupFractionProvider()).coerceIn(0f, 1f) }
                        }
                        ProcessSpringReveal(
                            expanded = planVisible,
                            previewFraction = previewGroupFraction?.let { planFractionProvider() },
                            fractionProvider = if (previewGroupFraction == null) planFractionProvider else null,
                            keepDetailComposed = false,
                            slide = false,
                            suspendSelectionAndViewport = false,
                        ) {
                            entryState.SaveableStateProvider("task-plan:${taskPlan.turnOrdinal}:${taskPlan.source}") {
                                Column(Modifier.fillMaxWidth()) {
                                    TaskPlanTree(
                                        identity = taskPlanIdentity.ifEmpty { effectiveDurationKey },
                                        plan = taskPlan,
                                        running = taskPlanRunning,
                                        indented = false,
                                    )
                                }
                            }
                        }
                    }
                }
                }
            }
        }
    }
    val groupMedia = remember(entries) {
        if (entries.none { it.media.isNotEmpty() || it.images.isNotEmpty() }) emptyList()
        else {
            val bySource = linkedMapOf<String, MediaResource>()
            for (entry in entries) {
                for (resource in messageMedia(entry)) {
                    val previous = bySource[resource.source]
                    if (previous == null || previous.inspectionId != null) bySource[resource.source] = resource
                }
            }
            bySource.values.toList()
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (animateInitialArrival && previewGroupFraction == null) {
            ProcessSpringReveal(
                expanded = groupIntroduced,
                slide = false,
                suspendSelectionAndViewport = false,
            ) {
                groupBody()
            }
        } else {
            groupBody()
        }
        if (groupMedia.isNotEmpty()) {
            MessageMedia(groupMedia)
        }
    }
}

@Composable
private fun ProcessReadBatchSliceSlot(
    entries: List<ConversationItem>,
    batchId: String,
    cli: String,
    entryState: SaveableStateHolder,
    expansion: ProcessGroupExpansionState,
    initiallyOpenItem: String?,
    previewDetailFraction: Float?,
) {
    val batchEntryIds = remember(entries) { entries.map { it.id } }
    val batchExpanded by remember(expansion, batchEntryIds) {
        derivedStateOf { expansion.isAnyExpanded(batchEntryIds) }
    }
    val batchSelectedId by remember(expansion, batchEntryIds, initiallyOpenItem) {
        derivedStateOf { expansion.selectedBatchItem(batchEntryIds, initiallyOpenItem) }
    }
    val onToggle = remember(expansion, batchEntryIds, batchSelectedId) {
        { expansion.toggleItems(batchEntryIds, anchorId = batchSelectedId) }
    }
    val onSelect = remember(expansion, batchEntryIds) {
        { id: String -> expansion.selectBatchItem(batchEntryIds, id) }
    }
    Column(Modifier.padding(bottom = 2.dp)) {
        entryState.SaveableStateProvider(batchId) {
            ProcessReadBatchEntry(
                entries = entries,
                cli = cli,
                expanded = batchExpanded,
                selectedId = batchSelectedId,
                onToggle = onToggle,
                onSelect = onSelect,
                initiallyOpenItem = initiallyOpenItem,
                previewDetailFraction = previewDetailFraction,
            )
        }
    }
}

@Composable
private fun ProcessSingleSliceSlot(
    entry: ConversationItem,
    entryKey: String,
    cli: String,
    entryState: SaveableStateHolder,
    expansion: ProcessGroupExpansionState,
    runRetained: Boolean,
    entryRetention: State<Float>?,
    initiallyOpenItem: String?,
    previewDetailFraction: Float?,
) {
    val isRetiring by remember(entryKey, runRetained, entryRetention) {
        derivedStateOf {
            !runRetained && revealFraction(entryRetention?.value ?: 0f) > 0f
        }
    }
    val itemExpanded by remember(expansion, entry.id) {
        derivedStateOf { expansion.isItemExpanded(entry.id) }
    }
    val onToggle = remember(expansion, entry.id) {
        { expansion.toggleItem(entry.id) }
    }
    Column(Modifier.padding(bottom = 2.dp)) {
        entryState.SaveableStateProvider(entryKey) {
            ProcessEntry(
                entry,
                cli = cli,
                retiring = isRetiring,
                expanded = itemExpanded,
                onToggle = onToggle,
                previewDetailFraction = previewDetailFraction.takeIf { initiallyOpenItem == entry.id },
            )
        }
    }
}

internal fun processEntrySymbol(item: ConversationItem, category: ProcessCategory): MenuSymbol = when {
    item.kind == "reasoning" -> MenuSymbol.LIGHTBULB
    item.kind == "compaction" -> MenuSymbol.COMPRESS
    else -> when (category) {
        ProcessCategory.Terminal -> MenuSymbol.TERMINAL
        ProcessCategory.Edit -> MenuSymbol.EDIT_DOCUMENT
        ProcessCategory.Read -> MenuSymbol.FILE
        ProcessCategory.Search -> MenuSymbol.SEARCH
        ProcessCategory.WebSearch, ProcessCategory.Browse -> MenuSymbol.BROWSER
        ProcessCategory.Image -> MenuSymbol.IMAGE
        ProcessCategory.Tool -> MenuSymbol.TOOLBOX
    }
}

@Composable
private fun ProcessEntry(
    item: ConversationItem,
    cli: String,
    retiring: Boolean = false,
    expanded: Boolean = false,
    onToggle: () -> Unit = {},
    previewDetailFraction: Float? = null,
) {
    if (item.kind == "subAgent") {
        SubAgentEntry(item, initiallyExpanded = expanded, previewDetailFraction = previewDetailFraction, expandedOverride = expanded, onToggle = onToggle)
        return
    }
    val reasoning = item.kind == "reasoning"
    val running = item.outcome == "running"
    val failed = item.outcome == "failed"
    val commandFailureLabel = if (failed && item.kind == "commandExecution") {
        item.commandExitCode?.takeIf { it != 0 }?.let { tr("退出码 $it", "Exit $it") } ?: tr("失败", "Failed")
    } else null
    val colors = MaterialTheme.colorScheme
    val palette = remember(colors) { processRowPalette(colors) }
    val category = remember(item.kind, item.toolKind, item.toolName, item.commandActions, item.input, cli) {
        processCategory(item, cli)
    }
    val labelColor = if (item.hasToolErrorOutput) palette.error else palette.emphasis
    val contextColor = if (item.hasToolErrorOutput) palette.error.copy(alpha = 0.82f) else palette.text
    val label = processEntryLabel(item, cli)
    val symbol = processEntrySymbol(item, category)
    val cleanTitle = remember(
        item.text,
        if (reasoning) item.detail else "",
        item.input,
        item.kind,
        item.toolName,
        item.toolKind,
        item.outcome,
        item.commandActions,
        cli,
    ) {
        processEntryContext(item, cli)
    }
    val detailStyle = MaterialTheme.typography.bodyMedium
    val canExpand = !(reasoning && item.detail.isBlank())
    val needHeaderDedup = !reasoning && canExpand && (expanded || (previewDetailFraction ?: 0f) > 0f)
    val latestNeedHeaderDedup by rememberUpdatedState(needHeaderDedup)
    val headerMemo = remember(item.id) { HeaderLayoutMemo() }
    var headerLayoutRevision by remember(item.id, cleanTitle) { mutableIntStateOf(0) }
    val retainedHeaderDetail = remember(item.id, cleanTitle) { arrayOfNulls<String>(1) }
    val effectiveHeaderDetail = if (needHeaderDedup) {
        headerLayoutRevision
        val detailMeasurer = LocalProcessHeaderMeasurer.current ?: rememberTextMeasurer(cacheSize = 32)
        val naturalDetailWidthPx = remember(cleanTitle, detailStyle, detailMeasurer) {
            if (cleanTitle.isBlank() || '\n' in cleanTitle || '\r' in cleanTitle) {
                0
            } else {
                detailMeasurer.measure(
                    text = cleanTitle,
                    style = detailStyle,
                    softWrap = false,
                    maxLines = 1,
                ).size.width
            }
        }
        val detailFits = if (!headerMemo.valid || headerMemo.measuredTitle != cleanTitle) {
            true
        } else {
            val widthFits = headerMemo.maxWidthPx !in 1 until Int.MAX_VALUE || naturalDetailWidthPx <= headerMemo.maxWidthPx
            !headerMemo.hasVisualOverflow && headerMemo.notEllipsized && headerMemo.lineEndFits && widthFits
        }
        cleanTitle.takeIf { detailFits && it.isNotBlank() && '\n' !in it && '\r' !in it }.also {
            retainedHeaderDetail[0] = it
        }
    } else {
        retainedHeaderDetail[0]
    }
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val anchorHost = LocalConversationViewportAnchor.current
    val headerCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    DisposableEffect(Unit) {
        onDispose { headerCoords[0] = null }
    }
    fun collapseEntry(inlineFolds: List<ProcessInlineFoldEntry> = emptyList()) {
        collapseProcessBody(anchorHost, onManualLayoutToggle, headerCoords, inlineFolds, onClose = onToggle)
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .onPlaced { headerCoords[0] = it }
                .clip(RoundedCornerShape(8.dp))
                .let { mod ->
                    if (canExpand) {
                        mod
                            .clickable {
                                onManualLayoutToggle?.invoke()
                                onToggle()
                            }
                            .semantics {
                                this[ProcessRowIconKey] = symbol
                                this[ProcessRowTintKey] = labelColor
                                stateDescription = (if (running) tr("进行中 · ", "Running · ") else "") + if (expanded) tr("收起$label", "Collapse $label") else tr("展开$label", "Expand $label")
                            }
                    } else {
                        mod.semantics {
                            this[ProcessRowIconKey] = symbol
                            this[ProcessRowTintKey] = labelColor
                            if (running) stateDescription = tr("进行中", "Running")
                        }
                    }
                }
                .processRowShimmer(active = running, shimmerPeak = palette.shimmerPeak)
                .padding(horizontal = 4.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CompositionLocalProvider(LocalContentColor provides labelColor) {
                MenuIcon(symbol, size = 16.dp)
            }
            if (cleanTitle.isBlank()) {
                Text(
                    label,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = labelColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        label,
                        modifier = Modifier.widthIn(max = 160.dp),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        cleanTitle,
                        modifier = Modifier.weight(1f),
                        style = detailStyle,
                        color = contextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { layout ->
                            val maxWidthPx = layout.layoutInput.constraints.maxWidth
                            val lineEndFits = layout.lineCount > 0 && layout.getLineEnd(layout.lineCount - 1) >= cleanTitle.length
                            val notEllipsized = layout.lineCount == 0 || !layout.isLineEllipsized(0)
                            val overflow = layout.hasVisualOverflow
                            val changed = !headerMemo.valid ||
                                headerMemo.measuredTitle != cleanTitle ||
                                headerMemo.maxWidthPx != maxWidthPx ||
                                headerMemo.hasVisualOverflow != overflow ||
                                headerMemo.lineEndFits != lineEndFits ||
                                headerMemo.notEllipsized != notEllipsized
                            if (changed) {
                                headerMemo.measuredTitle = cleanTitle
                                headerMemo.maxWidthPx = maxWidthPx
                                headerMemo.hasVisualOverflow = overflow
                                headerMemo.lineEndFits = lineEndFits
                                headerMemo.notEllipsized = notEllipsized
                                headerMemo.valid = true
                                if (latestNeedHeaderDedup) {
                                    headerLayoutRevision++
                                }
                            }
                        },
                    )
                }
            }
            if (commandFailureLabel != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CompositionLocalProvider(LocalContentColor provides palette.error) {
                        MenuIcon(MenuSymbol.WARNING, size = 14.dp)
                    }
                    Text(
                        commandFailureLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.error,
                        maxLines = 1,
                    )
                }
            }
        }
        val detailNeededNow = running || retiring || expanded || previewDetailFraction != null
        var detailEverNeeded by remember(item.id) { mutableStateOf(detailNeededNow) }
        if (detailNeededNow) detailEverNeeded = true
        val displayDetail = remember(item.detail, reasoning, detailEverNeeded) {
            if (!detailEverNeeded) "" else if (reasoning) item.detail else sanitizeProcessToolDetail(item.detail)
        }
        val liveExcerptText = remember(displayDetail, running, retiring) {
            if ((running || retiring) && displayDetail.isNotBlank()) processLiveExcerpt(displayDetail, maxChars = 2400) else ""
        }
        val entryTurnReaders = LocalTurnLayoutReaders.current
        val lastEntryLayoutKey = remember(item.id) { arrayOfNulls<Any>(2) }
        val entryLayoutFlags = (if (expanded) 1 else 0) or (if (retiring) 2 else 0) or (if (running) 4 else 0)
        if (entryTurnReaders != null && (lastEntryLayoutKey[0] != entryLayoutFlags || lastEntryLayoutKey[1] !== liveExcerptText)) {
            SideEffect {
                lastEntryLayoutKey[0] = entryLayoutFlags
                lastEntryLayoutKey[1] = liveExcerptText
                (entryTurnReaders as? ObservableReaderSet<*>)?.invalidate()
            }
        }
        ProcessDetailReveal(
            expanded = canExpand && expanded,
            previewFraction = previewDetailFraction,
            collapsedContent = if ((running || retiring) && liveExcerptText.isNotBlank()) {
                {
                    LiveExcerpt(
                        liveExcerptText,
                        Modifier.padding(start = 28.dp, bottom = 6.dp),
                        fontFamily = if (reasoning) null else terminalFont(),
                        color = contextColor,
                    )
                }
            } else null,
        ) {
            val readPreview = if (!reasoning && category == ProcessCategory.Read && !failed && hasProcessReadPreview(item)) {
                remember(item, cli) {
                    parseProcessReadPreview(item, cli)
                }
            } else null
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
            ) {
                if (reasoning) {
                    if (item.detail.isNotBlank()) {
                        val reasoningMarkdown = rememberMarkdownPresentation(
                            identity = "reasoning:${item.id}",
                            source = item.detail,
                            complete = !running,
                        )
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .tapToCollapseToolBody(enabled = canExpand && expanded) {
                                    collapseEntry()
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            NativeMarkdown(item.detail, presentation = reasoningMarkdown)
                        }
                    }
                } else if (readPreview != null && (readPreview.fileName.isNotBlank() || item.detail.isNotBlank())) {
                    ProcessSingleReadPreviewCard(
                        item = item,
                        preview = readPreview,
                        bodyTapEnabled = canExpand && expanded,
                        onCollapse = ::collapseEntry,
                    )
                } else {
                    ProcessToolDetailCard(
                        item = item,
                        cli = cli,
                        displayDetail = displayDetail,
                        running = running,
                        headerDetail = effectiveHeaderDetail,
                        bodyTapEnabled = canExpand && expanded,
                        onCollapse = ::collapseEntry,
                    )
                }
            }
        }
    }
}

@Composable
internal fun Modifier.horizontalScrollBoundary(horizontal: ScrollState): Modifier =
    nestedScroll(remember(horizontal) {
        CodeBlockScrollBoundary(
            canScrollVertically = { false },
            canScrollHorizontally = {
                horizontal.maxValue < Int.MAX_VALUE && (horizontal.canScrollForward || horizontal.canScrollBackward)
            },
            canScrollVerticallyInDirection = { false },
            canScrollHorizontallyInDirection = { deltaX ->
                if (horizontal.maxValue == Int.MAX_VALUE) {
                    false
                } else if (deltaX < 0f) {
                    horizontal.canScrollForward
                } else if (deltaX > 0f) {
                    horizontal.canScrollBackward
                } else {
                    false
                }
            },
        )
    })

@Composable
internal fun ProcessCardFooterButton(
    label: String,
    tint: Color,
    dividerColor: Color,
    background: Color = Color.Transparent,
    icon: MenuSymbol? = null,
    trailingChevron: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().background(background)) {
        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
        Row(
            modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics { if (icon != null) this[ProcessFooterIconKey] = icon }
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (icon != null) {
                CompositionLocalProvider(LocalContentColor provides tint) {
                    MenuIcon(icon, size = 15.dp)
                }
            }
            Text(
                label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (trailingChevron) {
                CompositionLocalProvider(LocalContentColor provides tint.copy(alpha = 0.76f)) {
                    MenuIcon(MenuSymbol.DOWN, size = 16.dp, rotationDegrees = -90f)
                }
            }
        }
    }
}

@Composable
internal fun FoldedProcessText(
    text: String,
    foldKey: String,
    style: TextStyle,
    textColor: Color,
    cardColors: ProcessCardColors,
    viewerTitle: String,
    viewerSubtitle: String = "",
    viewerLanguage: String = "text",
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    leadingIcon: MenuSymbol? = null,
    leadingIconTint: Color = textColor,
    textTag: String? = null,
    colors: ColorScheme = MaterialTheme.colorScheme,
    highlightLanguage: String = viewerLanguage,
    streaming: Boolean = false,
    fullFileTarget: ProcessFileTarget? = null,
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
    val viewportTracker = rememberWindowViewportTracker()
    val viewportFrozen = LocalCodeViewportFrozen.current
    SideEffect {
        if (!viewportFrozen) viewportTracker.refreshIfAttached()
    }

    Column(modifier.fillMaxWidth()) {
        ProcessFoldHeightContainer(expanded = canExpandInline && expanded) { showFullContent ->
            val displayedText = if (!fold.truncated || showFullContent) text else fold.foldedText
            Row(
                Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { coords ->
                        viewportTracker.update(coords, frozen = viewportFrozen)
                    }
                    .padding(contentPadding),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (leadingIcon != null) {
                    Box(Modifier.padding(top = 2.dp)) {
                        CompositionLocalProvider(LocalContentColor provides leadingIconTint) {
                            MenuIcon(leadingIcon, size = 14.dp)
                        }
                    }
                }
                Box(Modifier.weight(1f)) {
                    ConditionalLumaSelectionContainer {
                        ViewportWrappedCode(
                            lineTable = remember(displayedText) { buildCodeLineTable(displayedText) },
                            visibleEnd = displayedText.length,
                            language = highlightLanguage,
                            colors = colors,
                            style = style,
                            streamingHint = streaming,
                            viewportTopPx = viewportTracker::viewportTopPx,
                            viewportHeightPx = viewportTracker::viewportHeightPx,
                            showSoftWrapIndicators = false,
                            wrapIndicatorColor = Color.Transparent,
                            contentPaddingStart = 0.dp,
                            contentPaddingEnd = 0.dp,
                            textColor = textColor,
                            textTag = textTag,
                            showSoftWrapGutter = false,
                        )
                    }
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
                    modifier = Modifier.testTag("process-fold-toggle"),
                    onClick = {
                        onManualLayoutToggle?.invoke()
                        expanded = !expanded
                    },
                )
            } else if (fullFileTarget == null) {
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
                    modifier = Modifier.testTag("process-fold-open-viewer"),
                    onClick = {
                        viewerActions?.previewTextContent(
                            title = viewerTitle,
                            subtitle = viewerSubtitle,
                            text = text,
                            languageHint = viewerLanguage,
                        )
                    },
                )
            }
        }
    }
}

private val processScalarArgument = Regex("^(-?\\d+(\\.\\d+)?|true|false|null)$")

internal fun isProcessScalarArgument(value: String): Boolean =
    value.length <= 24 && processScalarArgument.matches(value.trim())

@Composable
private fun ProcessToolArgumentsList(
    entries: List<ProcessToolArgument>,
    itemId: String,
    colors: ColorScheme,
    cardColors: ProcessCardColors,
    codeStyle: TextStyle,
    viewerTitle: String,
    fileLanguageHint: String = "",
    testTag: String? = null,
    inlineFolds: MutableList<ProcessInlineFoldEntry>? = null,
) {
    val keyStyle = MaterialTheme.typography.bodySmall.copy(
        fontWeight = FontWeight.Medium,
        lineHeight = 19.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
    )
    val dark = codePaletteDark(colors)
    val codePal = codePalette(dark)
    val density = LocalDensity.current
    val keyMeasurer = rememberTextMeasurer(cacheSize = 16)
    val singleEntries = remember(entries) { entries.filterNot { it.multiline } }
    val scalarCard = remember(singleEntries) { singleEntries.isNotEmpty() && singleEntries.all { isProcessScalarArgument(it.value) } }
    val keyWidths = remember(singleEntries, keyStyle, density) {
        singleEntries.associate {
            it.key to with(density) { keyMeasurer.measure(it.key, keyStyle, softWrap = false, maxLines = 1).size.width.toDp() }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maxKeyWidth = maxOf(56.dp, (maxWidth - 34.dp) * 0.45f)
        val keyColWidth = (keyWidths.values.filter { it <= maxKeyWidth + 0.5.dp }.maxOrNull() ?: 56.dp).coerceIn(56.dp, maxKeyWidth)
        Column(
            Modifier
                .fillMaxWidth()
                .let { if (testTag != null) it.testTag(testTag) else it }
                .padding(vertical = 4.dp),
        ) {
            entries.forEach { arg ->
                val argLanguage = remember(arg.key, arg.value, fileLanguageHint) {
                    detectProcessArgumentLanguage(arg.key, arg.value, fileLanguageHint)
                }
                if (!arg.multiline) {
                    val tokenIndex = rememberCodeTokenIndex(arg.value, argLanguage, streamingHint = false)
                    val annotatedValue = remember(arg.value, tokenIndex, dark) {
                        if (tokenIndex != null) {
                            tokenIndex.slice(arg.value, 0, arg.value.length, codePal)
                        } else {
                            AnnotatedString(arg.value)
                        }
                    }
                    val scalar = scalarCard
                    val stacked = !scalar && (keyWidths[arg.key] ?: 0.dp) > maxKeyWidth + 0.5.dp
                    if (stacked) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(
                                arg.key,
                                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
                                style = keyStyle,
                                color = cardColors.mutedText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            ConditionalLumaSelectionContainer {
                                Text(
                                    text = annotatedValue,
                                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 4.dp),
                                    fontFamily = codeStyle.fontFamily,
                                    style = codeStyle,
                                    color = cardColors.primaryText,
                                    softWrap = true,
                                )
                            }
                        }
                    } else Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            arg.key,
                            modifier = if (scalar) Modifier.weight(1f) else Modifier.width(keyColWidth),
                            style = keyStyle,
                            color = cardColors.mutedText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (scalar) {
                            ConditionalLumaSelectionContainer {
                                Text(
                                    text = annotatedValue,
                                    fontFamily = codeStyle.fontFamily,
                                    style = codeStyle,
                                    color = cardColors.primaryText,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        } else Box(Modifier.weight(1f)) {
                            ConditionalLumaSelectionContainer {
                                Text(
                                    text = annotatedValue,
                                    modifier = Modifier.fillMaxWidth(),
                                    fontFamily = codeStyle.fontFamily,
                                    style = codeStyle,
                                    color = cardColors.primaryText,
                                    softWrap = true,
                                )
                            }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            arg.key,
                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
                            style = keyStyle,
                            color = cardColors.mutedText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FoldedProcessText(
                            text = arg.value,
                            foldKey = "$itemId:arg:${arg.key}",
                            style = codeStyle,
                            textColor = cardColors.primaryText,
                            cardColors = cardColors,
                            viewerTitle = "$viewerTitle · ${arg.key}",
                            viewerSubtitle = arg.key,
                            viewerLanguage = argLanguage,
                            contentPadding = PaddingValues(start = 20.dp, end = 12.dp, top = 2.dp, bottom = 6.dp),
                            colors = colors,
                            highlightLanguage = argLanguage,
                            inlineFolds = inlineFolds,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProcessToolDetailCard(
    item: ConversationItem,
    cli: String,
    displayDetail: String,
    running: Boolean,
    headerDetail: String?,
    bodyTapEnabled: Boolean = false,
    onCollapse: (List<ProcessInlineFoldEntry>) -> Unit,
) {
    val failed = item.outcome == "failed"
    val errorOutput = item.hasToolErrorOutput
    val cancelled = item.outcome == "cancelled"
    val hasOutput = displayDetail.isNotBlank()
    val viewableFile = remember(item, cli) { processItemViewableFile(item, cli) }
    val showFileFooter = viewableFile != null && !running
    val normalizedHeader = headerDetail?.replace("\r\n", "\n")?.replace("\r", "\n")?.trim()?.takeIf { it.isNotEmpty() }
    val parsedInput = remember(item.input, item.kind, item.toolName, item.toolKind, item.commandActions, cli, normalizedHeader) {
        parseProcessToolInput(item, cli, headerDetail = normalizedHeader)
    }
    val hasNonInputContent = hasOutput || running || showFileFooter || failed || cancelled
    val needFallbackInput = parsedInput is ProcessToolInputBlock.Arguments &&
        parsedInput.entries.isEmpty() &&
        !hasNonInputContent &&
        normalizedHeader != null
    val fallbackInput = remember(item.input, item.kind, item.toolName, item.toolKind, item.commandActions, cli, needFallbackInput) {
        if (needFallbackInput) parseProcessToolInput(item, cli, headerDetail = null) else null
    }
    val effectiveInput = when (parsedInput) {
        null -> null
        is ProcessToolInputBlock.ShellCommand -> {
            val duplicatesHeader = normalizedHeader != null && parsedInput.command.trim() == normalizedHeader
            when {
                !duplicatesHeader -> parsedInput
                parsedInput.extraArgs.isNotEmpty() -> ProcessToolInputBlock.Arguments(parsedInput.extraArgs)
                hasNonInputContent -> null
                else -> parsedInput
            }
        }
        is ProcessToolInputBlock.Arguments -> {
            when {
                parsedInput.entries.isNotEmpty() -> parsedInput
                hasNonInputContent -> null
                fallbackInput is ProcessToolInputBlock.Arguments && fallbackInput.entries.isNotEmpty() -> fallbackInput
                else -> null
            }
        }
        is ProcessToolInputBlock.RawText -> {
            if (normalizedHeader != null && parsedInput.text.trim() == normalizedHeader && hasNonInputContent) {
                null
            } else {
                parsedInput
            }
        }
    }
    val hasInput = effectiveInput != null
    val showOutputSection = hasOutput ||
        (hasInput && running) ||
        (!hasInput && !showFileFooter && messageMedia(item).isEmpty()) ||
        failed ||
        cancelled
    if (!hasInput && !showOutputSection && !showFileFooter) return

    val colors = MaterialTheme.colorScheme
    val cardColors = remember(colors) { processCardColors(colors) }
    val outputBg = if (errorOutput) cardColors.errorOutputSurface else cardColors.outputSurface
    val termFont = terminalFont()
    val codeStyle = MaterialTheme.typography.bodySmall.copy(
        fontFamily = termFont,
        fontFeatureSettings = com.termux.view.BundledTerminalFonts.FEATURE_SETTINGS,
        letterSpacing = 0.sp,
        lineHeight = 19.sp,
        lineBreak = LineBreak.Simple,
        hyphens = Hyphens.None,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
    )
    val viewerActions = LocalProcessViewerActions.current
    val entryLabel = remember(item.kind, item.toolName, item.toolKind, item.outcome, cli) {
        processEntryLabel(item, cli)
    }
    val fileLanguageHint = remember(viewableFile?.path) {
        viewableFile?.path?.let { resolveFileCodeLanguage(it) }.orEmpty()
    }
    val outputLanguage = remember(item.kind, displayDetail) {
        detectProcessOutputLanguage(item, displayDetail)
    }
    val isReadFileTool = remember(item.kind, item.toolKind, item.toolName, item.commandActions, item.input, cli) {
        processCategory(item, cli) == ProcessCategory.Read
    }
    val inlineFolds = remember(item.id) { ArrayList<ProcessInlineFoldEntry>() }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (hasInput) cardColors.inputSurface else if (showOutputSection) outputBg else cardColors.footerSurface,
        border = BorderStroke(0.5.dp, cardColors.border),
        modifier = Modifier
            .fillMaxWidth()
            .tapToCollapseToolBody(enabled = bodyTapEnabled) { onCollapse(inlineFolds) }
            .testTag("process-tool-detail-card"),
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (effectiveInput != null) {
                Box(Modifier.fillMaxWidth().background(cardColors.inputSurface)) {
                    when (effectiveInput) {
                        is ProcessToolInputBlock.ShellCommand -> {
                            Column(Modifier.fillMaxWidth()) {
                                FoldedProcessText(
                                    text = effectiveInput.command,
                                    foldKey = "${item.id}:cmd",
                                    style = codeStyle,
                                    textColor = cardColors.primaryText,
                                    cardColors = cardColors,
                                    viewerTitle = entryLabel,
                                    viewerSubtitle = normalizedHeader.orEmpty(),
                                    viewerLanguage = "bash",
                                    textTag = "process-tool-input",
                                    colors = colors,
                                    highlightLanguage = "bash",
                                    streaming = running,
                                    inlineFolds = inlineFolds,
                                )
                                if (effectiveInput.extraArgs.isNotEmpty()) {
                                    HorizontalDivider(thickness = 0.5.dp, color = cardColors.divider)
                                    ProcessToolArgumentsList(
                                        entries = effectiveInput.extraArgs,
                                        itemId = item.id,
                                        colors = colors,
                                        cardColors = cardColors,
                                        codeStyle = codeStyle,
                                        viewerTitle = entryLabel,
                                        fileLanguageHint = fileLanguageHint,
                                        inlineFolds = inlineFolds,
                                    )
                                }
                            }
                        }
                        is ProcessToolInputBlock.Arguments -> {
                            ProcessToolArgumentsList(
                                entries = effectiveInput.entries,
                                itemId = item.id,
                                colors = colors,
                                cardColors = cardColors,
                                codeStyle = codeStyle,
                                viewerTitle = entryLabel,
                                fileLanguageHint = fileLanguageHint,
                                testTag = "process-tool-input",
                                inlineFolds = inlineFolds,
                            )
                        }
                        is ProcessToolInputBlock.RawText -> {
                            val rawLang = remember(item.kind, item.toolName, item.input, cli, effectiveInput.text) {
                                detectProcessRawInputLanguage(item, cli, effectiveInput.text)
                            }
                            FoldedProcessText(
                                text = effectiveInput.text,
                                foldKey = "${item.id}:raw",
                                style = codeStyle,
                                textColor = cardColors.primaryText,
                                cardColors = cardColors,
                                viewerTitle = entryLabel,
                                viewerSubtitle = normalizedHeader.orEmpty(),
                                viewerLanguage = rawLang,
                                textTag = "process-tool-input",
                                colors = colors,
                                highlightLanguage = rawLang,
                                streaming = running,
                                inlineFolds = inlineFolds,
                            )
                        }
                    }
                }
            }
            if (hasInput && showOutputSection) {
                HorizontalDivider(thickness = 0.5.dp, color = cardColors.divider)
            }
            if (showOutputSection) {
                Box(Modifier.fillMaxWidth().background(outputBg)) {
                    if (hasOutput) {
                        FoldedProcessText(
                            text = displayDetail,
                            foldKey = "${item.id}:out",
                            style = codeStyle,
                            textColor = if (errorOutput) cardColors.errorText else cardColors.primaryText,
                            cardColors = cardColors,
                            viewerTitle = entryLabel,
                            viewerSubtitle = normalizedHeader.orEmpty(),
                            viewerLanguage = outputLanguage,
                            leadingIcon = if (errorOutput) MenuSymbol.WARNING else null,
                            leadingIconTint = cardColors.errorText,
                            textTag = "process-tool-output",
                            colors = colors,
                            highlightLanguage = outputLanguage,
                            streaming = running,
                            fullFileTarget = viewableFile.takeIf { showFileFooter && isReadFileTool },
                            inlineFolds = inlineFolds,
                        )
                    } else {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (errorOutput) {
                                CompositionLocalProvider(LocalContentColor provides cardColors.errorText) {
                                    MenuIcon(MenuSymbol.WARNING, size = 14.dp)
                                }
                            }
                            Text(
                                text = when {
                                    running -> tr("等待工具输出…", "Waiting for tool output…")
                                    errorOutput -> tr("执行失败。", "Execution failed.")
                                    cancelled -> tr("已取消。", "Cancelled.")
                                    else -> tr("工具未返回文本输出。", "Tool returned no text output.")
                                },
                                modifier = Modifier.testTag("process-tool-output"),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (errorOutput) cardColors.errorText else cardColors.secondaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (showFileFooter && viewableFile != null) {
                val range = formatProcessLineRangeLabel(viewableFile.startLine, viewableFile.endLine)
                val openLabel = if (range.isNotEmpty()) {
                    tr("打开 ${viewableFile.fileName} ($range)", "Open ${viewableFile.fileName} ($range)")
                } else {
                    tr("打开 ${viewableFile.fileName}", "Open ${viewableFile.fileName}")
                }
                ProcessCardFooterButton(
                    label = openLabel,
                    tint = cardColors.linkText,
                    dividerColor = cardColors.divider,
                    background = cardColors.footerSurface,
                    icon = mediaFileSymbol(viewableFile.path, viewableFile.fileName),
                    trailingChevron = true,
                    modifier = Modifier.testTag("process-open-file"),
                    onClick = {
                        viewerActions?.previewFile(
                            path = viewableFile.path,
                            focusLine = viewableFile.startLine,
                            focusEndLine = viewableFile.endLine,
                        )
                    },
                )
            }
        }
    }
}

internal sealed interface ProcessRunSlice {
    fun entriesList(): List<ConversationItem>
    data class ReadBatch(val entries: List<ConversationItem>) : ProcessRunSlice {
        override fun entriesList(): List<ConversationItem> = entries
    }
    data class EditGroup(val entries: List<ConversationItem>) : ProcessRunSlice {
        override fun entriesList(): List<ConversationItem> = entries
    }
    data class Single(val entry: ConversationItem) : ProcessRunSlice {
        private val singleEntryList = listOf(entry)
        override fun entriesList(): List<ConversationItem> = singleEntryList
    }
}

internal fun groupProcessRunSlices(
    entries: List<ConversationItem>,
    cli: String,
    initiallyOpenItem: String?,
): List<ProcessRunSlice> {
    if (entries.isEmpty()) return emptyList()
    fun isReasoning(item: ConversationItem) = item.kind == "reasoning"
    fun isMergeableRead(item: ConversationItem) =
        !isReasoning(item) && processCategory(item, cli) == ProcessCategory.Read && item.outcome != "failed" && hasSingleFileReadPreview(item)
    fun hasEditDetails(item: ConversationItem) =
        !isReasoning(item) && processCategory(item, cli) == ProcessCategory.Edit &&
            item.outcome != "failed" && hasProcessEditPreview(item, cli)
    fun isMergeableEdit(item: ConversationItem) = item.id != initiallyOpenItem && hasEditDetails(item)
    val result = mutableListOf<ProcessRunSlice>()
    var i = 0
    while (i < entries.size) {
        val current = entries[i]
        if (isMergeableRead(current)) {
            var lastReadIdx = i
            var scan = i + 1
            while (scan < entries.size) {
                val candidate = entries[scan]
                if (isMergeableRead(candidate)) {
                    lastReadIdx = scan
                    scan++
                } else if (isReasoning(candidate)) {
                    scan++
                } else {
                    break
                }
            }
            val span = entries.subList(i, lastReadIdx + 1)
            val reads = span.filter(::isMergeableRead)
            if (reads.size >= 2) {
                span.filter(::isReasoning).forEach { result += ProcessRunSlice.Single(it) }
                result += ProcessRunSlice.ReadBatch(reads)
                i = lastReadIdx + 1
            } else {
                result += ProcessRunSlice.Single(current)
                i++
            }
            continue
        }
        if (current.id == initiallyOpenItem && (current.kind == "fileChange" || isApplyPatchInput(current)) && hasEditDetails(current)) {
            result += ProcessRunSlice.EditGroup(listOf(current))
            i++
            continue
        }
        if (isMergeableEdit(current)) {
            var lastEditIdx = i
            var scan = i + 1
            while (scan < entries.size) {
                val candidate = entries[scan]
                if (isMergeableEdit(candidate)) {
                    lastEditIdx = scan
                    scan++
                } else if (isReasoning(candidate)) {
                    scan++
                } else {
                    break
                }
            }
            val span = entries.subList(i, lastEditIdx + 1)
            val edits = span.filter(::isMergeableEdit)
            if (edits.size >= 2) {
                span.filter(::isReasoning).forEach { result += ProcessRunSlice.Single(it) }
                result += ProcessRunSlice.EditGroup(edits)
                i = lastEditIdx + 1
            } else {
                result += ProcessRunSlice.EditGroup(listOf(current))
                i++
            }
            continue
        }
        result += ProcessRunSlice.Single(current)
        i++
    }
    return result
}

@Composable
private fun ProcessReadBatchEntry(
    entries: List<ConversationItem>,
    cli: String,
    expanded: Boolean,
    selectedId: String,
    onToggle: () -> Unit,
    onSelect: (String) -> Unit,
    initiallyOpenItem: String?,
    previewDetailFraction: Float?,
) {
    val running = entries.any { it.outcome == "running" }
    val colors = MaterialTheme.colorScheme
    val palette = remember(colors) { processRowPalette(colors) }
    val cardColors = remember(colors) { processCardColors(colors) }
    val labelColor = palette.emphasis
    val contextColor = palette.text
    val langCode = LumaI18n.langCode()
    val batchToolLabel = remember(entries, cli, langCode) {
        val labels = entries.map { processEntryLabel(it, cli) }.distinct()
        if (labels.size == 1) labels.single() else labels.joinToString(tr("、", ", "))
    }
    val fileNamesSummary = remember(entries, cli) {
        formatProcessReadBatchSummary(entries, cli)
    }
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val anchorHost = LocalConversationViewportAnchor.current
    val headerCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val inlineFolds = remember { ArrayList<ProcessInlineFoldEntry>() }
    DisposableEffect(Unit) {
        onDispose { headerCoords[0] = null }
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .onPlaced { headerCoords[0] = it }
                .clip(RoundedCornerShape(8.dp))
                .clickable {
                    onManualLayoutToggle?.invoke()
                    onToggle()
                }
                .semantics {
                    stateDescription = (if (running) tr("进行中 · ", "Running · ") else "") + if (expanded) tr("收起批量读取", "Collapse batch read") else tr("展开批量读取", "Expand batch read")
                }
                .processRowShimmer(active = running, shimmerPeak = palette.shimmerPeak)
                .padding(horizontal = 4.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CompositionLocalProvider(LocalContentColor provides labelColor) {
                MenuIcon(MenuSymbol.FOLDER, size = 16.dp)
            }
            if (fileNamesSummary.isBlank()) {
                Text(
                    batchToolLabel,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = labelColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        batchToolLabel,
                        modifier = Modifier.widthIn(max = 160.dp),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        fileNamesSummary,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = contextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        ProcessDetailReveal(
            expanded = expanded,
            previewFraction = previewDetailFraction.takeIf { entries.any { e -> e.id == initiallyOpenItem } },
        ) {
            val tabHeaders = remember(entries, cli) { entries.map { parseProcessReadTabHeader(it, cli) } }
            val previewCache = remember(entries, cli) { HashMap<String, ProcessReadPreview>() }
            val activeIndex = entries.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
            val activeEntry = entries[activeIndex]
            val activePreview = remember(activeEntry, cli) {
                synchronized(previewCache) {
                    previewCache.getOrPut(activeEntry.id) { parseProcessReadPreview(activeEntry, cli) }
                }
            }
            val dark = codePaletteDark(colors)
            LaunchedEffect(expanded, entries, activeEntry.id, cli, dark) {
                if (!expanded) return@LaunchedEffect
                withContext(Dispatchers.Default) {
                    val order = buildList(entries.size) {
                        if (activeIndex + 1 < entries.size) add(entries[activeIndex + 1])
                        if (activeIndex - 1 >= 0) add(entries[activeIndex - 1])
                        for (i in entries.indices) {
                            if (i != activeIndex && i != activeIndex + 1 && i != activeIndex - 1) add(entries[i])
                        }
                    }
                    for (entry in order) {
                        coroutineContext.ensureActive()
                        val preview = synchronized(previewCache) { previewCache[entry.id] }
                            ?: parseProcessReadPreview(entry, cli).also { parsed ->
                                synchronized(previewCache) { previewCache[entry.id] = parsed }
                            }
                        if (preview.cleanText.isNotBlank() && preview.language !in setOf("md", "markdown")) {
                            val cappedText = if (preview.lines.size > MAX_PROCESS_DISPLAY_ROWS) {
                                preview.lines.subList(0, MAX_PROCESS_DISPLAY_ROWS).joinToString("\n") { it.text }
                            } else {
                                preview.cleanText
                            }
                            codeTokenIndex(cappedText, preview.language) { coroutineContext.ensureActive() }
                        }
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = cardColors.codeSurface,
                    border = BorderStroke(0.5.dp, cardColors.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(cardColors.tabBarSurface)
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 6.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val tabShape = RoundedCornerShape(6.dp)
                            entries.forEachIndexed { idx, entry ->
                                val h = tabHeaders[idx]
                                val selected = entry.id == activeEntry.id
                                Surface(
                                    shape = tabShape,
                                    color = if (selected) cardColors.tabSelectedSurface else cardColors.tabSurface,
                                    border = if (selected) BorderStroke(0.5.dp, cardColors.border) else null,
                                    modifier = Modifier
                                        .clip(tabShape)
                                        .selectable(selected = selected, role = Role.Tab) {
                                            if (selectedId != entry.id) {
                                                onManualLayoutToggle?.invoke()
                                                onSelect(entry.id)
                                            }
                                        },
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Text(
                                            h.fileName,
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = if (selected) cardColors.primaryText else cardColors.secondaryText,
                                            maxLines = 1,
                                        )
                                        if (h.rangeLabel.isNotBlank()) {
                                            Text(
                                                h.rangeLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cardColors.mutedText,
                                                fontFamily = terminalFont(),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = cardColors.divider)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .tapToCollapseToolBody(enabled = expanded) {
                                    collapseProcessBody(anchorHost, onManualLayoutToggle, headerCoords, inlineFolds, onClose = onToggle)
                                },
                        ) {
                            key(activeEntry.id) {
                                val (resolvedActivePreview, resolvingActive) = rememberResolvedReadPreview(activePreview)
                                ProcessReadFileBody(activeEntry, resolvedActivePreview, resolvingActive, inlineFolds = inlineFolds)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun readBoundedUtf8Text(file: File, maxBytes: Int = MAX_PROCESS_PREVIEW_CHARS): String? {
    if (!file.isFile || !file.canRead()) return null
    val bytes = file.inputStream().use { input ->
        val out = ByteArrayOutputStream(minOf(file.length().coerceAtLeast(0L), maxBytes.toLong()).toInt().coerceAtLeast(256))
        val buffer = ByteArray(8192)
        var remaining = maxBytes + 1
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (n <= 0) break
            for (idx in 0 until n) {
                if (buffer[idx] == 0.toByte()) return null
            }
            out.write(buffer, 0, n)
            remaining -= n
        }
        out.toByteArray()
    }
    if (bytes.isEmpty()) return ""
    val truncated = bytes.size > maxBytes
    var validLen = if (truncated) maxBytes else bytes.size
    if (truncated && validLen > 0) {
        var cont = 0
        while (cont < 3 && validLen - 1 - cont >= 0 && (bytes[validLen - 1 - cont].toInt() and 0xC0) == 0x80) {
            cont++
        }
        val leadIdx = validLen - 1 - cont
        if (leadIdx >= 0) {
            val lead = bytes[leadIdx].toInt() and 0xFF
            val expectedLen = when {
                (lead and 0x80) == 0 -> 1
                (lead and 0xE0) == 0xC0 -> 2
                (lead and 0xF0) == 0xE0 -> 3
                (lead and 0xF8) == 0xF0 -> 4
                else -> 0
            }
            if (expectedLen == 0 || cont + 1 < expectedLen) {
                validLen = leadIdx
            }
        }
    }
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    return try {
        decoder.decode(java.nio.ByteBuffer.wrap(bytes, 0, validLen)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }
}

@Composable
private fun rememberResolvedReadPreview(
    basePreview: ProcessReadPreview,
): Pair<ProcessReadPreview, Boolean> {
    if (!basePreview.resolveFromFile || basePreview.cleanText.isNotBlank() ||
        basePreview.filePath.isBlank() ||
        !isAllowedReadPreviewSource(basePreview.filePath) ||
        LocalInspectionMode.current
    ) {
        return basePreview to false
    }
    val actions = LocalMediaActions.current ?: return basePreview to false
    val mediaContext = LocalMediaContext.current
    return produceState(initialValue = basePreview to true, basePreview, actions, mediaContext) {
        value = basePreview to true
        val loaded = withContext(Dispatchers.IO) {
            try {
                val resource = MediaResource(basePreview.filePath, basePreview.fileName, "text/plain").inContext(mediaContext)
                val resolved = try {
                    actions.resolveMedia(resource)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val resolvedUri = resolved?.uri
                val rawText = if (!resolvedUri.isNullOrBlank()) {
                    val pin = SessionMediaResolver.pinUri(resolvedUri)
                    try {
                        val localPath = Uri.parse(resolvedUri).path
                        if (!localPath.isNullOrBlank()) {
                            readBoundedUtf8Text(File(localPath), MAX_PROCESS_PREVIEW_CHARS)
                        } else {
                            null
                        }
                    } finally {
                        SessionMediaResolver.unpinPath(pin)
                    }
                } else {
                    null
                }
                if (!rawText.isNullOrEmpty()) {
                    populateReadPreviewFromText(basePreview, rawText)
                } else {
                    basePreview
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                basePreview
            }
        }
        value = loaded to false
    }.value
}

@Composable
private fun ProcessSingleReadPreviewCard(
    item: ConversationItem,
    preview: ProcessReadPreview,
    bodyTapEnabled: Boolean = false,
    onCollapse: (List<ProcessInlineFoldEntry>) -> Unit,
) {
    val (resolvedPreview, resolvingFile) = rememberResolvedReadPreview(preview)
    val colors = MaterialTheme.colorScheme
    val cardColors = remember(colors) { processCardColors(colors) }
    val inlineFolds = remember(item.id) { ArrayList<ProcessInlineFoldEntry>() }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = cardColors.codeSurface,
        border = BorderStroke(0.5.dp, cardColors.border),
        modifier = Modifier
            .fillMaxWidth()
            .tapToCollapseToolBody(enabled = bodyTapEnabled) { onCollapse(inlineFolds) },
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 32.dp)
                    .background(cardColors.tabBarSurface)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        resolvedPreview.fileName,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = cardColors.primaryText,
                        maxLines = 1,
                    )
                    if (resolvedPreview.parentDir.isNotBlank()) {
                        Text(
                            resolvedPreview.parentDir,
                            style = MaterialTheme.typography.labelSmall,
                            color = cardColors.mutedText,
                            maxLines = 1,
                        )
                    }
                }
                if (resolvedPreview.rangeLabel.isNotBlank()) {
                    Text(
                        resolvedPreview.rangeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = cardColors.mutedText,
                        fontFamily = terminalFont(),
                    )
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = cardColors.divider)
            ProcessReadFileBody(item, resolvedPreview, resolvingFile, inlineFolds = inlineFolds)
        }
    }
}

@Composable
private fun ProcessReadFileBody(
    item: ConversationItem,
    preview: ProcessReadPreview,
    resolving: Boolean = false,
    inlineFolds: MutableList<ProcessInlineFoldEntry>? = null,
) {
    val colors = MaterialTheme.colorScheme
    val cardColors = remember(colors) { processCardColors(colors) }
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val viewerActions = LocalProcessViewerActions.current
    val fullFilePath = preview.filePath.takeIf {
        it.isNotBlank() &&
            isAllowedReadPreviewSource(it) &&
            !it.endsWith("/") &&
            !it.endsWith("\\")
    }
    val canOpenInViewer = fullFilePath != null && item.outcome != "running"

    @Composable
    fun OpenReadFileFooter() {
        val targetPath = fullFilePath ?: return
        if (!canOpenInViewer) return
        val range = preview.rangeLabel.ifBlank { formatProcessLineRangeLabel(preview.startLine, preview.endLine) }
        val label = if (range.isNotEmpty()) {
            tr("打开 ${preview.fileName} ($range)", "Open ${preview.fileName} ($range)")
        } else {
            tr("打开 ${preview.fileName}", "Open ${preview.fileName}")
        }
        ProcessCardFooterButton(
            label = label,
            tint = cardColors.linkText,
            dividerColor = cardColors.divider,
            background = cardColors.footerSurface,
            icon = mediaFileSymbol(targetPath, preview.fileName),
            trailingChevron = true,
            modifier = Modifier.testTag("process-read-open-file"),
            onClick = {
                viewerActions?.previewFile(
                    path = targetPath,
                    focusLine = preview.startLine,
                    focusEndLine = preview.endLine,
                )
            },
        )
    }

    if (preview.cleanText.isBlank()) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                Text(
                    when {
                        item.outcome == "running" || resolving -> tr("正在读取文件…", "Reading file…")
                        !preview.resolveFromFile -> tr("未返回文件内容。", "No file content returned.")
                        else -> tr("文件为空。", "File is empty.")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = cardColors.secondaryText,
                )
            }
            OpenReadFileFooter()
        }
        return
    }

    val totalLines = preview.lines.size
    val isFoldable = totalLines > PROCESS_FOLD_DEFAULT_LINES
    val canExpandInline = totalLines <= PROCESS_INLINE_EXPAND_MAX_LINES && preview.cleanText.length <= PROCESS_INLINE_CODE_EXPAND_MAX_CHARS
    var expandedAll by rememberSaveable(item.id, preview.filePath) { mutableStateOf(false) }
    val latestInlineExpanded by rememberUpdatedState(isFoldable && canExpandInline && expandedAll)
    if (inlineFolds != null) {
        DisposableEffect(inlineFolds, item.id, preview.filePath) {
            val entry = ProcessInlineFoldEntry(
                isExpanded = { latestInlineExpanded },
                collapse = { expandedAll = false },
            )
            inlineFolds.add(entry)
            onDispose { inlineFolds.remove(entry) }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        ProcessFoldHeightContainer(expanded = isFoldable && canExpandInline && expandedAll) { showFullContent ->
            val visibleLines = remember(preview.lines, showFullContent, isFoldable) {
                if (!isFoldable || showFullContent) {
                    preview.lines
                } else {
                    preview.lines.take(PROCESS_FOLD_DEFAULT_LINES)
                }
            }
            val visibleCleanText = remember(preview.cleanText, preview.lines, visibleLines) {
                if (visibleLines.size == preview.lines.size) preview.cleanText else visibleLines.joinToString("\n") { it.text }
            }
            if (preview.language in setOf("md", "markdown") && preview.lines.size <= 160) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    NativeMarkdown(visibleCleanText)
                }
            } else {
                val hScroll = rememberScrollState()
                val maxReadLine = remember(visibleLines) {
                    visibleLines.maxOfOrNull { it.lineNumber } ?: 1
                }
                val termFont = terminalFont()
                val codeStyle = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = termFont,
                    fontFeatureSettings = com.termux.view.BundledTerminalFonts.FEATURE_SETTINGS,
                    letterSpacing = 0.sp,
                    lineHeight = 19.sp,
                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                    lineHeightStyle = LineHeightStyle(
                        alignment = LineHeightStyle.Alignment.Center,
                        trim = LineHeightStyle.Trim.None,
                    ),
                )
                val codeFontSizeSp = codeStyle.fontSize.value.takeIf { it > 0f }?.roundToInt() ?: 12
                val readGutterWidth = codeGutterWidthDp(maxReadLine, fontSizeSp = codeFontSizeSp)
                val gutterTextStyle = codeStyle.copy(
                    fontSize = (codeFontSizeSp * 0.84f).coerceAtLeast(8f).sp,
                    color = cardColors.mutedText,
                    fontFeatureSettings = "tnum",
                )
                val viewportTracker = rememberWindowViewportTracker()
                val viewportFrozen = LocalCodeViewportFrozen.current
                SideEffect {
                    if (!viewportFrozen) viewportTracker.refreshIfAttached()
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { coords ->
                            viewportTracker.update(coords, frozen = viewportFrozen)
                        }
                        .horizontalScrollBoundary(hScroll),
                ) {
                    ViewportNoWrapCodeBlock(
                        code = visibleCleanText,
                        language = preview.language,
                        colors = colors,
                        style = codeStyle,
                        streamingHint = false,
                        hScroll = hScroll,
                        viewportTopPx = viewportTracker::viewportTopPx,
                        viewportHeightPx = viewportTracker::viewportHeightPx,
                        gutterWidth = if (preview.sourceLinesKnown) readGutterWidth else 0.dp,
                        gutterBg = cardColors.gutterSurface,
                        gutterDividerColor = cardColors.divider,
                        gutterTextStyle = gutterTextStyle,
                        gutterPadEnd = 5.dp,
                        lineNumberAt = if (preview.sourceLinesKnown) {
                            { idx -> visibleLines.getOrNull(idx)?.lineNumber?.toString() ?: "" }
                        } else {
                            null
                        },
                        contentPaddingHorizontal = if (preview.sourceLinesKnown) 8.dp else 10.dp,
                        contentPaddingVertical = 8.dp,
                    )
                }
            }
        }
        if (isFoldable) {
            if (canExpandInline) {
                ProcessCardFooterButton(
                    label = if (expandedAll) {
                        tr("收起", "Collapse")
                    } else {
                        tr("显示全部 $totalLines 行", "Show all $totalLines lines")
                    },
                    tint = cardColors.secondaryText,
                    dividerColor = cardColors.divider,
                    background = cardColors.codeSurface,
                    modifier = Modifier.testTag("process-read-fold-toggle"),
                    onClick = {
                        onManualLayoutToggle?.invoke()
                        expandedAll = !expandedAll
                    },
                )
            } else if (fullFilePath == null) {
                ProcessCardFooterButton(
                    label = tr("在查看器中查看全部 $totalLines 行", "View all $totalLines lines in viewer"),
                    tint = cardColors.linkText,
                    dividerColor = cardColors.divider,
                    background = cardColors.footerSurface,
                    icon = mediaFileSymbol(preview.filePath, preview.fileName),
                    trailingChevron = true,
                    modifier = Modifier.testTag("process-read-open-text-viewer"),
                    onClick = {
                        viewerActions?.previewTextContent(
                            title = preview.fileName,
                            subtitle = preview.parentDir,
                            text = preview.cleanText,
                            languageHint = preview.language,
                        )
                    },
                )
            }
        }
        OpenReadFileFooter()
    }
}

@Composable
private fun EditHeaderTitleLayout(
    modifier: Modifier = Modifier,
    title: @Composable () -> Unit,
    countBadge: (@Composable () -> Unit)? = null,
    parentDir: (@Composable () -> Unit)? = null,
) {
    Layout(
        content = {
            Box(Modifier.layoutId("title")) { title() }
            if (countBadge != null) Box(Modifier.layoutId("count")) { countBadge() }
            if (parentDir != null) Box(Modifier.layoutId("dir")) { parentDir() }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val maxW = constraints.maxWidth
        val gapPx = 5.dp.roundToPx()
        val minDirPx = 40.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val countPlaceable = measurables.firstOrNull { it.layoutId == "count" }?.measure(loose)
        val countReserved = if (countPlaceable != null) countPlaceable.width + gapPx else 0
        val titleMaxW = (maxW - countReserved).coerceAtLeast(0)
        val titlePlaceable = measurables.first { it.layoutId == "title" }.measure(loose.copy(maxWidth = titleMaxW))
        val usedAfterCount = titlePlaceable.width + countReserved
        val remForDir = maxW - usedAfterCount - gapPx
        val dirPlaceable = if (remForDir >= minDirPx) {
            measurables.firstOrNull { it.layoutId == "dir" }?.measure(loose.copy(maxWidth = remForDir))
        } else null
        val height = maxOf(titlePlaceable.height, countPlaceable?.height ?: 0, dirPlaceable?.height ?: 0)
        layout(maxW, constraints.constrainHeight(height)) {
            titlePlaceable.placeRelative(0, (height - titlePlaceable.height) / 2)
            var cursorX = titlePlaceable.width
            if (countPlaceable != null) {
                cursorX += gapPx
                countPlaceable.placeRelative(cursorX, (height - countPlaceable.height) / 2)
                cursorX += countPlaceable.width
            }
            if (dirPlaceable != null) {
                cursorX += gapPx
                dirPlaceable.placeRelative(cursorX, (height - dirPlaceable.height) / 2)
            }
        }
    }
}

@Composable
internal fun ProcessEditCardGroup(
    entries: List<ConversationItem>,
    cli: String,
    entryState: SaveableStateHolder,
    initiallyOpenItem: String?,
    previewDetailClosing: Boolean,
    previewDetailFraction: Float?,
    expansion: ProcessGroupExpansionState? = null,
) {
    val activeExpansion = expansion ?: remember(initiallyOpenItem, previewDetailClosing) {
        ProcessGroupExpansionState(
            initialOpenItem = initiallyOpenItem.takeUnless { previewDetailClosing },
        )
    }
    val langCode = LumaI18n.langCode()
    val mergedEdits = remember(entries, cli, langCode) { mergeConsecutiveProcessEdits(entries, cli) }
    val mergedRenderKeys = remember(mergedEdits) { uniqueProcessRenderKeys(mergedEdits.map { it.id }, prefix = "edit") }
    val colors = MaterialTheme.colorScheme
    val dark = codePaletteDark(colors)
    val cardColors = remember(colors) { processCardColors(colors) }
    val editPalette = codePalette(dark)
    val addTextColor = editPalette.added
    val delTextColor = editPalette.removed
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val anchorHost = LocalConversationViewportAnchor.current
    val palette = remember(colors) { processRowPalette(colors) }

    Column(Modifier.fillMaxWidth()) {
        mergedEdits.forEachIndexed { index, merged ->
            val renderKey = mergedRenderKeys[index]
            key(renderKey) {
                entryState.SaveableStateProvider(renderKey) {
                    val mergedEntryIds = merged.entries.map { it.id }
                    val isInitiallyOpen = initiallyOpenItem != null && merged.entries.any { it.id == initiallyOpenItem }
                    val expanded = activeExpansion.isAnyExpanded(mergedEntryIds)
                    val previewFrac = previewDetailFraction.takeIf { isInitiallyOpen }
                    val running = merged.outcome == "running"
                    val failed = merged.outcome == "failed"
                    val labelColor = if (failed) palette.error else palette.emphasis
                    val contextColor = if (failed) palette.error.copy(alpha = 0.82f) else palette.text
                    val headerCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
                    val inlineFolds = remember(merged.id) { ArrayList<ProcessInlineFoldEntry>() }
                    DisposableEffect(Unit) {
                        onDispose { headerCoords[0] = null }
                    }
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .onPlaced { headerCoords[0] = it }
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    onManualLayoutToggle?.invoke()
                                    activeExpansion.toggleItems(mergedEntryIds)
                                }
                                .semantics {
                                    this[ProcessRowIconKey] = MenuSymbol.EDIT_DOCUMENT
                                    this[ProcessRowTintKey] = labelColor
                                    stateDescription = (if (running) tr("进行中 · ", "Running · ") else "") + if (expanded) tr("收起${merged.toolLabel}", "Collapse ${merged.toolLabel}") else tr("展开${merged.toolLabel}", "Expand ${merged.toolLabel}")
                                }
                                .processRowShimmer(active = running, shimmerPeak = palette.shimmerPeak)
                                .padding(horizontal = 4.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CompositionLocalProvider(LocalContentColor provides labelColor) {
                                MenuIcon(MenuSymbol.EDIT_DOCUMENT, size = 16.dp)
                            }
                            EditHeaderTitleLayout(
                                modifier = Modifier.weight(1f),
                                title = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            merged.toolLabel,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                            color = labelColor,
                                            maxLines = 1,
                                        )
                                        if (merged.fileName.isNotBlank() && merged.fileName != merged.toolLabel) {
                                            Text(
                                                merged.fileName,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = contextColor,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                },
                                countBadge = if (merged.editCount > 1) {
                                    {
                                        Box(
                                            Modifier
                                                .background(
                                                    colors.onSurfaceVariant.copy(alpha = if (dark) 0.11f else 0.09f),
                                                    RoundedCornerShape(5.dp),
                                                )
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                tr("${merged.editCount} 处", "${merged.editCount} edits"),
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = terminalFont(),
                                                color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                } else null,
                                parentDir = if (merged.parentDir.isNotBlank()) {
                                    {
                                        Text(
                                            merged.parentDir.trimEnd('/'),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = cardColors.mutedText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                } else null,
                            )
                            if (merged.addedCount > 0 || merged.removedCount > 0) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    if (merged.addedCount > 0) {
                                        Text(
                                            "+${merged.addedCount}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = addTextColor,
                                            fontFamily = terminalFont(),
                                        )
                                    }
                                    if (merged.removedCount > 0) {
                                        Text(
                                            "-${merged.removedCount}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = delTextColor,
                                            fontFamily = terminalFont(),
                                        )
                                    }
                                }
                            }
                        }
                        ProcessDetailReveal(
                            expanded = expanded,
                            previewFraction = previewFrac,
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp, bottom = 8.dp),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = cardColors.codeSurface,
                                    border = BorderStroke(0.5.dp, cardColors.border),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .tapToCollapseToolBody(enabled = expanded) {
                                            collapseProcessBody(anchorHost, onManualLayoutToggle, headerCoords, inlineFolds) {
                                                activeExpansion.toggleItems(mergedEntryIds)
                                            }
                                        }
                                        .testTag("process-edit-detail-card"),
                                ) {
                                    if (merged.files.isEmpty()) {
                                        StreamingDiffViewer(merged, running, colors, inlineFolds)
                                    } else {
                                        Column(Modifier.fillMaxWidth()) {
                                            merged.files.forEachIndexed { index, file ->
                                                key(file.preview.filePath, index) {
                                                    if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = cardColors.divider)
                                                    Text(
                                                        file.preview.parentDir + file.preview.fileName,
                                                        modifier = Modifier.fillMaxWidth()
                                                            .background(cardColors.tabBarSurface)
                                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = cardColors.secondaryText,
                                                    )
                                                    StreamingDiffViewer(merged, running, colors, inlineFolds, file)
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
    }
}

internal fun uniqueProcessRenderKeys(ids: List<String>, prefix: String = "entry"): List<String> {
    val used = HashSet<String>(ids.size * 2)
    return ids.mapIndexed { index, raw ->
        val base = raw.takeIf { it.isNotBlank() } ?: "$prefix#$index"
        var candidate = base
        if (!used.add(candidate)) {
            candidate = "$base#$index"
            var suffix = 1
            while (!used.add(candidate)) {
                candidate = "$base#$index:$suffix"
                suffix++
            }
        }
        candidate
    }
}

@Composable
private fun StreamingDiffViewer(
    merged: MergedProcessEdit,
    running: Boolean,
    colors: ColorScheme,
    inlineFolds: MutableList<ProcessInlineFoldEntry>? = null,
    file: ProcessEditFile? = null,
) {
    val hunks = file?.hunks ?: merged.hunks
    val language = file?.preview?.language ?: merged.language
    val cardColors = remember(colors) { processCardColors(colors) }
    val haptic = LocalHapticFeedback.current
    val onManualLayoutToggle = LocalManualLayoutToggle.current
    val viewerActions = LocalProcessViewerActions.current
    val editFilePath = (file?.preview?.filePath ?: merged.filePath).takeIf {
        it.isNotBlank() &&
            isAllowedReadPreviewSource(it) &&
            !it.endsWith("/") &&
            !it.endsWith("\\")
    }
    val editFocusRange = remember(hunks) {
        val changedHunk = hunks.firstOrNull { hunk ->
            hunk.diffLines.any { it.kind != DiffLineKind.CONTEXT }
        } ?: hunks.firstOrNull()
        val firstChanged = changedHunk?.diffLines
            ?.filter { it.kind != DiffLineKind.CONTEXT }
            ?.mapNotNull { it.newLine ?: it.oldLine }
            .orEmpty()
        if (firstChanged.isEmpty()) {
            val firstLine = changedHunk?.diffLines?.firstNotNullOfOrNull { it.newLine ?: it.oldLine }
            firstLine to null
        } else {
            val start = firstChanged.minOrNull()
            val end = firstChanged.maxOrNull()?.takeIf { start == null || it >= start }
            start to end
        }
    }

    @Composable
    fun OpenEditFileFooter() {
        val targetPath = editFilePath ?: return
        if (running) return
        val displayName = (file?.preview?.fileName ?: merged.fileName).ifBlank {
            targetPath.substringAfterLast('/').substringAfterLast('\\').ifBlank { targetPath }
        }
        ProcessCardFooterButton(
            label = tr("打开 $displayName", "Open $displayName"),
            tint = cardColors.linkText,
            dividerColor = cardColors.divider,
            background = cardColors.footerSurface,
            icon = mediaFileSymbol(targetPath, displayName),
            trailingChevron = true,
            modifier = Modifier.testTag("process-edit-open-file"),
            onClick = {
                haptic.tick()
                val mergedDiff = if (file != null) {
                    file.preview.sourceDiff
                } else if (hunks.isNotEmpty()) {
                    buildMergedUnifiedDiff(merged).takeIf { it.isNotBlank() }
                } else null
                viewerActions?.previewFile(
                    path = targetPath,
                    focusLine = editFocusRange.first,
                    focusEndLine = editFocusRange.second,
                    diffOverlay = mergedDiff,
                )
            },
        )
    }

    if (hunks.isEmpty()) {
        val reason = file?.preview?.emptyReason ?: merged.emptyReason
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                Text(
                    when (reason) {
                        EmptyEditReason.DELETED -> tr("文件已删除", "File deleted")
                        EmptyEditReason.CREATED -> tr("已创建空文件", "Empty file created")
                        EmptyEditReason.MOVED -> tr("文件已移动", "File moved")
                        EmptyEditReason.TRUNCATED -> tr("已达到预览行数上限", "Preview line limit reached")
                        null -> if (running) tr("正在写入变更…", "Writing changes…") else tr("未包含行级差异。", "No line-level diff included.")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = cardColors.secondaryText,
                )
            }
            if (reason != EmptyEditReason.DELETED) OpenEditFileFooter()
        }
        return
    }
    val dark = codePaletteDark(colors)
    val hScroll = rememberScrollState()
    val borderColor = cardColors.divider
    val hunkBandBg = cardColors.gutterSurface
    val gutterDefaultBg = cardColors.gutterSurface
    val diffPalette = codePalette(dark)
    val addBarColor = diffPalette.added
    val delBarColor = diffPalette.removed
    val addRowBg = diffRowBgColor(addBarColor, dark)
    val delRowBg = diffRowBgColor(delBarColor, dark)
    val addGutterBg = diffGutterBgColor(addBarColor, dark)
    val delGutterBg = diffGutterBgColor(delBarColor, dark)
    val addEmphasisBg = diffEmphasisBgColor(addBarColor, dark)
    val delEmphasisBg = diffEmphasisBgColor(delBarColor, dark)
    val termFont = terminalFont()
    val codeStyle = terminalTextStyle(
        base = MaterialTheme.typography.bodySmall.copy(
            letterSpacing = 0.sp,
            lineHeight = 19.sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Center,
                trim = LineHeightStyle.Trim.None,
            ),
        ),
        fontFamily = termFont,
    )
    val codeFontSizeSp = codeStyle.fontSize.value.takeIf { it > 0f }?.roundToInt() ?: 12
    val gutterNumStyle = codeStyle.copy(
        fontSize = (codeFontSizeSp * 0.84f).coerceAtLeast(8f).sp,
        color = cardColors.mutedText,
        fontFeatureSettings = "tnum",
    )
    val textMeasurer = rememberTextMeasurer(cacheSize = 64)
    val totalRows = remember(hunks) { hunks.sumOf { it.diffLines.size } }
    val isFoldable = totalRows > PROCESS_FOLD_DEFAULT_LINES
    var expandedAll by rememberSaveable(merged.id) { mutableStateOf(false) }
    val latestInlineExpanded by rememberUpdatedState(isFoldable && expandedAll)
    if (inlineFolds != null) {
        DisposableEffect(inlineFolds, merged.id) {
            val entry = ProcessInlineFoldEntry(
                isExpanded = { latestInlineExpanded },
                collapse = { expandedAll = false },
            )
            inlineFolds.add(entry)
            onDispose { inlineFolds.remove(entry) }
        }
    }
    Column(Modifier.fillMaxWidth()) {
        ProcessFoldHeightContainer(expanded = isFoldable && expandedAll) { showFullContent ->
            val rowCap = if (!isFoldable || showFullContent) totalRows else PROCESS_FOLD_DEFAULT_LINES
            val displayHunks = remember(hunks, rowCap) {
                if (totalRows <= rowCap) {
                    hunks
                } else {
                    var remaining = rowCap
                    val capped = ArrayList<ProcessEditHunk>(hunks.size)
                    for (hunk in hunks) {
                        if (remaining <= 0) break
                        if (hunk.diffLines.size <= remaining) {
                            capped += hunk
                            remaining -= hunk.diffLines.size
                        } else {
                            capped += hunk.copy(diffLines = hunk.diffLines.subList(0, remaining))
                            remaining = 0
                        }
                    }
                    capped
                }
            }
            val maxLineNumber = remember(displayHunks) {
                displayHunks.maxOfOrNull { h ->
                    h.diffLines.maxOfOrNull { l ->
                        maxOf(l.oldLine ?: 0, l.newLine ?: 0)
                    } ?: 1
                } ?: 1
            }
            val gutterWidthDp = diffGutterWidthDp(maxLineNumber, fontSizeSp = codeFontSizeSp)
            val globalWidestLineWidthPx = rememberDiffWidestLineWidthPx(displayHunks, codeStyle)
            val viewportFrozen = LocalCodeViewportFrozen.current
            Column(
                Modifier
                    .fillMaxWidth()
                    .horizontalScrollBoundary(hScroll),
            ) {
                displayHunks.forEachIndexed { hunkIdx, hunk ->
                    key(hunkIdx) {
                        if (hunkIdx > 0) {
                            HorizontalDivider(thickness = 0.5.dp, color = borderColor)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .background(hunkBandBg)
                                    .padding(horizontal = 10.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "⋯  " + hunk.headerLabel,
                                    style = terminalTextStyle(
                                        base = MaterialTheme.typography.labelSmall,
                                        fontFamily = termFont,
                                        additionalFontFeatures = TABULAR_NUMS_FEATURE,
                                    ),
                                    color = cardColors.mutedText,
                                    maxLines = 1,
                                )
                            }
                            HorizontalDivider(thickness = 0.5.dp, color = borderColor)
                        }
                        val vPad = if (hunkIdx == 0 && displayHunks.size == 1) 6.dp else 5.dp
                        val needsViewport = remember(hunk.diffLines) {
                            hunk.diffLines.size > CODE_WINDOW_THRESHOLD_LINES ||
                                hunk.diffLines.sumOf { it.text.length + 3 } > CODE_WINDOW_THRESHOLD_CHARS
                        }
                        val hunkViewportTracker = if (needsViewport) rememberWindowViewportTracker() else null
                        if (hunkViewportTracker != null) {
                            SideEffect {
                                if (!viewportFrozen) hunkViewportTracker.refreshIfAttached()
                            }
                        }
                        ViewportDiffHunkView(
                            diffLines = hunk.diffLines,
                            language = language,
                            colors = colors,
                            codeStyle = codeStyle,
                            gutterNumStyle = gutterNumStyle,
                            gutterWidthDp = gutterWidthDp,
                            gutterDefaultBg = gutterDefaultBg,
                            borderColor = borderColor,
                            addGutterBg = addGutterBg,
                            addRowBg = addRowBg,
                            addBarColor = addBarColor,
                            addEmphasisBg = addEmphasisBg,
                            delGutterBg = delGutterBg,
                            delRowBg = delRowBg,
                            delBarColor = delBarColor,
                            delEmphasisBg = delEmphasisBg,
                            vPad = vPad,
                            hScroll = hScroll,
                            minCodeContentWidthPx = globalWidestLineWidthPx,
                            viewportTopPx = if (hunkViewportTracker != null) hunkViewportTracker::viewportTopPx else ZERO_VIEWPORT_PROVIDER,
                            viewportHeightPx = if (hunkViewportTracker != null) hunkViewportTracker::viewportHeightPx else ZERO_VIEWPORT_PROVIDER,
                            gutterMeasurer = textMeasurer,
                            modifier = if (hunkViewportTracker != null) {
                                Modifier.onGloballyPositioned { coords ->
                                    hunkViewportTracker.update(coords, frozen = viewportFrozen)
                                }
                            } else {
                                Modifier
                            },
                        )
                    }
                }
            }
        }
        if (isFoldable) {
            ProcessCardFooterButton(
                label = if (expandedAll) {
                    tr("收起", "Collapse")
                } else {
                    tr("显示全部 $totalRows 行", "Show all $totalRows lines")
                },
                tint = cardColors.secondaryText,
                dividerColor = cardColors.divider,
                background = cardColors.codeSurface,
                modifier = Modifier.testTag("process-edit-fold-toggle"),
                onClick = {
                    onManualLayoutToggle?.invoke()
                    expandedAll = !expandedAll
                },
            )
        }
        OpenEditFileFooter()
    }
}

private class LiveExcerptScrollMemo {
    var lastText: String = ""
    var lastFullHidden: Float = 0f
    var lastAnchor: String = ""
    var lastAnchorTop: Float = 0f
}

@Composable
private fun LiveExcerpt(
    text: String,
    modifier: Modifier,
    fontFamily: androidx.compose.ui.text.font.FontFamily?,
    color: androidx.compose.ui.graphics.Color,
    maxLines: Int = 3,
) {
    val inspection = LocalInspectionMode.current
    val result = remember { arrayOfNulls<TextLayoutResult>(1) }
    val memo = remember { LiveExcerptScrollMemo() }
    var initialized by remember { mutableStateOf(false) }
    var lagPx by remember { mutableFloatStateOf(0f) }
    var targetHeightPx by remember { mutableFloatStateOf(0f) }
    var currentHeightPx by remember { mutableFloatStateOf(0f) }
    var avgLineHeightPx by remember { mutableFloatStateOf(36f) }
    val turnReaders = LocalTurnLayoutReaders.current
    val lastExcerptText = remember { arrayOfNulls<String>(1) }
    if (turnReaders != null && lastExcerptText[0] !== text) {
        SideEffect {
            lastExcerptText[0] = text
            (turnReaders as? ObservableReaderSet<*>)?.invalidate()
        }
    }
    if (turnReaders != null) {
        DisposableEffect(turnReaders) {
            val reader: () -> Any? = { currentHeightPx + lagPx }
            turnReaders.add(reader)
            onDispose { turnReaders.remove(reader) }
        }
    }
    if (!inspection) {
        LaunchedEffect(Unit) {
            var prevNanos = 0L
            while (true) {
                if (lagPx <= 0.4f && abs(targetHeightPx - currentHeightPx) <= 0.4f) {
                    prevNanos = 0L
                    snapshotFlow { lagPx > 0.4f || abs(targetHeightPx - currentHeightPx) > 0.4f }
                        .first { it }
                }
                withFrameNanos { nowNanos ->
                    if (prevNanos == 0L) {
                        prevNanos = nowNanos
                        return@withFrameNanos
                    }
                    val dt = ((nowNanos - prevNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    prevNanos = nowNanos
                    val lineH = avgLineHeightPx.coerceAtLeast(16f)
                    val backlogLines = lagPx / lineH
                    val scrollRate = 18f + (backlogLines - 0.6f).coerceAtLeast(0f) * 24f
                    val scrollDecay = exp(-scrollRate * dt)
                    val nextLag = lagPx * scrollDecay
                    lagPx = if (nextLag <= 0.4f) 0f else nextLag

                    val hDiff = targetHeightPx - currentHeightPx
                    val heightDecay = exp(-20f * dt)
                    currentHeightPx = if (abs(hDiff) * heightDecay <= 0.4f) {
                        targetHeightPx
                    } else {
                        targetHeightPx - hDiff * heightDecay
                    }
                }
            }
        }
    }
    androidx.compose.ui.layout.Layout(
        content = {
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = fontFamily,
                color = color,
                onTextLayout = { result[0] = it },
            )
        },
        modifier = modifier.clipToBounds(),
    ) { measurables, constraints ->
        val placeable = measurables.single().measure(constraints.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity))
        val layout = result[0]
        val lineCount = layout?.lineCount ?: 0
        val fullHiddenFloat = if (layout != null && lineCount > maxLines) layout.getLineTop(lineCount - maxLines) else 0f
        val fullHidden = fullHiddenFloat.roundToInt()
        val fullHeight = (placeable.height - fullHidden).coerceAtLeast(0)
        if (inspection) {
            layout(placeable.width, fullHeight.coerceIn(constraints.minHeight, constraints.maxHeight)) {
                placeable.place(0, -fullHidden)
            }
        } else {
            if (lineCount > 0 && layout != null) {
                val fullBottomFloat = layout.getLineBottom(lineCount - 1)
                val fullHeightFloat = (fullBottomFloat - fullHiddenFloat).coerceAtLeast(0f)
                val lineH = (fullBottomFloat / lineCount.toFloat()).coerceAtLeast(16f)
                avgLineHeightPx = lineH
                targetHeightPx = fullHeightFloat
                if (!initialized) {
                    initialized = true
                    if (lineCount <= 4) {
                        currentHeightPx = layout.getLineBottom(0).coerceAtLeast(0f)
                        lagPx = fullHiddenFloat.coerceIn(0f, lineH * 3.0f)
                    } else {
                        currentHeightPx = fullHeightFloat
                        lagPx = 0f
                    }
                } else if (text != memo.lastText || abs(fullHiddenFloat - memo.lastFullHidden) > 0.5f) {
                    val addedHiddenPx = when {
                        !memo.lastText.startsWith("…") && !text.startsWith("…") ->
                            (fullHiddenFloat - memo.lastFullHidden).coerceAtLeast(0f)
                        memo.lastAnchor.isNotEmpty() -> {
                            val idx = text.lastIndexOf(memo.lastAnchor)
                            if (idx in 0..text.length) {
                                val newAnchorLine = layout.getLineForOffset(idx)
                                val newAnchorTop = layout.getLineTop(newAnchorLine)
                                val trimmedTopPx = memo.lastAnchorTop - newAnchorTop
                                (fullHiddenFloat - (memo.lastFullHidden - trimmedTopPx)).coerceAtLeast(0f)
                            } else {
                                lineH * 1.5f
                            }
                        }
                        else -> (fullHiddenFloat - memo.lastFullHidden).coerceAtLeast(0f)
                    }
                    val maxLag = minOf(fullHiddenFloat, lineH * 3.0f)
                    lagPx = (lagPx + addedHiddenPx).coerceIn(0f, maxLag)
                }
                memo.lastText = text
                memo.lastFullHidden = fullHiddenFloat
                val anchorEnd = text.length
                val anchorStart = (anchorEnd - 64).coerceAtLeast(if (text.startsWith("…")) 1 else 0)
                if (anchorEnd > anchorStart) {
                    memo.lastAnchor = text.substring(anchorStart, anchorEnd)
                    memo.lastAnchorTop = layout.getLineTop(layout.getLineForOffset(anchorStart.coerceIn(0, text.length)))
                } else {
                    memo.lastAnchor = ""
                    memo.lastAnchorTop = 0f
                }
            }
            val shownHidden = (fullHiddenFloat - lagPx).roundToInt().coerceIn(0, placeable.height)
            val shownHeight = currentHeightPx.roundToInt().coerceIn(0, (placeable.height - shownHidden).coerceAtLeast(0))
            val height = shownHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(placeable.width, height) { placeable.place(0, -shownHidden) }
        }
    }
}
