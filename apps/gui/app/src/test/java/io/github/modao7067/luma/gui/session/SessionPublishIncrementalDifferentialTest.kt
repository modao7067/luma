package io.github.modao7067.luma.gui.session

import io.github.modao7067.luma.gui.agent.CodexSubAgents
import io.github.modao7067.luma.gui.agent.NativeCliStatePolicy
import io.github.modao7067.luma.gui.agent.PendingApproval
import io.github.modao7067.luma.gui.agent.obj
import io.github.modao7067.luma.gui.agent.withMediaContext
import io.github.modao7067.luma.gui.i18n.tr
import io.github.modao7067.luma.gui.runtime.NativeCliRuntimePolicy
import io.github.modao7067.luma.gui.ui.SessionProcessDurationTracker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class SessionPublishIncrementalDifferentialTest {
    private class PublishSessionNode(
        val record: SessionRecord,
        var rawView: SessionView,
        var projectedView: SessionView,
        var observing: Boolean = true,
        var dormant: Boolean = false,
        var hydrating: Boolean = false,
        var releasing: Boolean = false,
        var idleConfirmed: Boolean = true,
        var firstSendPending: Boolean = false,
        var dispatchStorageBlocked: Boolean = false,
        var blockedWriteSeq: Long = 0L,
        var userStoppedTurn: Boolean = false,
        var wasViewingInForeground: Boolean = false,
        var foregroundViewedEpoch: Int = 0,
        var models: List<ModelOption> = emptyList(),
        var lastDurationSignature: DurationSignature? = null,
        var cachedDurationsSnapshot: Map<String, Long> = if (record.processDurations.isEmpty()) emptyMap() else LinkedHashMap(record.processDurations),
        val deliveryItems: MutableMap<String, ConversationItem> = linkedMapOf(),
        val activity: SessionActivityState = SessionActivityState(record),
        val durationTracker: SessionProcessDurationTracker = SessionProcessDurationTracker(clockMs = { 10_000L }),
        val notificationTracker: SessionNotificationTracker = SessionNotificationTracker(),
        val dispatchedSubmissionIds: MutableList<String> = mutableListOf(),
    )

    private data class DurationSignature(
        val connected: Boolean,
        val loading: Boolean,
        val hydrating: Boolean,
        val activeTurnId: String?,
        val subAgentsRef: List<SubAgentState>,
        val messageCount: Int,
        val lastId: String?,
        val lastRole: String?,
        val lastKind: String?,
        val lastTurnId: String?,
        val lastOutcome: String?,
        val lastDelivery: String?,
        val prefixSignature: Int,
    )

    private data class PublishOutcome(
        val summaries: List<SessionSummary>,
        val views: Map<String, SessionView>,
        val keepAliveSummary: String,
        val activeNotifications: Map<String, SessionNotificationKind>,
        val viewedEpochs: Map<String, Int>,
        val dispatchLog: Map<String, List<String>>,
        val ledgerSnapshots: Map<String, String>,
        val projectedCount: Int,
    )

    private class PublishEngine(
        private val incremental: Boolean,
        private val environment: String = "noroot",
        nowProvider: () -> Long,
    ) {
        val sessions = LinkedHashMap<String, PublishSessionNode>()
        val clock = SessionActivityClock(0L, nowProvider)
        var foreground: Boolean = true
        var selectedId: String? = null
        var activeSubAgentParentId: String? = null
        var writeSeq: Long = 0L
        val postedNotifications = LinkedHashMap<String, SessionNotificationKind>()
        val dirtyIds = LinkedHashSet<String>()
        var allDirty: Boolean = true
        var sessionsListDirty: Boolean = true
        var cachedSummaries: List<SessionSummary> = emptyList()
        var onSessionProjected: ((String) -> Unit)? = null

        fun add(record: SessionRecord, connected: Boolean = true, activeTurnId: String? = null, models: List<ModelOption> = emptyList()) {
            val summary = baseSummary(record)
            val initial = SessionView(
                summary = summary,
                connected = connected,
                activeTurnId = activeTurnId,
                processDurations = if (record.processDurations.isEmpty()) emptyMap() else LinkedHashMap(record.processDurations),
            )
            sessions[record.id] = PublishSessionNode(record, initial, initial, models = models)
            markDirty(record.id)
            sessionsListDirty = true
        }

        fun remove(id: String) {
            sessions.remove(id)
            postedNotifications.remove(id)
            dirtyIds.remove(id)
            sessionsListDirty = true
        }

        fun markDirty(id: String) {
            dirtyIds.add(id)
        }

        fun markAllDirty() {
            allDirty = true
            sessionsListDirty = true
        }

        fun select(id: String?) {
            val prev = selectedId
            selectedId = id
            prev?.let(::markDirty)
            id?.let(::markDirty)
        }

        fun applyForeground(visible: Boolean) {
            if (foreground != visible) {
                foreground = visible
                markAllDirty()
            }
        }

        fun setSubAgentParent(parentId: String?) {
            val prev = activeSubAgentParentId
            activeSubAgentParentId = parentId
            prev?.let(::markDirty)
            parentId?.let(::markDirty)
        }

        fun blockStorage(id: String): Long {
            val seq = ++writeSeq
            val node = sessions[id] ?: return seq
            node.dispatchStorageBlocked = true
            node.blockedWriteSeq = seq
            markDirty(id)
            return seq
        }

        fun nextWriteSeq(): Long = ++writeSeq

        fun onPersistCommitted(committedSeq: Long): Boolean {
            var cleared = false
            for (s in sessions.values) {
                if (s.dispatchStorageBlocked && committedSeq > s.blockedWriteSeq) {
                    s.dispatchStorageBlocked = false
                    markDirty(s.record.id)
                    cleared = true
                }
            }
            return cleared
        }

        private fun baseSummary(r: SessionRecord) = SessionSummary(
            id = r.id,
            title = if (SessionTitlePolicy.isUnnamed(r.title)) SessionTitlePolicy.unnamed else r.title,
            environment = r.environment,
            cwd = r.cwd,
            model = r.model,
            threadId = r.threadId,
            cli = r.cli,
            lastActiveAt = r.lastActiveAt,
            hasUnreadDot = r.unread,
        )

        private fun isRunning(v: SessionView): Boolean = v.connected && !v.loading && v.activeTurnId != null

        private fun cliServiceUpdateImpact(s: PublishSessionNode): String {
            val task = NativeCliRuntimePolicy.task(s.record.cli)
            val clis = CliCatalog.ids.filter { it in CliCatalog.bridged && NativeCliRuntimePolicy.task(it) == task }
            val running = sessions.values.filter {
                it.record.environment == s.record.environment &&
                    it.record.cli in clis &&
                    isRunning(it.rawView)
            }.map { it.record.cli }
            return tr("更新目标：${s.record.environment} · $task。\n", "Update target: ${s.record.environment} · $task.\n") +
                NativeCliStatePolicy.serviceUpdateImpact(clis, running)
        }

        private fun canDispatchLocal(s: PublishSessionNode): Boolean =
            !s.releasing && s.observing && s.rawView.connected && !s.rawView.loading && !s.rawView.configuring && !s.dispatchStorageBlocked

        private fun computeDurationSignature(
            connected: Boolean,
            loading: Boolean,
            hydrating: Boolean,
            activeTurnId: String?,
            messages: List<ConversationItem>,
            subAgents: List<SubAgentState>,
        ): DurationSignature {
            var hash = 1
            val prefixEnd = (messages.size - 1).coerceAtLeast(0)
            for (i in 0 until prefixEnd) {
                val m = messages[i]
                hash = 31 * hash + m.id.hashCode()
                hash = 31 * hash + m.role.hashCode()
                hash = 31 * hash + m.kind.hashCode()
                hash = 31 * hash + m.turnId.hashCode()
                hash = 31 * hash + m.outcome.hashCode()
                hash = 31 * hash + m.delivery.hashCode()
            }
            val last = messages.lastOrNull()
            return DurationSignature(
                connected = connected,
                loading = loading,
                hydrating = hydrating,
                activeTurnId = activeTurnId,
                subAgentsRef = subAgents,
                messageCount = messages.size,
                lastId = last?.id,
                lastRole = last?.role,
                lastKind = last?.kind,
                lastTurnId = last?.turnId,
                lastOutcome = last?.outcome,
                lastDelivery = last?.delivery,
                prefixSignature = hash,
            )
        }

        private fun scopeMessages(s: PublishSessionNode, messages: List<ConversationItem>): List<ConversationItem> {
            var changed = false
            val out = ArrayList<ConversationItem>(messages.size)
            for (item in messages) {
                val mapped = item.withMediaContext(s.record.id, s.record.cwd, s.record.threadId)
                if (mapped !== item) changed = true
                out.add(mapped)
            }
            return if (changed) out else messages
        }

        fun publish(dirtySessionId: String? = null): PublishOutcome {
            if (dirtySessionId == null) {
                allDirty = true
            } else {
                dirtyIds.add(dirtySessionId)
            }
            val batchIds: LinkedHashSet<String>
            if (!incremental || allDirty) {
                allDirty = false
                dirtyIds.clear()
                batchIds = LinkedHashSet(sessions.keys)
            } else {
                batchIds = LinkedHashSet(dirtyIds)
                dirtyIds.clear()
            }

            if (incremental) {
                val activeSelected = selectedId?.takeIf { foreground && activeSubAgentParentId != it }
                if (activeSelected != null && activeSelected !in batchIds) {
                    sessions[activeSelected]?.let { it.foregroundViewedEpoch++ }
                }
            }

            val processed = HashSet<String>()
            val queue = ArrayDeque<String>(batchIds)
            var summaryChanged = false
            var projectedCount = 0

            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (!processed.add(id)) continue
                val s = sessions[id] ?: continue
                projectedCount++

                val wasRunning = isRunning(s.projectedView)
                val nowRunning = isRunning(s.rawView)
                if (incremental && wasRunning != nowRunning && s.record.cli in CliCatalog.bridged) {
                    val task = NativeCliRuntimePolicy.task(s.record.cli)
                    for (peer in sessions.values) {
                        if (peer.record.id != id &&
                            peer.record.environment == s.record.environment &&
                            peer.record.cli in CliCatalog.bridged &&
                            NativeCliRuntimePolicy.task(peer.record.cli) == task &&
                            (peer.rawView.cliServiceUpdateRequired || peer.rawView.cliServiceUpdateAvailable) &&
                            peer.record.id !in processed
                        ) {
                            queue.addLast(peer.record.id)
                        }
                    }
                }

                if (canDispatchLocal(s)) {
                    for (sub in s.record.submissions.filter(SubmissionLedger::isLocal)) {
                        s.dispatchedSubmissionIds += sub.id
                        SubmissionLedger.state(s.record, sub.id, "pending")
                    }
                }

                val viewingInForeground = foreground && selectedId == s.record.id && activeSubAgentParentId != s.record.id
                val enteredForegroundView = viewingInForeground && !s.wasViewingInForeground
                if (viewingInForeground) s.foregroundViewedEpoch++
                s.wasViewingInForeground = viewingInForeground

                val rawMessages = s.rawView.messages
                val rawRequests = s.rawView.requests
                s.activity.reconcile(
                    s.record,
                    s.rawView.connected,
                    s.rawView.loading,
                    s.hydrating,
                    s.rawView.activeTurnId,
                    rawMessages,
                    rawRequests,
                    viewingInForeground,
                    clock,
                )
                when (val decision = s.notificationTracker.reconcile(
                    connected = s.rawView.connected,
                    loading = s.rawView.loading,
                    hydrating = s.hydrating,
                    turnActive = s.rawView.activeTurnId != null,
                    turnCompleted = s.activity.lastTurnCompleted,
                    consumeUserStop = { val stopped = s.userStoppedTurn; s.userStoppedTurn = false; stopped },
                    requests = rawRequests,
                    viewingInForeground = viewingInForeground,
                )) {
                    is SessionNotificationDecision.Post -> postedNotifications[s.record.id] = decision.kind
                    SessionNotificationDecision.Cancel -> postedNotifications.remove(s.record.id)
                    SessionNotificationDecision.None -> if (enteredForegroundView) postedNotifications.remove(s.record.id)
                }

                val prevProjected = s.projectedView
                val nextView: SessionView = if (s.dormant) {
                    s.durationTracker.reconcile(s.record.processDurations, false, false, false, null, emptyList(), emptyList())
                    val candidateSummary = baseSummary(s.record).copy(status = tr("休眠", "Dormant"))
                    val stableSummary = if (candidateSummary == prevProjected.summary) prevProjected.summary else candidateSummary
                    val durations = if (s.record.processDurations.isEmpty()) emptyMap() else LinkedHashMap(s.record.processDurations)
                    val stableDurations = if (prevProjected.processDurations == durations) prevProjected.processDurations else durations
                    s.cachedDurationsSnapshot = stableDurations
                    s.rawView.copy(summary = stableSummary, draft = s.record.draft, processDurations = stableDurations)
                } else {
                    val candidateSummary = baseSummary(s.record).copy(
                        modelLabel = s.models.find { it.id == s.record.model }?.label.orEmpty(),
                        hasUnreadDot = s.record.unread || rawRequests.isNotEmpty(),
                        status = when {
                            rawRequests.isNotEmpty() -> tr("等待处理", "Action required")
                            s.rawView.activeTurnId != null -> if (s.rawView.connected) tr("执行中", "Running") else tr("执行状态待同步", "Run state syncing")
                            s.rawView.connected -> tr("空闲", "Idle")
                            else -> tr("未连接", "Disconnected")
                        },
                    )
                    val stableSummary = if (candidateSummary == prevProjected.summary) prevProjected.summary else candidateSummary
                    val nextSkills = if (s.record.skills.isEmpty()) {
                        if (prevProjected.skills.isEmpty()) prevProjected.skills else emptyList()
                    } else {
                        val copy = s.record.skills.toList()
                        if (copy == prevProjected.skills) prevProjected.skills else copy
                    }
                    val busyAttachments = s.rawView.attachments.filter { it.busy }
                    val nextAttachments = if (s.record.images.isEmpty() && busyAttachments.isEmpty()) {
                        if (prevProjected.attachments.isEmpty()) prevProjected.attachments else emptyList()
                    } else {
                        val copy = s.record.images.map { Attachment(it.id, it.uri, it.name) } + busyAttachments
                        if (copy == prevProjected.attachments) prevProjected.attachments else copy
                    }
                    val impact = if (s.rawView.cliServiceUpdateRequired || s.rawView.cliServiceUpdateAvailable) cliServiceUpdateImpact(s) else ""
                    val base = s.rawView.copy(
                        preparingFirstSend = s.firstSendPending,
                        cliServiceUpdateImpact = impact,
                        summary = stableSummary,
                        effort = s.record.effort,
                        skills = nextSkills,
                        attachments = nextAttachments,
                    )
                    val projected = if (incremental &&
                        s.record.submissionId == null &&
                        s.record.submissions.isEmpty() &&
                        s.record.deliveryResults.isEmpty() &&
                        s.deliveryItems.isEmpty() &&
                        s.record.queueDismissals.isEmpty() &&
                        base.queue.isEmpty()
                    ) {
                        val stableQueue = if (prevProjected.queue.isEmpty()) prevProjected.queue else emptyList()
                        base.copy(
                            draft = s.record.draft,
                            queue = stableQueue,
                            sending = false,
                            awaitingHandshake = base.sending && base.activeTurnId == null,
                            uncertainSubmission = false,
                            submissionRecovery = "",
                        )
                    } else {
                        val rawProjected = SubmissionLedger.project(s.record, base, s.deliveryItems)
                        val stableQueue = if (rawProjected.queue == prevProjected.queue) prevProjected.queue else rawProjected.queue
                        if (stableQueue === rawProjected.queue) rawProjected else rawProjected.copy(queue = stableQueue)
                    }
                    val scopedMessages = scopeMessages(s, projected.messages)
                    val withScoped = if (scopedMessages === projected.messages) projected else projected.copy(messages = scopedMessages)

                    val durationSig = computeDurationSignature(
                        withScoped.connected,
                        withScoped.loading,
                        s.hydrating,
                        withScoped.activeTurnId,
                        withScoped.messages,
                        withScoped.subAgents,
                    )
                    val skipDuration = incremental &&
                        s.lastDurationSignature == durationSig &&
                        durationSig.lastRole == "assistant" &&
                        durationSig.lastKind != "task_plan"
                    if (!skipDuration) {
                        val durationsMutated = s.durationTracker.reconcile(
                            s.record.processDurations,
                            withScoped.connected,
                            withScoped.loading,
                            s.hydrating,
                            withScoped.activeTurnId,
                            withScoped.messages,
                            withScoped.subAgents,
                        )
                        s.lastDurationSignature = durationSig
                        if (durationsMutated) {
                            s.cachedDurationsSnapshot = if (s.record.processDurations.isEmpty()) emptyMap() else LinkedHashMap(s.record.processDurations)
                        }
                    }
                    val finalDurations = if (incremental) {
                        s.cachedDurationsSnapshot
                    } else {
                        val fresh = if (s.record.processDurations.isEmpty()) emptyMap() else LinkedHashMap(s.record.processDurations)
                        if (withScoped.processDurations == fresh) withScoped.processDurations else fresh
                    }
                    if (withScoped.processDurations === finalDurations) withScoped else withScoped.copy(processDurations = finalDurations)
                }

                if (nextView.summary != prevProjected.summary) {
                    summaryChanged = true
                }
                s.projectedView = if (nextView == prevProjected) prevProjected else nextView

                val observation = SessionIdlePolicy.observationIntent(s.record, s.projectedView, s.idleConfirmed)
                if (s.record.observationRequired != observation) {
                    s.record.observationRequired = observation
                }
                onSessionProjected?.invoke(id)
            }

            if (!incremental || sessionsListDirty || summaryChanged) {
                cachedSummaries = sortSessionsByActivity(
                    sessions.values.filter { it.record.environment == environment }.map { it.projectedView.summary },
                )
                sessionsListDirty = false
            }

            var runningCount = 0
            var waitingCount = 0
            for (s in sessions.values) {
                if (s.record.environment != environment) continue
                if (s.projectedView.requests.isNotEmpty()) waitingCount++
                else if (s.projectedView.connected && s.projectedView.activeTurnId != null) runningCount++
            }
            val keepAlive = SessionNotifications.keepAliveSummaryText(runningCount, waitingCount)

            return PublishOutcome(
                summaries = cachedSummaries,
                views = sessions.mapValues { it.value.projectedView },
                keepAliveSummary = keepAlive,
                activeNotifications = LinkedHashMap(postedNotifications),
                viewedEpochs = sessions.mapValues { it.value.foregroundViewedEpoch },
                dispatchLog = sessions.mapValues { it.value.dispatchedSubmissionIds.toList() },
                ledgerSnapshots = sessions.mapValues { encodeSessionIndex(listOf(it.value.record)).toString() },
                projectedCount = projectedCount,
            )
        }
    }

    private fun makeSeededEngines(nowRef: LongArray): Pair<PublishEngine, PublishEngine> {
        val full = PublishEngine(incremental = false, environment = "noroot") { nowRef[0] }
        val inc = PublishEngine(incremental = true, environment = "noroot") { nowRef[0] }
        val clis = listOf("Codex", "Claude Code", "Kimi Code", "OpenCode", "Antigravity", "Grok Build")
        for (i in 0 until 12) {
            val env = if (i < 10) "noroot" else "root"
            val cli = clis[i % clis.size]
            val models = listOf(ModelOption("m-$i", "Model $i"))
            fun rec() = SessionRecord(
                id = "s-$i",
                title = "Session $i",
                environment = env,
                cwd = "/work/s-$i",
                model = "m-$i",
                threadId = "th-$i",
                cli = cli,
                lastActiveAt = 1_000_000_000_000L + i * 1_000L,
            )
            full.add(rec(), connected = true, activeTurnId = null, models = models)
            inc.add(rec(), connected = true, activeTurnId = null, models = models)
        }
        full.sessions["s-1"]!!.rawView = full.sessions["s-1"]!!.rawView.copy(cliServiceUpdateAvailable = true)
        inc.sessions["s-1"]!!.rawView = inc.sessions["s-1"]!!.rawView.copy(cliServiceUpdateAvailable = true)
        full.select("s-0")
        inc.select("s-0")
        full.publish()
        inc.publish()
        return full to inc
    }

    private fun assertOutcomesEquivalent(stepLabel: String, full: PublishOutcome, inc: PublishOutcome) {
        assertEquals("$stepLabel summaries", full.summaries, inc.summaries)
        assertEquals("$stepLabel keepAlive", full.keepAliveSummary, inc.keepAliveSummary)
        assertEquals("$stepLabel notifications", full.activeNotifications, inc.activeNotifications)
        assertEquals("$stepLabel viewedEpochs", full.viewedEpochs, inc.viewedEpochs)
        assertEquals("$stepLabel dispatchLog", full.dispatchLog, inc.dispatchLog)
        assertEquals("$stepLabel ledgerSnapshots", full.ledgerSnapshots, inc.ledgerSnapshots)
        assertEquals("$stepLabel views keys", full.views.keys, inc.views.keys)
        for (id in full.views.keys) {
            assertEquals("$stepLabel view[$id]", full.views[id], inc.views[id])
        }
    }

    @Test fun fullAndIncrementalPublishStayIdenticalAcrossRandomizedMultiSessionTrace() {
        val nowRef = longArrayOf(1_700_000_000_000L)
        val (full, inc) = makeSeededEngines(nowRef)
        val rng = Random(20261213L)
        var msgSeq = 0
        var subSeq = 0

        repeat(60) { step ->
            nowRef[0] += 500L
            val activeIds = full.sessions.keys.toList()
            val targetId = activeIds[rng.nextInt(activeIds.size)]
            val eventKind = rng.nextInt(10)

            var dirtyTarget: String? = targetId
            var expectUntouchedReuse = false

            when (eventKind) {
                0, 1 -> {
                    msgSeq++
                    val prevMsgs = full.sessions[targetId]!!.rawView.messages
                    val updatedMsgs = if (prevMsgs.lastOrNull()?.role == "assistant") {
                        prevMsgs.dropLast(1) + prevMsgs.last().copy(text = prevMsgs.last().text + " delta-$msgSeq")
                    } else {
                        prevMsgs + ConversationItem("a-$msgSeq", "assistant", "stream-$msgSeq", turnId = "turn-$step")
                    }
                    val nextTurn = full.sessions[targetId]!!.rawView.activeTurnId ?: "turn-$step"
                    val wasAlreadyRunning = full.sessions[targetId]!!.rawView.activeTurnId != null
                    full.sessions[targetId]!!.rawView = full.sessions[targetId]!!.rawView.copy(activeTurnId = nextTurn, messages = updatedMsgs)
                    inc.sessions[targetId]!!.rawView = inc.sessions[targetId]!!.rawView.copy(activeTurnId = nextTurn, messages = updatedMsgs)
                    if (wasAlreadyRunning) expectUntouchedReuse = true
                }
                2 -> {
                    full.sessions[targetId]!!.rawView = full.sessions[targetId]!!.rawView.copy(activeTurnId = null)
                    inc.sessions[targetId]!!.rawView = inc.sessions[targetId]!!.rawView.copy(activeTurnId = null)
                }
                3 -> {
                    subSeq++
                    val subId = "sub-$subSeq"
                    for (engine in listOf(full, inc)) {
                        val s = engine.sessions[targetId]!!
                        s.record.draft = "queued-$subSeq"
                        SubmissionLedger.begin(s.record, subId, busy = true)
                        SubmissionLedger.state(s.record, subId, "local")
                    }
                }
                4 -> {
                    for (engine in listOf(full, inc)) {
                        val s = engine.sessions[targetId]!!
                        val pending = s.record.submissions.firstOrNull { !it.nativeConsumed && it.state == "pending" }
                        if (pending != null) {
                            SubmissionLedger.accepted(s.record, id = pending.id)
                            val userItem = ConversationItem(pending.id, "user", pending.text, nativeInputEvidence = true)
                            s.rawView = s.rawView.copy(messages = s.rawView.messages + userItem)
                        }
                    }
                }
                5 -> {
                    val req = UserRequest("req-$step", "Approve", "cmd $step")
                    for (engine in listOf(full, inc)) {
                        val s = engine.sessions[targetId]!!
                        val nextReqs = if (s.rawView.requests.isEmpty()) listOf(req) else emptyList()
                        s.rawView = s.rawView.copy(requests = nextReqs)
                    }
                }
                6 -> {
                    val text = "draft-$step"
                    for (engine in listOf(full, inc)) {
                        val s = engine.sessions[targetId]!!
                        s.record.draft = text
                        s.record.draftRevision++
                    }
                }
                7 -> {
                    full.select(targetId)
                    inc.select(targetId)
                    dirtyTarget = targetId
                }
                8 -> {
                    val nextFg = !full.foreground
                    full.applyForeground(nextFg)
                    inc.applyForeground(nextFg)
                    dirtyTarget = null
                }
                else -> {
                    val seq = full.blockStorage(targetId)
                    assertEquals(seq, inc.blockStorage(targetId))
                    val commitSeq = full.nextWriteSeq()
                    assertEquals(commitSeq, inc.nextWriteSeq())
                    full.onPersistCommitted(commitSeq)
                    inc.onPersistCommitted(commitSeq)
                    dirtyTarget = targetId
                }
            }

            val prevIncViews = inc.sessions.mapValues { it.value.projectedView }
            val prevIncSummaries = inc.cachedSummaries

            val fullOut = full.publish()
            val incOut = inc.publish(dirtyTarget)

            assertOutcomesEquivalent("step=$step kind=$eventKind target=$targetId", fullOut, incOut)
            if (expectUntouchedReuse && dirtyTarget != null) {
                assertSame("step=$step summaries list reference reused", prevIncSummaries, incOut.summaries)
                for (id in inc.sessions.keys) {
                    if (id == targetId) continue
                    assertSame("step=$step untouched view[$id]", prevIncViews[id], incOut.views[id])
                    assertSame("step=$step untouched summary[$id]", prevIncViews[id]?.summary, incOut.views[id]?.summary)
                }
                assertTrue("step=$step projected only dirty session", incOut.projectedCount <= 2)
            }
        }
    }

    @Test fun crossSessionStorageBlockRecoveryClearsOnlyForNewerWriteSeqAndDispatchesOnce() {
        val nowRef = longArrayOf(1_700_000_000_000L)
        val full = PublishEngine(incremental = false) { nowRef[0] }
        val inc = PublishEngine(incremental = true) { nowRef[0] }
        for (engine in listOf(full, inc)) {
            engine.add(SessionRecord("a", "Session A", "noroot", "/work/a", threadId = "ta", cli = "Codex"))
            engine.add(SessionRecord("b", "Session B", "noroot", "/work/b", threadId = "tb", cli = "Codex"))
            engine.select("b")
            engine.publish()
        }

        val earlierWriteSeq = full.nextWriteSeq()
        assertEquals(earlierWriteSeq, inc.nextWriteSeq())

        for (engine in listOf(full, inc)) {
            val a = engine.sessions["a"]!!
            a.record.draft = "queued-while-blocked"
            SubmissionLedger.begin(a.record, "sub-a1", busy = true)
            SubmissionLedger.state(a.record, "sub-a1", "local")
            engine.blockStorage("a")
        }

        val blockedFull = full.publish()
        val blockedInc = inc.publish("a")
        assertOutcomesEquivalent("blocked", blockedFull, blockedInc)
        assertTrue(blockedInc.dispatchLog["a"]!!.isEmpty())
        assertTrue(SubmissionLedger.isLocal(inc.sessions["a"]!!.record.submissions.single()))

        val staleClearedFull = full.onPersistCommitted(earlierWriteSeq)
        val staleClearedInc = inc.onPersistCommitted(earlierWriteSeq)
        assertFalse(staleClearedFull)
        assertFalse(staleClearedInc)
        assertTrue(inc.sessions["a"]!!.dispatchStorageBlocked)

        val deltaB = listOf(ConversationItem("b-msg", "assistant", "streaming B"))
        full.sessions["b"]!!.rawView = full.sessions["b"]!!.rawView.copy(messages = deltaB)
        inc.sessions["b"]!!.rawView = inc.sessions["b"]!!.rawView.copy(messages = deltaB)
        val afterBFull = full.publish()
        val afterBInc = inc.publish("b")
        assertOutcomesEquivalent("still-blocked-during-b-delta", afterBFull, afterBInc)
        assertTrue(afterBInc.dispatchLog["a"]!!.isEmpty())

        val newerCommitSeq = full.nextWriteSeq()
        assertEquals(newerCommitSeq, inc.nextWriteSeq())
        assertTrue(full.onPersistCommitted(newerCommitSeq))
        assertTrue(inc.onPersistCommitted(newerCommitSeq))

        val recoveredFull = full.publish()
        val recoveredInc = inc.publish("b")
        assertOutcomesEquivalent("recovered", recoveredFull, recoveredInc)
        assertEquals(listOf("sub-a1"), recoveredInc.dispatchLog["a"])
        assertEquals("pending", inc.sessions["a"]!!.record.submissions.single().state)

        repeat(3) {
            val againFull = full.publish()
            val againInc = inc.publish("a")
            assertOutcomesEquivalent("repeat-$it", againFull, againInc)
            assertEquals(listOf("sub-a1"), againInc.dispatchLog["a"])
        }
    }

    @Test fun idleSessionWithoutSubmissionsReflectsDraftAndAppendDraftImmediatelyAndPreservesReferences() {
        val record = SessionRecord("idle-draft", "Idle", "noroot", "/work", cli = "Codex")
        val messages = listOf(ConversationItem("m1", "assistant", "existing reply"))
        val baseView = SessionView(
            summary = SessionSummary(record.id, record.title, record.environment, record.cwd, cli = record.cli),
            connected = true,
            messages = messages,
            uncertainSubmission = true,
            submissionRecovery = "stale",
        )

        record.draft = "first line"
        record.draftRevision++
        val projected1 = SubmissionLedger.project(record, baseView)
        assertEquals("first line", projected1.draft)
        assertFalse(projected1.sending)
        assertFalse(projected1.awaitingHandshake)
        assertFalse(projected1.uncertainSubmission)
        assertEquals("", projected1.submissionRecovery)
        assertTrue(projected1.queue.isEmpty())
        assertSame(messages, projected1.messages)

        val quote = "> quoted selection"
        record.draft = if (record.draft.isBlank()) quote else record.draft.trimEnd() + "\n\n" + quote
        record.draftRevision++
        val projected2 = SubmissionLedger.project(record, projected1)
        assertEquals("first line\n\n> quoted selection", projected2.draft)
        assertSame(messages, projected2.messages)

        val handshakeView = SubmissionLedger.project(record, baseView.copy(sending = true, activeTurnId = null))
        assertTrue(handshakeView.awaitingHandshake)
        assertFalse(handshakeView.sending)

        val nowRef = longArrayOf(1_700_000_000_000L)
        val full = PublishEngine(incremental = false) { nowRef[0] }
        val inc = PublishEngine(incremental = true) { nowRef[0] }
        for (engine in listOf(full, inc)) {
            engine.add(SessionRecord("d1", "Draft", "noroot", "/work", cli = "Codex"))
            engine.sessions["d1"]!!.rawView = engine.sessions["d1"]!!.rawView.copy(messages = messages)
            engine.publish()
            engine.sessions["d1"]!!.record.draft = "typed immediately"
            engine.sessions["d1"]!!.record.draftRevision++
        }
        val fullOut = full.publish()
        val incOut = inc.publish("d1")
        assertOutcomesEquivalent("idle-draft", fullOut, incOut)
        assertEquals("typed immediately", incOut.views["d1"]!!.draft)
        assertSame(messages, incOut.views["d1"]!!.messages)
    }

    @Test fun foregroundBackgroundSwitchAndViewedEpochPreventStaleExternalWakeAlert() {
        val tracker = ForegroundActivityTracker()
        val mainToken = Any()
        val terminalToken = Any()
        assertFalse(tracker.isForeground)
        assertTrue(tracker.start(mainToken))
        assertTrue(tracker.isForeground)
        assertTrue(tracker.start(terminalToken, pinnedSessionId = "s-main"))
        assertTrue(tracker.isPinned("s-main"))
        assertTrue(tracker.stop(mainToken))
        assertTrue(tracker.isForeground)
        assertFalse(tracker.stop(terminalToken))
        assertFalse(tracker.isForeground)
        assertFalse(tracker.isPinned("s-main"))

        val nowRef = longArrayOf(1_700_000_000_000L)
        val full = PublishEngine(incremental = false) { nowRef[0] }
        val inc = PublishEngine(incremental = true) { nowRef[0] }
        for (engine in listOf(full, inc)) {
            engine.add(SessionRecord("s-main", "Main", "noroot", "/work", threadId = "t-main", cli = "Codex"), activeTurnId = "turn-1")
            engine.add(SessionRecord("s-bg", "Bg", "noroot", "/work", threadId = "t-bg", cli = "Codex"))
            engine.select("s-main")
            engine.applyForeground(false)
            engine.publish()
        }

        val viewedBeforeWake = inc.sessions["s-main"]!!.foregroundViewedEpoch
        assertEquals(0, viewedBeforeWake)

        nowRef[0] += 1_000L
        for (engine in listOf(full, inc)) {
            engine.sessions["s-main"]!!.rawView = engine.sessions["s-main"]!!.rawView.copy(
                activeTurnId = null,
                messages = listOf(ConversationItem("a1", "assistant", "done in bg")),
            )
        }
        val bgCompleteFull = full.publish()
        val bgCompleteInc = inc.publish("s-main")
        assertOutcomesEquivalent("bg-complete", bgCompleteFull, bgCompleteInc)
        assertEquals(SessionNotificationKind.COMPLETED, bgCompleteInc.activeNotifications["s-main"])
        assertTrue(inc.sessions["s-main"]!!.record.unread)

        full.applyForeground(true)
        inc.applyForeground(true)
        val fgFull = full.publish()
        val fgInc = inc.publish()
        assertOutcomesEquivalent("enter-fg", fgFull, fgInc)
        assertFalse(inc.sessions["s-main"]!!.record.unread)
        assertNull(fgInc.activeNotifications["s-main"])
        val epochAfterEnter = fgInc.viewedEpochs["s-main"]!!
        assertTrue(epochAfterEnter > viewedBeforeWake)

        val bgDelta = listOf(ConversationItem("bg-1", "assistant", "bg delta"))
        full.sessions["s-bg"]!!.rawView = full.sessions["s-bg"]!!.rawView.copy(messages = bgDelta)
        inc.sessions["s-bg"]!!.rawView = inc.sessions["s-bg"]!!.rawView.copy(messages = bgDelta)
        val afterBgDeltaFull = full.publish()
        val afterBgDeltaInc = inc.publish("s-bg")
        assertOutcomesEquivalent("bg-delta-while-fg-viewing-main", afterBgDeltaFull, afterBgDeltaInc)
        assertEquals(epochAfterEnter + 1, afterBgDeltaInc.viewedEpochs["s-main"])

        full.setSubAgentParent("s-main")
        inc.setSubAgentParent("s-main")
        val subOpenFull = full.publish()
        val subOpenInc = inc.publish("s-main")
        assertOutcomesEquivalent("subagent-view-pauses-parent-fg-epoch", subOpenFull, subOpenInc)
        assertEquals(epochAfterEnter + 1, subOpenInc.viewedEpochs["s-main"])
    }

    @Test fun subAgentLifecycleAndRequestAcceptanceMatchIdleObservationIntent() {
        val parentThreadId = "parent-th"
        val subAgents = CodexSubAgents { parentThreadId }
        val record = SessionRecord("s-sub", "Sub", "noroot", "/work", threadId = parentThreadId, cli = "Codex")

        subAgents.item(
            obj(
                "type" to "collabAgentToolCall",
                "id" to "call-1",
                "senderThreadId" to parentThreadId,
                "prompt" to "audit module",
                "receiverThreadIds" to JSONArray(listOf("child-1")),
                "agentsStates" to obj("child-1" to obj("status" to "running", "message" to "scanning")),
            ),
            turnId = "turn-1",
        )
        assertTrue(
            subAgents.metadata(
                obj(
                    "id" to "child-1",
                    "parentThreadId" to parentThreadId,
                    "agentNickname" to "auditor",
                    "agentRole" to "reviewer",
                ),
            ),
        )
        assertTrue(subAgents.isVerified("child-1"))

        val parentApproval = PendingApproval("r-parent", "item/commandExecution/requestApproval", obj("threadId" to parentThreadId))
        val childApproval = PendingApproval("r-child", "item/commandExecution/requestApproval", obj("threadId" to "child-1"))
        val globalApproval = PendingApproval("r-global", "item/commandExecution/requestApproval", obj())
        val foreignApproval = PendingApproval("r-foreign", "item/commandExecution/requestApproval", obj("threadId" to "stranger"))

        assertTrue(acceptCodexRequest(parentThreadId, subAgents, parentApproval))
        assertTrue(acceptCodexRequest(parentThreadId, subAgents, childApproval))
        assertTrue(acceptCodexRequest(parentThreadId, subAgents, globalApproval))
        assertFalse(acceptCodexRequest(parentThreadId, subAgents, foreignApproval))

        val runningView = SessionView(
            summary = SessionSummary(record.id, record.title, record.environment, record.cwd, threadId = parentThreadId, cli = "Codex"),
            connected = true,
            subAgents = subAgents.values(),
        )
        assertTrue(SessionIdlePolicy.observationIntent(record, runningView, idleConfirmed = true))
        assertFalse(SessionIdlePolicy.canAutoRelease(record, runningView))

        subAgents.event(
            obj(
                "method" to "turn/completed",
                "params" to obj("threadId" to "child-1", "turn" to obj("status" to "completed")),
            ),
        )
        val settledView = runningView.copy(subAgents = subAgents.values())
        assertEquals("succeeded", settledView.subAgents.single().status)
        assertFalse(SessionIdlePolicy.observationIntent(record, settledView, idleConfirmed = true))
        assertTrue(SessionIdlePolicy.canAutoRelease(record, settledView))
    }

    @Test fun bridgedServiceUpdateImpactPropagatesAcrossSameTaskAndEnvironmentOnly() {
        assertEquals(NativeCliRuntimePolicy.task("Claude Code"), NativeCliRuntimePolicy.task("Kimi Code"))
        assertNotEquals(NativeCliRuntimePolicy.task("Claude Code"), NativeCliRuntimePolicy.task("Antigravity"))

        val nowRef = longArrayOf(1_700_000_000_000L)
        val full = PublishEngine(incremental = false, environment = "noroot") { nowRef[0] }
        val inc = PublishEngine(incremental = true, environment = "noroot") { nowRef[0] }
        for (engine in listOf(full, inc)) {
            engine.add(SessionRecord("claude-nr", "Claude NR", "noroot", "/work", cli = "Claude Code", threadId = "t1"))
            engine.add(SessionRecord("kimi-nr", "Kimi NR", "noroot", "/work", cli = "Kimi Code", threadId = "t2"))
            engine.add(SessionRecord("agy-nr", "Agy NR", "noroot", "/work", cli = "Antigravity", threadId = "t3"))
            engine.add(SessionRecord("claude-root", "Claude Root", "root", "/work", cli = "Claude Code", threadId = "t4"))
            engine.sessions["claude-nr"]!!.rawView = engine.sessions["claude-nr"]!!.rawView.copy(cliServiceUpdateRequired = true)
            engine.sessions["agy-nr"]!!.rawView = engine.sessions["agy-nr"]!!.rawView.copy(cliServiceUpdateRequired = true)
            engine.sessions["claude-root"]!!.rawView = engine.sessions["claude-root"]!!.rawView.copy(cliServiceUpdateRequired = true)
            engine.publish()
        }

        val prevAgyView = inc.sessions["agy-nr"]!!.projectedView
        val prevRootView = inc.sessions["claude-root"]!!.projectedView
        val idleImpact = inc.sessions["claude-nr"]!!.projectedView.cliServiceUpdateImpact
        val sharedTaskClis = CliCatalog.ids.filter {
            it in CliCatalog.bridged && NativeCliRuntimePolicy.task(it) == NativeCliRuntimePolicy.task("Claude Code")
        }
        assertTrue(idleImpact.endsWith(NativeCliStatePolicy.serviceUpdateImpact(sharedTaskClis, emptyList())))

        full.sessions["kimi-nr"]!!.rawView = full.sessions["kimi-nr"]!!.rawView.copy(activeTurnId = "turn-live")
        inc.sessions["kimi-nr"]!!.rawView = inc.sessions["kimi-nr"]!!.rawView.copy(activeTurnId = "turn-live")

        val startedFull = full.publish()
        val startedInc = inc.publish("kimi-nr")
        assertOutcomesEquivalent("kimi-started", startedFull, startedInc)
        val runningImpact = startedInc.views["claude-nr"]!!.cliServiceUpdateImpact
        assertNotEquals(idleImpact, runningImpact)
        assertTrue(runningImpact.endsWith(NativeCliStatePolicy.serviceUpdateImpact(sharedTaskClis, listOf("Kimi Code"))))
        assertSame(prevAgyView, startedInc.views["agy-nr"])
        assertSame(prevRootView, startedInc.views["claude-root"])

        full.sessions["kimi-nr"]!!.rawView = full.sessions["kimi-nr"]!!.rawView.copy(activeTurnId = null)
        inc.sessions["kimi-nr"]!!.rawView = inc.sessions["kimi-nr"]!!.rawView.copy(activeTurnId = null)

        val stoppedFull = full.publish()
        val stoppedInc = inc.publish("kimi-nr")
        assertOutcomesEquivalent("kimi-stopped", stoppedFull, stoppedInc)
        assertEquals(idleImpact, stoppedInc.views["claude-nr"]!!.cliServiceUpdateImpact)
    }

    @Test fun sessionRemovalAndReconnectResetClearTransientFlagsAndPruneEmptySessions() {
        val record = SessionRecord("empty-1", "Empty", "noroot", "/work", cli = "Codex")
        val connected = SessionView(
            summary = SessionSummary(record.id, record.title, record.environment, record.cwd, cli = record.cli),
            connected = true,
            loading = false,
            sending = true,
            stopping = true,
            configuring = true,
            queueBusy = true,
            canOpenTui = true,
            requests = listOf(UserRequest("req-1", "Approve", "cmd")),
        )
        assertFalse(EmptySessionPolicy.canDiscard(record, connected, historyReady = true))

        val reset = resetConnectionView(connected, loading = true, connection = "Reconnecting", error = null)
        assertFalse(reset.connected)
        assertTrue(reset.loading)
        assertFalse(reset.sending)
        assertFalse(reset.stopping)
        assertFalse(reset.configuring)
        assertFalse(reset.queueBusy)
        assertFalse(reset.canOpenTui)
        assertTrue(reset.requests.isEmpty())

        assertFalse(clearQueueBusyIfSameGeneration(connected, currentGeneration = 2, expectedGeneration = 2).queueBusy)
        assertTrue(clearQueueBusyIfSameGeneration(connected, currentGeneration = 3, expectedGeneration = 2).queueBusy)
        assertFalse(clearConfiguringIfSameGeneration(connected, currentGeneration = 2, expectedGeneration = 2).configuring)
        assertTrue(clearConfiguringIfSameGeneration(connected, currentGeneration = 3, expectedGeneration = 2).configuring)

        val settledEmpty = reset.copy(connected = true, loading = false)
        assertTrue(EmptySessionPolicy.canDiscard(record, settledEmpty, historyReady = true))

        val nowRef = longArrayOf(1_700_000_000_000L)
        val full = PublishEngine(incremental = false) { nowRef[0] }
        val inc = PublishEngine(incremental = true) { nowRef[0] }
        for (engine in listOf(full, inc)) {
            engine.add(SessionRecord("keep", "Keep", "noroot", "/work", cli = "Codex", lastActiveAt = 1_700_000_000_000L))
            engine.add(SessionRecord("drop", "Drop", "noroot", "/work", cli = "Codex", lastActiveAt = 1_700_000_001_000L))
            engine.publish()
        }
        full.remove("drop")
        inc.remove("drop")
        val afterRemoveFull = full.publish()
        val afterRemoveInc = inc.publish("drop")
        assertOutcomesEquivalent("after-remove", afterRemoveFull, afterRemoveInc)
        assertEquals(listOf("keep"), afterRemoveInc.summaries.map { it.id })
    }

    @Test fun dirtyIdsAddedDuringCurrentBatchAreRetainedForNextBatch() {
        val nowRef = longArrayOf(1_700_000_000_000L)
        val full = PublishEngine(incremental = false) { nowRef[0] }
        val inc = PublishEngine(incremental = true) { nowRef[0] }
        for (engine in listOf(full, inc)) {
            engine.add(SessionRecord("s1", "One", "noroot", "/work", cli = "Codex"))
            engine.add(SessionRecord("s2", "Two", "noroot", "/work", cli = "Codex"))
            engine.publish()
        }

        var reentrantTriggered = false
        inc.onSessionProjected = { projectedId ->
            if (projectedId == "s1" && !reentrantTriggered) {
                reentrantTriggered = true
                inc.sessions["s2"]!!.record.draft = "arrived-mid-batch"
                inc.sessions["s2"]!!.record.draftRevision++
                inc.markDirty("s2")
                inc.sessions["s1"]!!.record.draft = "second-edit-s1"
                inc.sessions["s1"]!!.record.draftRevision++
                inc.markDirty("s1")
            }
        }

        inc.sessions["s1"]!!.record.draft = "first-edit-s1"
        inc.sessions["s1"]!!.record.draftRevision++
        val firstBatch = inc.publish("s1")
        assertEquals("first-edit-s1", firstBatch.views["s1"]!!.draft)
        assertEquals("", firstBatch.views["s2"]!!.draft)
        assertEquals(setOf("s2", "s1"), inc.dirtyIds)

        full.sessions["s1"]!!.record.draft = "second-edit-s1"
        full.sessions["s1"]!!.record.draftRevision += 2
        full.sessions["s2"]!!.record.draft = "arrived-mid-batch"
        full.sessions["s2"]!!.record.draftRevision++

        val secondBatchInc = inc.publish("s1")
        val fullOut = full.publish()
        assertOutcomesEquivalent("after-second-batch", fullOut, secondBatchInc)
        assertEquals("second-edit-s1", secondBatchInc.views["s1"]!!.draft)
        assertEquals("arrived-mid-batch", secondBatchInc.views["s2"]!!.draft)
        assertTrue(inc.dirtyIds.isEmpty())
    }
}
