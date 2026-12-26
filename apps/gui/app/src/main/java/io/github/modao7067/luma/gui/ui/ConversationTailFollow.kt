package io.github.modao7067.luma.gui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.TaskPlan
import io.github.modao7067.luma.gui.ui.thirdparty.miuix.OverScrollState
import kotlin.math.abs
import kotlin.math.roundToInt

internal class ConversationRowAnchoring(
    val list: LazyListState,
    val tailFollow: ConversationTailFollow,
    val canonicalRowIds: Map<String, String>,
    val arrivingRowIds: Set<String>,
    val rowHeights: HashMap<String, Int>,
    val measuredRowHeights: HashMap<String, Int>,
    private val pendingArrivalRowIds: MutableSet<String> = HashSet(),
    val processExpansions: HashMap<String, ProcessGroupExpansionState> = HashMap(),
) {
    fun key(id: String): String = canonicalRowIds[id] ?: id
    fun markRowComposed(rowKey: String) {
        pendingArrivalRowIds.remove(rowKey)
    }
    fun processExpansionState(rowKey: String): ProcessGroupExpansionState =
        processExpansions.getOrPut(rowKey) { ProcessGroupExpansionState() }
}

internal fun isLivePendingUserRow(row: ConversationRow): Boolean =
    !row.process && row.entries.firstOrNull()?.let { it.role == "user" && it.delivery == "pending" } == true

internal fun resolveCanonicalRowKeys(
    rows: List<ConversationRow>,
    prevRows: List<ConversationRow>,
    canonicalRowIds: MutableMap<String, String>,
    settledRowIds: MutableSet<String>,
    rowHeights: MutableMap<String, Int>,
    measuredRowHeights: MutableMap<String, Int>,
    heightKeyPrefix: String = "",
): Map<String, String> {
    val currentRowIdSet = rows.mapTo(HashSet(rows.size * 2)) { it.id }
    val prevCanonical = HashMap(canonicalRowIds)
    val staleKeys = ArrayList<String>()
    for ((id, target) in canonicalRowIds) {
        if (id !in currentRowIdSet || (target != id && target in currentRowIdSet)) {
            staleKeys.add(id)
        }
    }
    staleKeys.forEach(canonicalRowIds::remove)
    val seenTargets = HashSet<String>(canonicalRowIds.size * 2)
    for (row in rows) {
        val target = canonicalRowIds[row.id] ?: continue
        if (!seenTargets.add(target)) {
            canonicalRowIds.remove(row.id)
        }
    }
    if (prevRows.isNotEmpty()) {
        val prevRowIdSet = prevRows.mapTo(HashSet(prevRows.size * 2)) { it.id }
        val claimedKeys = HashSet<String>(currentRowIdSet).apply { addAll(canonicalRowIds.values) }
        rows.forEachIndexed { idx, row ->
            val oldRow = prevRows.getOrNull(idx)
            if (oldRow != null && oldRow.id != row.id &&
                oldRow.id !in currentRowIdSet && row.id !in prevRowIdSet &&
                oldRow.process == row.process &&
                (row.process || oldRow.entries.firstOrNull()?.role == row.entries.firstOrNull()?.role)
            ) {
                val canonical = prevCanonical[oldRow.id] ?: oldRow.id
                if (canonical !in claimedKeys) {
                    canonicalRowIds[row.id] = canonical
                    claimedKeys.add(canonical)
                    if (canonical in settledRowIds || oldRow.id in settledRowIds) {
                        settledRowIds.add(row.id)
                        settledRowIds.add(canonical)
                    }
                    rowHeights["$heightKeyPrefix${oldRow.id}"]?.let { h ->
                        rowHeights["$heightKeyPrefix${row.id}"] = h
                        rowHeights["$heightKeyPrefix$canonical"] = h
                    }
                    measuredRowHeights[oldRow.id]?.let { h ->
                        measuredRowHeights[row.id] = h
                        measuredRowHeights[canonical] = h
                    }
                }
            }
        }
    }
    val resolved = HashMap<String, String>(rows.size * 2)
    val emitted = HashSet<String>(rows.size * 2)
    rows.forEachIndexed { idx, row ->
        val candidate = canonicalRowIds[row.id] ?: row.id
        val unique = when {
            emitted.add(candidate) -> candidate
            emitted.add(row.id) -> {
                canonicalRowIds.remove(row.id)
                row.id
            }
            else -> "${row.id}#$idx".also { emitted.add(it) }
        }
        resolved[row.id] = unique
    }
    return resolved
}

private class ObservedProcessRowState(
    val row: ConversationRow,
    val turnOpen: Boolean,
    val cli: String,
    val active: Boolean,
)

private class ConversationRowAnchoringMemo {
    val canonicalRowIds = HashMap<String, String>()
    val prevRows = ArrayList<ConversationRow>()
    val settledRowIds = HashSet<String>()
    val pendingArrivalRowIds = HashSet<String>()
    val rowHeights = HashMap<String, Int>()
    val measuredRowHeights = HashMap<String, Int>()
    val processExpansions = HashMap<String, ProcessGroupExpansionState>()
    val observedProcessRows = HashMap<String, ObservedProcessRowState>()
    var initialized = false
    var lastLoading = false
    var resolvedKeys: Map<String, String> = emptyMap()
    var anchoring: ConversationRowAnchoring? = null
}

private fun sameRowKeyTopology(a: List<ConversationRow>, b: List<ConversationRow>): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) {
        val ra = a[i]
        val rb = b[i]
        if (ra === rb) continue
        if (ra.id != rb.id || ra.process != rb.process) return false
        if (!ra.process && ra.entries.firstOrNull()?.role != rb.entries.firstOrNull()?.role) return false
    }
    return true
}

@Composable
internal fun rememberConversationRowAnchoring(
    identity: String,
    rows: List<ConversationRow>,
    loading: Boolean,
    heightKeyPrefix: String = "",
    openProcessRowId: String? = null,
    cli: String = "Codex",
): ConversationRowAnchoring {
    val memo = remember(identity) { ConversationRowAnchoringMemo() }
    if (!memo.initialized) {
        memo.initialized = true
        rows.forEach {
            if (!(rows.size == 1 && isLivePendingUserRow(it))) {
                memo.settledRowIds.add(it.id)
            }
        }
    }
    val list = rememberLazyListState()
    val tailFollow = rememberConversationTailFollow(
        list,
        identity = identity,
        ready = !loading,
        followTailGrowth = true,
    )
    val canReuseTopology = !loading &&
        !memo.lastLoading &&
        memo.pendingArrivalRowIds.isEmpty() &&
        memo.anchoring != null &&
        memo.anchoring!!.arrivingRowIds.isEmpty() &&
        memo.anchoring!!.list === list &&
        memo.anchoring!!.tailFollow === tailFollow &&
        memo.prevRows.isNotEmpty() &&
        memo.resolvedKeys.size == rows.size &&
        sameRowKeyTopology(memo.prevRows, rows)
    val resolvedKeys: Map<String, String>
    val result: ConversationRowAnchoring
    if (canReuseTopology) {
        resolvedKeys = memo.resolvedKeys
        result = memo.anchoring!!
        SideEffect {
            for (i in rows.indices) {
                if (memo.prevRows[i] !== rows[i]) {
                    memo.prevRows[i] = rows[i]
                }
            }
        }
    } else {
        resolvedKeys = resolveCanonicalRowKeys(
            rows = rows,
            prevRows = memo.prevRows,
            canonicalRowIds = memo.canonicalRowIds,
            settledRowIds = memo.settledRowIds,
            rowHeights = memo.rowHeights,
            measuredRowHeights = memo.measuredRowHeights,
            heightKeyPrefix = heightKeyPrefix,
        )
        val currentResolvedKeys = rows.mapTo(HashSet(rows.size * 2)) { resolvedKeys[it.id] ?: it.id }
        memo.pendingArrivalRowIds.retainAll(currentResolvedKeys)
        memo.observedProcessRows.keys.retainAll(currentResolvedKeys)
        if (loading || (memo.settledRowIds.isEmpty() && rows.size > 1)) {
            rows.forEach {
                if (!isLivePendingUserRow(it)) {
                    val rk = resolvedKeys[it.id] ?: it.id
                    memo.settledRowIds.add(it.id)
                    memo.settledRowIds.add(rk)
                    memo.pendingArrivalRowIds.remove(rk)
                }
            }
        }
        val latestUserRowKey = rows.lastOrNull { !it.process && it.entries.firstOrNull()?.role == "user" }
            ?.let { resolvedKeys[it.id] ?: it.id }
        val arrivingRowIds = HashSet<String>(memo.pendingArrivalRowIds.size + 4).apply {
            addAll(memo.pendingArrivalRowIds)
            rows.forEach { row ->
                val rk = resolvedKeys[row.id] ?: row.id
                if (rk !in memo.settledRowIds) add(rk)
            }
        }
        SideEffect {
            rows.forEach { row ->
                val rk = resolvedKeys[row.id] ?: row.id
                val isLatestArrivingUser = !row.process &&
                    row.entries.firstOrNull()?.role == "user" &&
                    rk == latestUserRowKey &&
                    rk !in memo.settledRowIds
                memo.settledRowIds.add(row.id)
                memo.settledRowIds.add(rk)
                if (isLatestArrivingUser) {
                    memo.pendingArrivalRowIds.clear()
                    memo.pendingArrivalRowIds.add(rk)
                }
            }
            if (latestUserRowKey != null) {
                memo.pendingArrivalRowIds.retainAll(setOf(latestUserRowKey))
            } else {
                memo.pendingArrivalRowIds.clear()
            }
            memo.prevRows.clear()
            memo.prevRows.addAll(rows)
            memo.lastLoading = loading
        }
        memo.resolvedKeys = resolvedKeys
        result = ConversationRowAnchoring(
            list = list,
            tailFollow = tailFollow,
            canonicalRowIds = resolvedKeys,
            arrivingRowIds = arrivingRowIds,
            rowHeights = memo.rowHeights,
            measuredRowHeights = memo.measuredRowHeights,
            pendingArrivalRowIds = memo.pendingArrivalRowIds,
            processExpansions = memo.processExpansions,
        )
        memo.anchoring = result
    }
    if (!loading) {
        rows.forEach { row ->
            if (row.process) {
                val rowKey = resolvedKeys[row.id] ?: row.id
                val turnOpen = row.id == openProcessRowId
                val prevObserved = memo.observedProcessRows[rowKey]
                if (prevObserved == null || prevObserved.row !== row || prevObserved.turnOpen != turnOpen || prevObserved.cli != cli || prevObserved.active) {
                    val entries = processGroupDisplayEntries(row, cli)
                    val active = processGroupHasActive(entries, turnOpen = turnOpen)
                    ProcessDurationStore.observe("$identity:$rowKey", active)
                    memo.observedProcessRows[rowKey] = ObservedProcessRowState(row, turnOpen, cli, active)
                }
            }
        }
    }
    return result
}

@Composable
internal fun ConversationProcessRowItem(
    identity: String,
    rowKey: String,
    animateArrival: Boolean,
    topSpacing: Dp,
    entries: List<ConversationItem>,
    cli: String,
    durationMsOverride: Long? = null,
    fallbackDurationMs: Long? = null,
    turnOpen: Boolean = false,
    expansionState: ProcessGroupExpansionState? = null,
    taskPlan: TaskPlan? = null,
    taskPlanRunning: Boolean = false,
) {
    var rowIntroduced by rememberSaveable(identity, rowKey) { mutableStateOf(!animateArrival) }
    LaunchedEffect(Unit) { rowIntroduced = true }
    val processContent: @Composable () -> Unit = {
        Column(
            Modifier.padding(top = topSpacing),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val hasProcessBody = entries.isNotEmpty() || turnOpen
            if (hasProcessBody) {
                ProcessGroup(
                    entries,
                    cli = cli,
                    animateInitialArrival = false,
                    durationKey = "$identity:$rowKey",
                    durationMsOverride = durationMsOverride,
                    fallbackDurationMs = fallbackDurationMs,
                    turnOpen = turnOpen,
                    expansionState = expansionState,
                    taskPlan = taskPlan,
                    taskPlanRunning = taskPlanRunning,
                    taskPlanIdentity = identity,
                )
            } else if (taskPlan != null) {
                TaskPlanTree(
                    identity = identity,
                    plan = taskPlan,
                    running = taskPlanRunning,
                    indented = false,
                )
            }
        }
    }
    if (animateArrival) {
        TopReveal(expanded = rowIntroduced) { processContent() }
    } else {
        processContent()
    }
}

internal val LocalManualLayoutToggle = compositionLocalOf<(() -> Unit)?> { null }

internal class ObservableReaderSet<T>(
    private val delegate: LinkedHashSet<T> = LinkedHashSet(),
) : MutableSet<T> by delegate {
    var revision by mutableIntStateOf(0)
        private set

    override fun add(element: T): Boolean = delegate.add(element).also { if (it) revision++ }

    override fun remove(element: T): Boolean = delegate.remove(element).also { if (it) revision++ }

    override fun addAll(elements: Collection<T>): Boolean = delegate.addAll(elements).also { if (it) revision++ }

    override fun removeAll(elements: Collection<T>): Boolean = delegate.removeAll(elements).also { if (it) revision++ }

    override fun retainAll(elements: Collection<T>): Boolean = delegate.retainAll(elements).also { if (it) revision++ }

    override fun clear() {
        if (delegate.isNotEmpty()) {
            delegate.clear()
            revision++
        }
    }

    fun invalidate() {
        revision++
    }
}

internal class ConversationViewportAnchorHost(
    private val list: LazyListState,
    private val tailFollow: ConversationTailFollow,
    private val scope: CoroutineScope,
    private val viewportTopWindowY: () -> Float,
    private val viewportBottomWindowY: () -> Float,
    private val topChromeGapPx: Int,
) {
    val gestureRevision: Int get() = tailFollow.gestureRevision

    fun collapseToolBody(
        readHeaderTopWindowY: () -> Float?,
        onCollapse: () -> Unit,
    ) {
        val headerTop = readHeaderTopWindowY()
        val targetY = viewportTopWindowY()
        val toolbarBottom = targetY - topChromeGapPx
        tailFollow.notifyToolBodyCollapse()
        if (headerTop == null || !headerTop.isFinite() || viewportBottomWindowY() <= targetY ||
            headerTop >= toolbarBottom - 0.5f
        ) {
            onCollapse()
            return
        }
        val startRev = tailFollow.gestureRevision
        scope.launch {
            tailFollow.anchoringInProgress = true
            try {
                val delta = headerTop - targetY
                if (abs(delta) > 1f) {
                    list.animateScrollBy(delta, spatialPxSpring())
                }
                if (tailFollow.gestureRevision != startRev) return@launch
                withFrameNanos { }
                if (tailFollow.gestureRevision != startRev) return@launch
                val afterTop = readHeaderTopWindowY()
                if (afterTop != null) {
                    val residual = afterTop - targetY
                    if (abs(residual) > 2f && ((residual < 0f && list.canScrollBackward) || (residual > 0f && list.canScrollForward))) {
                        list.animateScrollBy(residual, spatialPxSpring())
                        if (tailFollow.gestureRevision != startRev) return@launch
                        withFrameNanos { }
                    }
                }
            } finally {
                tailFollow.anchoringInProgress = false
            }
            if (tailFollow.gestureRevision == startRev) {
                tailFollow.suppressFollowUntilNanos = System.nanoTime() + 900_000_000L
                onCollapse()
            }
        }
    }
}

internal val LocalConversationViewportAnchor = compositionLocalOf<ConversationViewportAnchorHost?> { null }

internal fun conversationTailDistance(
    list: LazyListState,
    readingSpaceBottomPx: Int = 0,
): Int? {
    val info = list.layoutInfo
    if (info.totalItemsCount <= 0) return 0
    val last = info.visibleItemsInfo.lastOrNull() ?: return null
    if (last.index != info.totalItemsCount - 1) return null
    val usableEnd = info.viewportEndOffset - info.afterContentPadding
    val contentHeight = (last.size - readingSpaceBottomPx.coerceAtLeast(0)).coerceAtLeast(0)
    return (last.offset + contentHeight - usableEnd).coerceAtLeast(0)
}

internal class ConversationTailFollow(
    private val list: LazyListState,
    private val scope: CoroutineScope,
    private val nearBottomPx: Int,
) {
    val overscrollState = OverScrollState()
    internal var readingSpaceBottomPx = 0
    internal var readingSpaceActive by mutableStateOf(false)
    internal var collapseHoldPx by mutableIntStateOf(0)
    internal var heldTotalPx = 0
    internal var anyRevealAnimating by mutableStateOf(false)
    internal var collapseSettling by mutableStateOf(false)
    internal var preserveCollapseViewport by mutableStateOf(false)
        private set
    internal val manualLayoutPulse = mutableIntStateOf(0)
    internal fun resetReadingSpace() {
        readingSpaceActive = false
    }
    val atTail by derivedStateOf {
        !list.canScrollForward || conversationTailDistance(list, readingSpaceBottomPx) == 0
    }
    internal var followingTail by mutableStateOf(true)
    internal var anchoringInProgress by mutableStateOf(false)
    internal var suppressFollowUntilNanos by mutableLongStateOf(0L)
    internal var gestureRevision by mutableIntStateOf(0)
        private set
    private var lastDragTowardTail = false
    var userNavigated = false
        private set

    fun notifyManualLayoutToggle() = notifyManualLayoutToggle(preserveCollapseViewport = false)

    fun notifyToolBodyCollapse() = notifyManualLayoutToggle(preserveCollapseViewport = true)

    private fun notifyManualLayoutToggle(preserveCollapseViewport: Boolean) {
        this.preserveCollapseViewport = preserveCollapseViewport
        followingTail = false
        suppressFollowUntilNanos = System.nanoTime() + 900_000_000L
        gestureRevision++
        manualLayoutPulse.intValue++
    }

    val nestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && available.y != 0f) {
                preserveCollapseViewport = false
                gestureRevision++
                userNavigated = true
                lastDragTowardTail = available.y < 0f
                if (available.y > 0f) {
                    followingTail = false
                } else {
                    if (collapseHoldPx > 0 && list.canScrollForward) {
                        val pullPx = (-available.y).roundToInt().coerceAtLeast(1)
                        val reduction = minOf(collapseHoldPx, pullPx)
                        collapseHoldPx -= reduction
                        heldTotalPx = (heldTotalPx - reduction).coerceAtLeast(0)
                    }
                    val tailDist = conversationTailDistance(list, readingSpaceBottomPx)
                    if (!list.canScrollForward || tailDist == 0) {
                        followingTail = true
                    }
                }
            }
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            val towardTail = lastDragTowardTail
            lastDragTowardTail = false
            val revision = gestureRevision
            if (towardTail) scope.launch {
                withFrameNanos { }
                snapshotFlow { !list.isScrollInProgress && !overscrollState.isOverScrollActive }.first { it }
                if (revision == gestureRevision && !anyRevealAnimating && !collapseSettling && collapseHoldPx == 0) {
                    val distance = conversationTailDistance(list, readingSpaceBottomPx)
                    if (!readingSpaceActive && distance != null && distance in 1..nearBottomPx) {
                        list.animateScrollBy(distance.toFloat(), spatialSpring())
                    }
                    if (!list.canScrollForward || conversationTailDistance(list, readingSpaceBottomPx) == 0) {
                        followingTail = true
                    }
                }
            }
            return Velocity.Zero
        }
    }

    suspend fun jumpToTail(list: LazyListState = this.list) {
        preserveCollapseViewport = false
        gestureRevision++
        lastDragTowardTail = false
        collapseHoldPx = 0
        heldTotalPx = 0
        collapseSettling = false
        followingTail = true
        val total = list.layoutInfo.totalItemsCount
        if (total <= 0) return
        list.scrollToItem(total - 1)
        conversationTailDistance(list, readingSpaceBottomPx)?.takeIf { it > 0 }?.let { list.scrollBy(it.toFloat()) }
        followingTail = true
    }

    suspend fun anchorRowToTop(
        index: Int,
        anchorOffsetPx: Int = 0,
        list: LazyListState = this.list,
    ) {
        if (index < 0) return
        preserveCollapseViewport = false
        val startRev = ++gestureRevision
        lastDragTowardTail = false
        collapseHoldPx = 0
        heldTotalPx = 0
        collapseSettling = false
        followingTail = true
        anchoringInProgress = true
        try {
            withFrameNanos { }
            if (gestureRevision != startRev) return
            if (list.layoutInfo.totalItemsCount <= index) {
                snapshotFlow { list.layoutInfo.totalItemsCount > index }.first { it }
                withFrameNanos { }
                if (gestureRevision != startRev) return
            }
            val targetOffset = -anchorOffsetPx
            var visible = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
            if (visible == null) {
                if (index > 0) {
                    val info = list.layoutInfo
                    val usableEnd = (info.viewportEndOffset - info.afterContentPadding).coerceAtLeast(0)
                    val maxVisibleStart = (info.viewportEndOffset - 2).coerceAtLeast(0)
                    val launchOffset = minOf(usableEnd, maxVisibleStart)
                    list.scrollToItem(index - 1, 0)
                    val prev = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index - 1 }
                    if (prev != null) {
                        if (prev.size > launchOffset) {
                            list.scrollToItem(index - 1, (prev.size - launchOffset).coerceAtLeast(0))
                        } else if (prev.size < launchOffset) {
                            list.scrollBy((prev.size - launchOffset).toFloat())
                        }
                    }
                    visible = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                    if (visible == null && prev != null && prev.size > maxVisibleStart) {
                        list.scrollToItem(index - 1, (prev.size - maxVisibleStart).coerceAtLeast(0))
                        visible = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                    }
                } else {
                    list.scrollToItem(0, anchorOffsetPx.coerceAtLeast(0))
                    visible = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
                }
            }
            if (gestureRevision != startRev) return
            if (visible != null) {
                val delta = visible.offset - targetOffset
                if (abs(delta) > 1) {
                    list.animateScrollBy(delta.toFloat(), spatialSpring())
                }
            } else {
                list.scrollToItem(index, anchorOffsetPx.coerceAtLeast(0))
            }
            if (gestureRevision != startRev) return
            val settled = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
            if (settled == null) {
                list.scrollToItem(index, anchorOffsetPx.coerceAtLeast(0))
            } else {
                val rem = settled.offset - targetOffset
                if (abs(rem) > 1) {
                    list.scrollBy(rem.toFloat())
                }
            }
        } finally {
            anchoringInProgress = false
            if (gestureRevision == startRev) {
                followingTail = true
            }
        }
    }
}

private class ImeOpenAlignment {
    var lastImePx = 0
    var peakImePx by mutableIntStateOf(0)
    var sessionToken by mutableIntStateOf(0)
    var armed by mutableStateOf(false)
    var armedGestureRevision = 0
    var minClearBottom = 0
    var pendingScrollPx = 0f
}

private data class TailFollowSnapshot(
    val totalItems: Int,
    val lastVisibleIndex: Int,
    val lastKey: Any?,
    val lastOffset: Int,
    val lastSize: Int,
    val afterContentPadding: Int,
    val tailDistance: Int?,
    val scrolling: Boolean,
    val atBottom: Boolean,
    val following: Boolean,
    val holdingCollapse: Boolean,
    val anchoring: Boolean,
    val readingSpaceActive: Boolean,
)

@Composable
internal fun rememberConversationTailFollow(
    list: LazyListState,
    identity: String = "conversation",
    ready: Boolean = true,
    imeBottomPx: Int = WindowInsets.ime.getBottom(LocalDensity.current),
    followTailGrowth: Boolean = false,
): ConversationTailFollow {
    var initiallyPositioned by rememberSaveable(identity) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val nearBottomPx = with(LocalDensity.current) { 48.dp.roundToPx() }
    val navigation = remember(list, identity, scope, nearBottomPx) {
        ConversationTailFollow(list, scope, nearBottomPx)
    }
    val imeAlignment = remember(list, identity) { ImeOpenAlignment() }
    val dropTolerancePx = with(LocalDensity.current) { 24.dp.roundToPx() }
    if (imeBottomPx <= 0) {
        imeAlignment.lastImePx = 0
        imeAlignment.peakImePx = 0
        imeAlignment.pendingScrollPx = 0f
        if (imeAlignment.armed) imeAlignment.armed = false
    } else if (imeAlignment.lastImePx <= 0) {
        val info = list.layoutInfo
        imeAlignment.lastImePx = imeBottomPx
        imeAlignment.peakImePx = imeBottomPx
        val last = info.visibleItemsInfo.lastOrNull()
        val tailDist = conversationTailDistance(list, navigation.readingSpaceBottomPx)
        val nearWindowPx = maxOf(nearBottomPx * 2, info.afterContentPadding)
        val nearTail = !list.canScrollForward || (tailDist != null && tailDist in 0..nearWindowPx)
        if (ready && last != null && nearTail) {
            imeAlignment.armedGestureRevision = navigation.gestureRevision
            val contentHeight = (last.size - navigation.readingSpaceBottomPx.coerceAtLeast(0)).coerceAtLeast(0)
            val clearBottom = info.viewportEndOffset - info.afterContentPadding
            val contentBottom = last.offset + contentHeight
            imeAlignment.minClearBottom = minOf(clearBottom, contentBottom)
            imeAlignment.pendingScrollPx = (contentBottom - clearBottom).coerceAtLeast(0).toFloat()
            imeAlignment.sessionToken++
            imeAlignment.armed = true
        } else if (imeAlignment.armed) {
            imeAlignment.pendingScrollPx = 0f
            imeAlignment.armed = false
        }
    } else {
        imeAlignment.lastImePx = imeBottomPx
        if (imeBottomPx > imeAlignment.peakImePx) {
            imeAlignment.peakImePx = imeBottomPx
        } else if (imeAlignment.peakImePx - imeBottomPx > dropTolerancePx) {
            imeAlignment.pendingScrollPx = 0f
            if (imeAlignment.armed) imeAlignment.armed = false
        }
    }
    val activeImeToken = if (imeAlignment.armed) imeAlignment.sessionToken else 0
    if (activeImeToken > 0) {
        LaunchedEffect(list, navigation, activeImeToken) {
            snapshotFlow {
                val info = list.layoutInfo
                listOf(info.viewportEndOffset - info.afterContentPadding, imeAlignment.peakImePx, navigation.gestureRevision)
            }.collectLatest { state ->
                val clearBottom = state[0]
                val gestureRev = state[2]
                if (!imeAlignment.armed || gestureRev != imeAlignment.armedGestureRevision) {
                    imeAlignment.pendingScrollPx = 0f
                    imeAlignment.armed = false
                    return@collectLatest
                }
                if (clearBottom < imeAlignment.minClearBottom) {
                    imeAlignment.pendingScrollPx += (imeAlignment.minClearBottom - clearBottom).toFloat()
                    imeAlignment.minClearBottom = clearBottom
                }
                var retries = 0
                while (imeAlignment.pendingScrollPx > 0.5f && imeAlignment.armed && navigation.gestureRevision == imeAlignment.armedGestureRevision) {
                    val needed = imeAlignment.pendingScrollPx
                    val consumed = list.scrollBy(needed)
                    imeAlignment.pendingScrollPx = (imeAlignment.pendingScrollPx - consumed).coerceAtLeast(0f)
                    if (imeAlignment.pendingScrollPx <= 0.5f) {
                        imeAlignment.pendingScrollPx = 0f
                        break
                    }
                    if (consumed <= 0.5f) {
                        if (!list.canScrollForward || retries >= 3) break
                        retries++
                    } else {
                        retries = 0
                    }
                    withFrameNanos { }
                }
                delay(400)
                imeAlignment.pendingScrollPx = 0f
                imeAlignment.armed = false
            }
        }
    }
    LaunchedEffect(list, navigation, ready) {
        if (ready && !initiallyPositioned) {
            snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > 0 }
            withFrameNanos { }
            if (!navigation.userNavigated && !navigation.anchoringInProgress) {
                list.scrollToItem(list.layoutInfo.totalItemsCount - 1)
                conversationTailDistance(list, navigation.readingSpaceBottomPx)?.takeIf { it > 0 }?.let { list.scrollBy(it.toFloat()) }
                navigation.followingTail = true
            }
            initiallyPositioned = true
        }
    }
    LaunchedEffect(list, navigation) {
        snapshotFlow {
            Triple(
                navigation.anyRevealAnimating,
                navigation.collapseHoldPx > 0,
                navigation.gestureRevision to (list.isScrollInProgress || navigation.overscrollState.isOverScrollActive || navigation.anchoringInProgress),
            )
        }.collectLatest { (animating, hasHold, gestureAndScrolling) ->
                if (animating || !hasHold) return@collectLatest
                if (gestureAndScrolling.second) return@collectLatest
                delay(120L)
                withFrameNanos { }
                if (navigation.anyRevealAnimating || navigation.collapseHoldPx <= 0 || navigation.gestureRevision != gestureAndScrolling.first) return@collectLatest
                val info = list.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull { it.index == info.totalItemsCount - 1 }
                val hold = navigation.collapseHoldPx
                val deficitPx = if (last != null && list.canScrollBackward) {
                    val usableEnd = info.viewportEndOffset - info.afterContentPadding
                    val naturalBottom = last.offset + (last.size - hold).coerceAtLeast(0)
                    (usableEnd - naturalBottom).coerceAtLeast(0)
                } else {
                    0
                }
                val startHold = minOf(hold, deficitPx)
                if (navigation.preserveCollapseViewport) {
                    navigation.heldTotalPx = (navigation.heldTotalPx - (hold - startHold)).coerceAtLeast(0)
                    navigation.collapseHoldPx = startHold
                    return@collectLatest
                }
                if (startHold <= 0) {
                    navigation.collapseHoldPx = 0
                    navigation.heldTotalPx = 0
                    navigation.collapseSettling = false
                    if (!list.canScrollForward && (conversationTailDistance(list, navigation.readingSpaceBottomPx) ?: 0) == 0) {
                        navigation.followingTail = true
                    }
                    return@collectLatest
                }
                val startRev = navigation.gestureRevision
                navigation.collapseSettling = true
                navigation.collapseHoldPx = startHold
                try {
                    val anim = Animatable(startHold.toFloat(), Float.VectorConverter, 0.5f)
                    var lastAnimHold = startHold
                    anim.animateTo(0f, slowSettleTween()) {
                        if (navigation.gestureRevision != startRev || navigation.anyRevealAnimating || navigation.collapseHoldPx <= 0) {
                            return@animateTo
                        }
                        val targetHold = value.roundToInt().coerceAtLeast(0)
                        val step = (lastAnimHold - targetHold).coerceAtLeast(0)
                        lastAnimHold = targetHold
                        if (step > 0) {
                            navigation.collapseHoldPx = (navigation.collapseHoldPx - step).coerceAtLeast(0)
                        }
                    }
                    if (!navigation.anyRevealAnimating && navigation.gestureRevision == startRev) {
                        navigation.collapseHoldPx = 0
                        navigation.heldTotalPx = 0
                        if (!list.canScrollForward && (conversationTailDistance(list, navigation.readingSpaceBottomPx) ?: 0) == 0) {
                            navigation.followingTail = true
                        }
                    }
                } finally {
                    navigation.collapseSettling = false
                }
            }
    }
    if (followTailGrowth && ready) {
        LaunchedEffect(list, navigation, initiallyPositioned) {
            if (!initiallyPositioned) return@LaunchedEffect
            val initInfo = list.layoutInfo
            var prevTotalItems = initInfo.totalItemsCount
            val initLast = initInfo.visibleItemsInfo.lastOrNull()
            var prevLastKey: Any? = initLast?.key
            var prevLastOffset = initLast?.offset ?: 0
            var prevLastSize = initLast?.let { (it.size - navigation.readingSpaceBottomPx.coerceAtLeast(0)).coerceAtLeast(0) } ?: 0
            var prevAfterContentPadding = initInfo.afterContentPadding
            var prevReadingSpaceActive = navigation.readingSpaceActive
            var deferredTailFollow = false
            snapshotFlow {
                val info = list.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()
                val tailDist = conversationTailDistance(list, navigation.readingSpaceBottomPx)
                val lastContentSize = last?.let { (it.size - navigation.readingSpaceBottomPx.coerceAtLeast(0)).coerceAtLeast(0) } ?: 0
                TailFollowSnapshot(
                    totalItems = info.totalItemsCount,
                    lastVisibleIndex = last?.index ?: -1,
                    lastKey = last?.key,
                    lastOffset = last?.offset ?: 0,
                    lastSize = lastContentSize,
                    afterContentPadding = info.afterContentPadding,
                    tailDistance = tailDist,
                    scrolling = list.isScrollInProgress || navigation.overscrollState.isOverScrollActive,
                    atBottom = !list.canScrollForward && (tailDist == null || tailDist == 0),
                    following = navigation.followingTail,
                    holdingCollapse = navigation.anyRevealAnimating || navigation.collapseSettling || navigation.collapseHoldPx > 0,
                    anchoring = navigation.anchoringInProgress,
                    readingSpaceActive = navigation.readingSpaceActive,
                )
            }.collect { snap ->
                val itemAdded = snap.totalItems > prevTotalItems && prevTotalItems > 0
                val prevContentBottom = prevLastOffset + prevLastSize
                val currContentBottom = snap.lastOffset + snap.lastSize
                val tailGrew = snap.lastKey != prevLastKey ||
                    snap.lastSize > prevLastSize ||
                    (snap.lastKey == prevLastKey && !snap.scrolling && currContentBottom > prevContentBottom)
                val paddingGrew = snap.afterContentPadding > prevAfterContentPadding && imeBottomPx <= 0
                val readingSpaceExhausted = prevReadingSpaceActive && !snap.readingSpaceActive
                prevTotalItems = snap.totalItems
                prevLastKey = snap.lastKey
                prevLastOffset = snap.lastOffset
                prevLastSize = snap.lastSize
                prevAfterContentPadding = snap.afterContentPadding
                prevReadingSpaceActive = snap.readingSpaceActive
                if (!snap.following) {
                    deferredTailFollow = false
                }
                if (snap.holdingCollapse) {
                    if (snap.following && (itemAdded || tailGrew || paddingGrew || readingSpaceExhausted)) {
                        deferredTailFollow = true
                    }
                    return@collect
                }
                if (snap.anchoring) {
                    if (snap.following && !snap.readingSpaceActive && (itemAdded || tailGrew || paddingGrew || readingSpaceExhausted)) {
                        deferredTailFollow = true
                    }
                    return@collect
                }
                if (snap.readingSpaceActive || System.nanoTime() < navigation.suppressFollowUntilNanos) {
                    return@collect
                }
                if (snap.atBottom && !snap.scrolling) {
                    navigation.followingTail = true
                }
                if (!snap.following || snap.scrolling || snap.totalItems <= 0) return@collect
                val shouldCatchUp = deferredTailFollow
                deferredTailFollow = false
                if ((itemAdded || tailGrew || readingSpaceExhausted || shouldCatchUp) && snap.lastVisibleIndex < snap.totalItems - 1) {
                    list.scrollToItem(snap.totalItems - 1)
                    conversationTailDistance(list, navigation.readingSpaceBottomPx)?.takeIf { it > 0 }?.let { list.scrollBy(it.toFloat()) }
                } else if ((tailGrew || paddingGrew || readingSpaceExhausted || shouldCatchUp) && snap.tailDistance != null && snap.tailDistance > 0) {
                    list.scrollBy(snap.tailDistance.toFloat())
                }
            }
        }
    }
    return navigation
}
