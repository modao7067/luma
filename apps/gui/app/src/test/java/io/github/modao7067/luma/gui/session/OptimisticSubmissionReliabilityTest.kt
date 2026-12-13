package io.github.modao7067.luma.gui.session

import io.github.modao7067.luma.gui.agent.NativeCliStatePolicy
import io.github.modao7067.luma.gui.agent.obj
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class OptimisticSubmissionReliabilityTest {
    private fun baseRecord(
        id: String = "s1",
        cli: String = "Codex",
        draft: String = "initial message",
    ) = SessionRecord(
        id = id,
        title = "Title",
        environment = "noroot",
        cwd = "/work",
        threadId = "thread-$id",
        cli = cli,
        draft = draft,
        images = mutableListOf(StoredImage("img-1", "file:///img-1", "/work/img-1.png", "img-1.png")),
        skills = mutableListOf(DraftSkill("skill-1", "Skill 1", "/work/skill-1")),
    )

    private fun baseView(r: SessionRecord, activeTurnId: String? = null, connected: Boolean = true) = SessionView(
        summary = SessionSummary(r.id, r.title, r.environment, r.cwd, threadId = r.threadId, cli = r.cli),
        connected = connected,
        activeTurnId = activeTurnId,
    )

    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("luma-optimistic-rel").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun slowDiskDelaysDispatchUntilDurableCommitCompletes() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "sessions.json")
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val committedCount = AtomicInteger(0)
            val store = SessionStore(target) { file, bytes ->
                writeEntered.countDown()
                assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                file.writeBytes(bytes)
                committedCount.incrementAndGet()
            }
            val record = baseRecord(draft = "slow disk payload")
            val sendDispatched = AtomicBoolean(false)
            val dispatchSawCommitted = AtomicBoolean(false)

            val job = launch(Dispatchers.Default) {
                SubmissionLedger.admit(
                    record = record,
                    id = "sub-slow-1",
                    persist = { store.saveDurable(listOf(record)) },
                    busy = false,
                    setSending = {},
                    isRejected = { false },
                    onResponse = { SubmissionLedger.accepted(record, id = "sub-slow-1") },
                ) {
                    sendDispatched.set(true)
                    dispatchSawCommitted.set(committedCount.get() >= 1)
                    Unit
                }
            }

            try {
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS))
                Thread.sleep(40)
                assertFalse("dispatch must never run before durable write finishes", sendDispatched.get())
                releaseWrite.countDown()
                job.join()
            } finally {
                releaseWrite.countDown()
            }

            assertTrue(sendDispatched.get())
            assertTrue(dispatchSawCommitted.get())
            assertEquals("accepted", SubmissionLedger.find(record, "sub-slow-1")?.state)
            val reloaded = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertEquals("sub-slow-1", reloaded.submissions.single().id)
            assertEquals("slow disk payload", reloaded.submissions.single().text)
        }
    }

    @Test fun diskWriteFailureNeverDispatchesNeverLosesDraftAndNeverLeavesGhostOnDisk() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "sessions.json")
            val failNext = AtomicBoolean(false)
            val store = SessionStore(target) { file, bytes ->
                if (failNext.get()) throw IOException("No space left on device")
                file.writeBytes(bytes)
            }
            val record = baseRecord(draft = "precious draft")
            record.receiptRecoveryRequired += "prior-fence"
            record.queueDismissals += StoredQueueDismissal("prior-dismiss", clientUserMessageId = "prior-sub", state = "waiting")
            store.saveDurable(listOf(record))

            failNext.set(true)
            val sendCalls = AtomicInteger(0)
            val caught = try {
                SubmissionLedger.admit(
                    record = record,
                    id = "sub-disk-fail",
                    persist = { store.saveDurable(listOf(record)) },
                    busy = false,
                    setSending = {},
                    isRejected = { false },
                ) {
                    sendCalls.incrementAndGet()
                    Unit
                }
                null
            } catch (failure: SubmissionPersistenceFailure) {
                failure
            }

            assertNotNull(caught)
            assertEquals(0, sendCalls.get())
            assertEquals("precious draft", record.draft)
            assertEquals(listOf("img-1"), record.images.map { it.id })
            assertEquals(listOf("skill-1"), record.skills.map { it.id })
            assertTrue(record.submissions.isEmpty())
            assertEquals(setOf("prior-fence"), record.receiptRecoveryRequired)
            assertEquals(listOf("prior-dismiss"), record.queueDismissals.map { it.id })

            val onDisk = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertTrue("failed write must never leave ghost submission on disk", onDisk.submissions.isEmpty())
            assertEquals("precious draft", onDisk.draft)
            assertEquals(setOf("prior-fence"), onDisk.receiptRecoveryRequired)
            assertEquals(listOf("prior-dismiss"), onDisk.queueDismissals.map { it.id })
        }
    }

    @Test fun sequentialSendsUnderSlowCoalescedDiskPreserveStrictFifoOrderWithoutInversion() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "sessions.json")
            val writeCalls = AtomicInteger(0)
            val store = SessionStore(target) { file, bytes ->
                val call = writeCalls.incrementAndGet()
                Thread.sleep(if (call % 2 == 1) 25L else 5L)
                file.writeBytes(bytes)
            }
            val record = baseRecord(draft = "")
            val sendGate = Mutex()
            val dispatched = CopyOnWriteArrayList<String>()
            val dispatchedTexts = CopyOnWriteArrayList<String>()

            val orderedIds = (0 until 10).map { "sub-$it" }
            val jobs = orderedIds.mapIndexed { idx, id ->
                val payload = "message-$idx"
                launch(Dispatchers.Default) {
                    sendGate.withLock {
                        record.draft = payload
                        record.draftRevision++
                        SubmissionLedger.begin(record, id, busy = idx > 0)
                        store.saveDurableAsync(listOf(record), Dispatchers.IO)
                        dispatched += id
                        dispatchedTexts += payload
                        SubmissionLedger.accepted(record, id = id)
                    }
                }
            }
            jobs.forEach { it.join() }

            assertEquals(orderedIds.size, dispatched.size)
            assertEquals(orderedIds.toSet(), dispatched.toSet())
            assertEquals(dispatched.map { "message-${it.removePrefix("sub-")}" }, dispatchedTexts)

            val strictRecord = baseRecord(draft = "")
            val strictDispatched = CopyOnWriteArrayList<String>()
            val strictMutex = Mutex()
            val firstQueued = CompletableDeferred<Unit>()
            val aEnteredWrite = CountDownLatch(1)
            val releaseAWrite = CountDownLatch(1)
            val strictFile = File(dir, "strict-fifo.json")
            val strictCalls = AtomicInteger(0)
            val strictStore = SessionStore(strictFile) { file, bytes ->
                if (strictCalls.incrementAndGet() == 1) {
                    aEnteredWrite.countDown()
                    assertTrue(releaseAWrite.await(5, TimeUnit.SECONDS))
                }
                file.writeBytes(bytes)
            }
            val aJob = launch(Dispatchers.Default) {
                strictMutex.withLock {
                    strictRecord.draft = "first-A"
                    strictRecord.draftRevision++
                    SubmissionLedger.begin(strictRecord, "A", busy = false)
                    firstQueued.complete(Unit)
                    strictStore.saveDurableAsync(listOf(strictRecord), Dispatchers.IO)
                    strictDispatched += "A"
                    SubmissionLedger.accepted(strictRecord, id = "A")
                }
            }
            try {
                firstQueued.await()
                assertTrue(aEnteredWrite.await(5, TimeUnit.SECONDS))
                val bJob = launch(Dispatchers.Default) {
                    strictMutex.withLock {
                        strictRecord.draft = "second-B"
                        strictRecord.draftRevision++
                        SubmissionLedger.begin(strictRecord, "B", busy = true)
                        strictStore.saveDurableAsync(listOf(strictRecord), Dispatchers.IO)
                        strictDispatched += "B"
                        SubmissionLedger.accepted(strictRecord, id = "B")
                    }
                }
                Thread.sleep(30)
                releaseAWrite.countDown()
                aJob.join()
                bJob.join()
            } finally {
                releaseAWrite.countDown()
            }

            assertEquals(listOf("A", "B"), strictDispatched)
            assertEquals(listOf("A", "B"), strictRecord.submissions.map { it.id })
            assertEquals(listOf("first-A", "second-B"), strictRecord.submissions.map { it.text })
            val persisted = decodeSessionIndex(JSONObject(strictFile.readText(Charsets.UTF_8))).single()
            assertEquals(listOf("A", "B"), persisted.submissions.map { it.id })
        }
    }

    @Test fun failureDoesNotOverwriteNewerDraftOrEraseConcurrentFencesAndDismissals() = runBlocking {
        val record = baseRecord(draft = "send-A")
        SubmissionLedger.begin(record, "sub-a")
        record.draft = "newer user draft"
        record.draftRevision++
        record.receiptRecoveryRequired += "fence-concurrent"
        record.queueDismissals += StoredQueueDismissal("dismiss-concurrent", clientUserMessageId = "other", state = "waiting")

        SubmissionLedger.rejected(record, "sub-a")
        assertEquals("newer user draft", record.draft)
        assertEquals(1L, record.draftRevision)
        assertEquals(setOf("fence-concurrent"), record.receiptRecoveryRequired)
        assertEquals(listOf("dismiss-concurrent"), record.queueDismissals.map { it.id })
        assertEquals("send-A", SubmissionLedger.find(record, "sub-a")?.text)
        assertFalse(SubmissionLedger.find(record, "sub-a")!!.restoredToComposer)

        val projected = SubmissionLedger.project(record, baseView(record))
        assertEquals("newer user draft", projected.draft)
        assertEquals(listOf("sub-a"), projected.messages.map { it.id })
        assertTrue(projected.messages.single().canRecover)

        SubmissionLedger.recover(record, "sub-a")
        assertEquals("newer user draft\nsend-A", record.draft)
        assertEquals(2L, record.draftRevision)
        assertEquals(setOf("fence-concurrent"), record.receiptRecoveryRequired)
        assertEquals(listOf("dismiss-concurrent"), record.queueDismissals.map { it.id })

        withTempDir { dir ->
            val target = File(dir, "blocked-no-clobber.json")
            val failDisk = AtomicBoolean(true)
            val store = SessionStore(target) { file, bytes ->
                if (failDisk.get()) throw IOException("disk unavailable")
                file.writeBytes(bytes)
            }
            val blockedRecord = baseRecord(draft = "send-blocked")
            SubmissionLedger.begin(blockedRecord, "sub-blocked", busy = true)
            val committedIds = HashSet<String>()
            val unsavedIds = LinkedHashSet<String>()
            unsavedIds += "sub-blocked"
            blockedRecord.draft = "typed while io blocked"
            blockedRecord.draftRevision++
            blockedRecord.receiptRecoveryRequired += "concurrent-fence"
            blockedRecord.queueDismissals += StoredQueueDismissal("concurrent-dismiss", state = "waiting")

            val failedPersist = try {
                store.saveDurableAsync(listOf(blockedRecord), Dispatchers.IO)
                false
            } catch (_: IOException) {
                true
            }
            assertTrue(failedPersist)
            assertFalse("unpersisted submission must not be dispatchable", "sub-blocked" in committedIds)
            assertEquals("typed while io blocked", blockedRecord.draft)
            assertEquals(1L, blockedRecord.draftRevision)
            assertEquals(setOf("concurrent-fence"), blockedRecord.receiptRecoveryRequired)
            assertEquals(listOf("concurrent-dismiss"), blockedRecord.queueDismissals.map { it.id })

            failDisk.set(false)
            store.saveDurableAsync(listOf(blockedRecord), Dispatchers.IO)
            committedIds += unsavedIds
            unsavedIds.clear()

            assertTrue("sub-blocked" in committedIds)
            val disk = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertEquals("typed while io blocked", disk.draft)
            assertEquals(setOf("concurrent-fence"), disk.receiptRecoveryRequired)
            assertEquals(listOf("concurrent-dismiss"), disk.queueDismissals.map { it.id })
            assertEquals(listOf("sub-blocked"), disk.submissions.map { it.id })
        }
    }

    @Test fun coalescedBatchFailurePropagatesToAllWaitersAndLeavesNoGhostOnDisk() {
        withTempDir { dir ->
            val target = File(dir, "coalesced.json")
            val calls = AtomicInteger(0)
            val failSubsequent = AtomicBoolean(true)
            val firstEntered = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val store = SessionStore(target) { file, bytes ->
                val n = calls.incrementAndGet()
                if (n == 1) {
                    firstEntered.countDown()
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    file.writeBytes(bytes)
                } else if (failSubsequent.get()) {
                    throw IOException("batch disk full")
                } else {
                    file.writeBytes(bytes)
                }
            }
            val cleanRecord = baseRecord(draft = "clean-baseline")
            val leadThread = Thread { store.saveDurable(listOf(cleanRecord)) }
            val errA = AtomicReference<Throwable?>()
            val errB = AtomicReference<Throwable?>()

            val recWithA = cleanRecord.snapshot().also { SubmissionLedger.begin(it, "ghost-a") }
            val recWithAB = recWithA.snapshot().also { it.draft = "second"; SubmissionLedger.begin(it, "ghost-b") }
            val waiterA = Thread {
                try { store.saveDurable(listOf(recWithA)) } catch (t: Throwable) { errA.set(t) }
            }
            val waiterB = Thread {
                try { store.saveDurable(listOf(recWithAB)) } catch (t: Throwable) { errB.set(t) }
            }
            try {
                leadThread.start()
                assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
                waiterA.start()
                waiterB.start()
                Thread.sleep(50)
                releaseFirst.countDown()
                leadThread.join(5_000)
                waiterA.join(5_000)
                waiterB.join(5_000)
            } finally {
                releaseFirst.countDown()
            }

            assertTrue(errA.get() is IOException)
            assertTrue(errB.get() is IOException)
            val onDiskAfterFailure = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertTrue(onDiskAfterFailure.submissions.isEmpty())
            assertEquals("clean-baseline", onDiskAfterFailure.draft)

            failSubsequent.set(false)
            store.saveDurable(listOf(cleanRecord))
            val onDiskAfterFollowup = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertTrue(onDiskAfterFollowup.submissions.isEmpty())
        }
    }

    @Test fun queueEditCancelDismissAndTakebackUnderDiskFailurePreservePayloadsAndFences() {
        val local = baseRecord(cli = "Grok Build", draft = "queued body")
        SubmissionLedger.begin(local, "q-local", busy = true)
        SubmissionLedger.state(local, "q-local", "local")
        local.receiptRecoveryRequired += "existing-fence"

        assertThrows(SubmissionPersistenceFailure::class.java) {
            SubmissionLedger.changeLocal(local, "q-local", text = "edited body") { throw IOException("disk fail") }
        }
        assertEquals("queued body", SubmissionLedger.find(local, "q-local")?.text)
        assertTrue(SubmissionLedger.isLocal(SubmissionLedger.find(local, "q-local")!!))
        assertEquals(setOf("existing-fence"), local.receiptRecoveryRequired)

        SubmissionLedger.changeLocal(local, "q-local", text = "edited body") {}
        assertEquals("edited body", SubmissionLedger.find(local, "q-local")?.text)

        assertThrows(SubmissionPersistenceFailure::class.java) {
            SubmissionLedger.changeLocal(local, "q-local", cancel = true) { throw IOException("disk fail") }
        }
        assertTrue(SubmissionLedger.isLocal(SubmissionLedger.find(local, "q-local")!!))

        SubmissionLedger.changeLocal(local, "q-local", cancel = true) {}
        assertFalse(SubmissionLedger.isLocal(SubmissionLedger.find(local, "q-local")!!))
        assertEquals("cancelled", SubmissionLedger.find(local, "q-local")?.state)

        val tb = baseRecord(cli = "Antigravity", draft = "host queued")
        SubmissionLedger.begin(tb, "q-host", busy = true)
        SubmissionLedger.state(tb, "q-host", "queued")
        assertThrows(SubmissionPersistenceFailure::class.java) {
            HostQueueTakeback.begin(tb, "q-host", "op-1") { throw IOException("disk fail") }
        }
        assertNull(SubmissionLedger.find(tb, "q-host")?.takebackId)
        HostQueueTakeback.begin(tb, "q-host", "op-1") {}
        val proof = obj(
            "deliveries" to obj("q-host" to obj("state" to "cancelled")),
            "receipts" to JSONObject(),
            "takebacks" to obj(
                "q-host" to obj(
                    "operationId" to "op-1",
                    "payload" to HostQueueTakeback.payload(SubmissionLedger.find(tb, "q-host")!!),
                ),
            ),
        )
        assertNull(HostQueueTakeback.reconcile(tb, proof))
        assertTrue(HostQueueTakeback.ready(SubmissionLedger.find(tb, "q-host")!!))

        tb.draft = "active composer text"
        tb.draftRevision++
        assertThrows(IllegalStateException::class.java) {
            SubmissionLedger.restoreLocalToComposer(tb, "q-host") {}
        }
        assertEquals("active composer text", tb.draft)
        assertTrue(HostQueueTakeback.ready(SubmissionLedger.find(tb, "q-host")!!))

        val card = SubmissionLedger.project(tb, baseView(tb)).queue.single()
        assertThrows(SubmissionPersistenceFailure::class.java) {
            SubmissionLedger.dismiss(tb, card) { throw IOException("disk fail") }
        }
        assertFalse(SubmissionLedger.find(tb, "q-host")!!.dismissed)
        assertTrue(tb.queueDismissals.isEmpty())
    }

    @Test fun disconnectOrTurnEndDuringPersistenceWaitDegradesSafelyWithoutClobberingDraft() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "disconnect-mid-persist.json")
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val store = SessionStore(target) { file, bytes ->
                writeEntered.countDown()
                assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                file.writeBytes(bytes)
            }

            val record = baseRecord(draft = "send before disconnect")
            val connected = AtomicBoolean(true)
            val activeTurnId = AtomicReference<String?>("turn-active")
            val generation = AtomicInteger(1)
            val rpcCalls = AtomicInteger(0)
            val usedSteer = AtomicBoolean(false)

            val job = launch(Dispatchers.Default) {
                val startGen = generation.get()
                SubmissionLedger.begin(record, "sub-dc", busy = activeTurnId.get() != null)
                withContext(NonCancellable) {
                    store.saveDurableAsync(listOf(record), Dispatchers.IO)
                }
                if (generation.get() != startGen || !connected.get()) {
                    SubmissionLedger.state(record, "sub-dc", "local")
                    withContext(NonCancellable) {
                        store.saveDurableAsync(listOf(record), Dispatchers.IO)
                    }
                } else {
                    usedSteer.set(activeTurnId.get() != null)
                    rpcCalls.incrementAndGet()
                }
            }

            try {
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS))
                connected.set(false)
                generation.incrementAndGet()
                record.draft = "typed after disconnect"
                record.draftRevision++
                releaseWrite.countDown()
                job.join()
            } finally {
                releaseWrite.countDown()
            }

            assertEquals(0, rpcCalls.get())
            assertEquals("local", SubmissionLedger.find(record, "sub-dc")?.state)
            assertTrue(SubmissionLedger.isLocal(SubmissionLedger.find(record, "sub-dc")!!))
            assertEquals("typed after disconnect", record.draft)
            val persisted = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertEquals("local", persisted.submissions.single().state)

            val target2 = File(dir, "turn-end-mid-persist.json")
            val entered2 = CountDownLatch(1)
            val release2 = CountDownLatch(1)
            val store2 = SessionStore(target2) { file, bytes ->
                entered2.countDown()
                assertTrue(release2.await(5, TimeUnit.SECONDS))
                file.writeBytes(bytes)
            }
            val record2 = baseRecord(id = "s2", draft = "send while turn ending")
            val turn2 = AtomicReference<String?>("turn-old")
            val dispatchedAsSteer = AtomicBoolean(true)
            val job2 = launch(Dispatchers.Default) {
                SubmissionLedger.begin(record2, "sub-turn-end", busy = turn2.get() != null)
                store2.saveDurableAsync(listOf(record2), Dispatchers.IO)
                dispatchedAsSteer.set(turn2.get() != null)
                SubmissionLedger.accepted(record2, id = "sub-turn-end")
            }
            try {
                assertTrue(entered2.await(5, TimeUnit.SECONDS))
                turn2.set(null)
                release2.countDown()
                job2.join()
            } finally {
                release2.countDown()
            }
            assertFalse("must recompute steer from live turn after persistence completes", dispatchedAsSteer.get())
            assertEquals("accepted", SubmissionLedger.find(record2, "sub-turn-end")?.state)
        }
    }

    @Test fun cancellationDuringInFlightSendTransitionsToUnknownAndLateAckOrRestartNeverDuplicates() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "restart-recovery.json")
            val store = SessionStore(target) { file, bytes -> file.writeBytes(bytes) }

            val cancelRecord = baseRecord(id = "s-cancel", draft = "cancel mid-flight")
            var caughtCancel = false
            try {
                SubmissionLedger.admit<Unit>(
                    record = cancelRecord,
                    id = "sub-cancel",
                    persist = { store.saveDurable(listOf(cancelRecord)) },
                    busy = false,
                    setSending = {},
                    isRejected = { false },
                ) {
                    throw CancellationException("caller cancelled")
                }
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue("CancellationException must propagate rather than be wrapped", caughtCancel)
            assertEquals("unknown", SubmissionLedger.find(cancelRecord, "sub-cancel")?.state)
            assertFalse(SubmissionLedger.isLocal(SubmissionLedger.find(cancelRecord, "sub-cancel")!!))

            val ackRecord = baseRecord(id = "s-ack", draft = "already confirmed")
            SubmissionLedger.begin(ackRecord, "sub-ack")
            SubmissionLedger.accepted(ackRecord, id = "sub-ack")
            ackRecord.draft = "next draft"
            ackRecord.draftRevision++
            SubmissionLedger.state(ackRecord, "sub-ack", "queued")
            SubmissionLedger.state(ackRecord, "sub-ack", "unknown")
            SubmissionLedger.state(ackRecord, "sub-ack", "local")
            SubmissionLedger.rejected(ackRecord, "sub-ack")
            assertEquals("accepted", SubmissionLedger.find(ackRecord, "sub-ack")?.state)
            assertEquals("next draft", ackRecord.draft)
            assertFalse(SubmissionLedger.isLocal(SubmissionLedger.find(ackRecord, "sub-ack")!!))

            val restartRecord = baseRecord(id = "s-restart", cli = "Codex", draft = "pending-1")
            SubmissionLedger.begin(restartRecord, "sub-pending")
            restartRecord.draft = "local-2"; restartRecord.draftRevision++
            SubmissionLedger.begin(restartRecord, "sub-local", busy = true)
            SubmissionLedger.state(restartRecord, "sub-local", "local")
            restartRecord.draft = "accepted-3"; restartRecord.draftRevision++
            SubmissionLedger.begin(restartRecord, "sub-accepted")
            SubmissionLedger.accepted(restartRecord, id = "sub-accepted")
            restartRecord.draft = "fenced-4"; restartRecord.draftRevision++
            SubmissionLedger.begin(restartRecord, "sub-fenced")
            SubmissionLedger.state(restartRecord, "sub-fenced", "unknown")
            restartRecord.receiptRecoveryRequired += "sub-fenced"
            restartRecord.draft = "dismissed-5"; restartRecord.draftRevision++
            SubmissionLedger.begin(restartRecord, "sub-dismissed", busy = true)
            val dismissedCard = SubmissionLedger.project(restartRecord, baseView(restartRecord)).queue.last()
            SubmissionLedger.dismiss(restartRecord, dismissedCard) {}
            restartRecord.draft = "unsent composer"
            restartRecord.draftRevision++

            store.saveDurable(listOf(restartRecord))
            val reloaded = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()

            assertEquals("unknown", SubmissionLedger.find(reloaded, "sub-pending")?.state)
            assertEquals("local", SubmissionLedger.find(reloaded, "sub-local")?.state)
            assertEquals("accepted", SubmissionLedger.find(reloaded, "sub-accepted")?.state)
            assertEquals("unknown", SubmissionLedger.find(reloaded, "sub-fenced")?.state)
            assertTrue(SubmissionLedger.find(reloaded, "sub-dismissed")!!.dismissed)
            assertTrue("sub-fenced" in reloaded.receiptRecoveryRequired)
            assertEquals("unsent composer", reloaded.draft)

            assertEquals(listOf("sub-local"), reloaded.submissions.filter(SubmissionLedger::isLocal).map { it.id })
            assertFalse(NativeCliStatePolicy.recoverableAbsence(reloaded, "sub-fenced"))

            val projectedIdle = SubmissionLedger.project(reloaded, baseView(reloaded, activeTurnId = null))
            assertFalse(projectedIdle.awaitingHandshake)
            assertTrue(projectedIdle.messages.first { it.id == "sub-pending" }.canRecover)
            assertTrue(projectedIdle.messages.none { it.id == "sub-dismissed" })
            assertEquals(listOf("sub-local"), projectedIdle.queue.mapNotNull { it.clientUserMessageId })

            val codexReconciled = reconcileCodexIdleSubmissions(
                record = reloaded,
                historyResumable = true,
                items = emptyMap(),
                nativeToClientId = emptyMap(),
                queueRaw = emptyList(),
                admitting = emptySet(),
            )
            assertTrue(codexReconciled)
            assertEquals("rejected", SubmissionLedger.find(reloaded, "sub-pending")?.state)
            assertEquals("unknown", SubmissionLedger.find(reloaded, "sub-fenced")?.state)
            assertEquals("accepted", SubmissionLedger.find(reloaded, "sub-accepted")?.state)
            assertEquals("unsent composer", reloaded.draft)

            val ocRecord = baseRecord(id = "s-oc", cli = "OpenCode", draft = "oc-fenced")
            SubmissionLedger.begin(ocRecord, "msg_fenced")
            SubmissionLedger.state(ocRecord, "msg_fenced", "unknown")
            ocRecord.receiptRecoveryRequired += "msg_fenced"
            val ocReloaded = decodeSessionIndex(JSONObject(encodeSessionIndex(listOf(ocRecord)).toString())).single()
            assertTrue(reconcileOpenCodeIdleSubmissions(ocReloaded, emptySet(), emptySet(), emptySet()).isEmpty())
            assertEquals("unknown", SubmissionLedger.find(ocReloaded, "msg_fenced")?.state)
        }
    }

    @Test fun admitAsyncShowsSameFrameOptimisticUiGatesUnpersistedAndDispatchesAfterDurableCommit() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "admit-async-gate.json")
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val committed = AtomicInteger(0)
            val store = SessionStore(target) { file, bytes ->
                writeEntered.countDown()
                assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                file.writeBytes(bytes)
                committed.incrementAndGet()
            }
            val record = baseRecord(draft = "optimistic instant")
            val mutex = Mutex()
            val optimisticSeen = CompletableDeferred<SessionView>()
            val dispatchCalls = AtomicInteger(0)
            val dispatchSawDurable = AtomicBoolean(false)

            val job = launch(Dispatchers.Default) {
                SubmissionLedger.admitAsync(
                    record = record,
                    id = "opt-1",
                    mutex = mutex,
                    persistAsync = { store.saveDurableAsync(listOf(record), Dispatchers.IO) },
                    initialBusy = false,
                    onOptimisticUpdated = {
                        optimisticSeen.complete(SubmissionLedger.project(record, baseView(record)))
                    },
                    setSending = {},
                    isRejected = { false },
                    releaseMutexBeforeReply = true,
                    onResponse = { SubmissionLedger.accepted(record, id = "opt-1") },
                ) {
                    OptimisticSubmissionPlan(
                        dispatchNow = true,
                        busy = false,
                        send = {
                            dispatchCalls.incrementAndGet()
                            dispatchSawDurable.set(committed.get() >= 1 && SubmissionLedger.find(record, "opt-1")?.durablePersisted == true)
                            Unit
                        },
                    )
                }
            }

            try {
                val optimisticView = optimisticSeen.await()
                assertEquals("", optimisticView.draft)
                assertEquals(listOf("opt-1"), optimisticView.messages.map { it.id })
                assertEquals("pending", optimisticView.messages.single().delivery)
                assertTrue(optimisticView.awaitingHandshake)

                assertTrue(writeEntered.await(5, TimeUnit.SECONDS))
                val staged = SubmissionLedger.find(record, "opt-1")!!
                assertFalse("unpersisted submission must be gated", staged.durablePersisted)
                assertFalse("unpersisted submission must not satisfy isLocal", SubmissionLedger.isLocal(staged))
                assertFalse("unpersisted submission must not satisfy canRecoverStored", SubmissionLedger.canRecoverStored(staged))
                assertFalse(reconcileCodexIdleSubmissions(record, true, emptyMap(), emptyMap(), emptyList(), emptySet()))
                assertTrue(reconcileOpenCodeIdleSubmissions(record, emptySet(), emptySet(), emptySet()).isEmpty())
                Thread.sleep(30)
                assertEquals(0, dispatchCalls.get())

                releaseWrite.countDown()
                job.join()
            } finally {
                releaseWrite.countDown()
            }

            assertEquals(1, dispatchCalls.get())
            assertTrue(dispatchSawDurable.get())
            assertTrue(SubmissionLedger.find(record, "opt-1")!!.durablePersisted)
            assertEquals("accepted", SubmissionLedger.find(record, "opt-1")?.state)
        }
    }

    @Test fun admitAsyncPreservesStrictFifoAcrossConcurrentSendsAndTransientFailureRecovery() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "admit-async-fifo.json")
            val writeCalls = AtomicInteger(0)
            val firstWriteEntered = CountDownLatch(1)
            val releaseFirstWrite = CountDownLatch(1)
            val store = SessionStore(target) { file, bytes ->
                if (writeCalls.incrementAndGet() == 1) {
                    firstWriteEntered.countDown()
                    assertTrue(releaseFirstWrite.await(5, TimeUnit.SECONDS))
                }
                file.writeBytes(bytes)
            }
            val record = baseRecord(draft = "payload-A")
            val mutex = Mutex()
            val wireOrder = CopyOnWriteArrayList<String>()
            val holdFirstReply = CompletableDeferred<Unit>()
            val aDispatched = CompletableDeferred<Unit>()

            val aJob = launch(Dispatchers.Default) {
                SubmissionLedger.admitAsync(
                    record = record,
                    id = "fifo-A",
                    mutex = mutex,
                    persistAsync = { store.saveDurableAsync(listOf(record), Dispatchers.IO) },
                    initialBusy = true,
                    setSending = {},
                    isRejected = { false },
                    releaseMutexBeforeReply = true,
                    onResponse = { SubmissionLedger.accepted(record, id = "fifo-A") },
                ) {
                    OptimisticSubmissionPlan(
                        dispatchNow = true,
                        busy = true,
                        send = {
                            wireOrder += "fifo-A"
                            aDispatched.complete(Unit)
                            holdFirstReply.await()
                        },
                    )
                }
            }

            try {
                assertTrue(firstWriteEntered.await(5, TimeUnit.SECONDS))
                record.draft = "payload-B"
                record.draftRevision++
                val bJob = launch(Dispatchers.Default) {
                    SubmissionLedger.admitAsync(
                        record = record,
                        id = "fifo-B",
                        mutex = mutex,
                        persistAsync = { store.saveDurableAsync(listOf(record), Dispatchers.IO) },
                        initialBusy = true,
                        setSending = {},
                        isRejected = { false },
                        releaseMutexBeforeReply = true,
                        onResponse = { SubmissionLedger.accepted(record, id = "fifo-B") },
                    ) {
                        OptimisticSubmissionPlan(
                            dispatchNow = true,
                            busy = true,
                            send = {
                                wireOrder += "fifo-B"
                                Unit
                            },
                        )
                    }
                }
                Thread.sleep(25)
                assertTrue("neither A nor B may dispatch before A commits", wireOrder.isEmpty())
                releaseFirstWrite.countDown()
                aDispatched.await()
                bJob.join()
                assertEquals(listOf("fifo-A", "fifo-B"), wireOrder)
                holdFirstReply.complete(Unit)
                aJob.join()
            } finally {
                releaseFirstWrite.countDown()
                holdFirstReply.complete(Unit)
            }

            assertEquals(listOf("fifo-A", "fifo-B"), record.submissions.map { it.id })
            assertEquals(listOf("accepted", "accepted"), record.submissions.map { it.state })
        }
    }

    @Test fun admitAsyncPersistenceFailureDoesNotClobberNewerDraftFencesOrDismissalsAndSupportsRecovery() = runBlocking {
        withTempDir { dir ->
            val blocker = File(dir, "file-not-dir").apply { writeText("not-a-dir") }
            val unwritable = File(blocker, "sessions.json")
            val failStore = SessionStore(unwritable)
            val record = baseRecord(draft = "blocked-payload")
            record.receiptRecoveryRequired += "fence-1"
            record.queueDismissals += StoredQueueDismissal("dismiss-1", state = "waiting")
            val mutex = Mutex()
            val sendCalls = AtomicInteger(0)
            val seqCounter = AtomicInteger(10)

            val failure = try {
                SubmissionLedger.admitAsync(
                    record = record,
                    id = "unsaved-1",
                    mutex = mutex,
                    persistAsync = { failStore.saveDurableAsync(listOf(record), Dispatchers.IO) },
                    initialBusy = false,
                    onOptimisticUpdated = {
                        record.draft = "newer-draft-while-saving"
                        record.draftRevision++
                        record.receiptRecoveryRequired += "fence-2"
                        record.queueDismissals += StoredQueueDismissal("dismiss-2", state = "waiting")
                    },
                    onPersistenceFailed = { seqCounter.incrementAndGet().toLong() },
                    setSending = {},
                    isRejected = { false },
                ) {
                    OptimisticSubmissionPlan(
                        dispatchNow = true,
                        busy = false,
                        send = { sendCalls.incrementAndGet() },
                    )
                }
                null
            } catch (err: SubmissionPersistenceFailure) {
                err
            }

            assertNotNull(failure)
            assertEquals(0, sendCalls.get())
            assertEquals("newer-draft-while-saving", record.draft)
            assertEquals(1L, record.draftRevision)
            assertEquals(setOf("fence-1", "fence-2"), record.receiptRecoveryRequired)
            assertEquals(listOf("dismiss-1", "dismiss-2"), record.queueDismissals.map { it.id })
            val sub = SubmissionLedger.find(record, "unsaved-1")!!
            assertEquals("local", sub.state)
            assertFalse(sub.durablePersisted)
            assertTrue(SubmissionLedger.isUnsavedBlocked(sub))
            assertFalse(SubmissionLedger.isLocal(sub))
            assertTrue(sub.unsavedBlockedSeq > 0L)

            val projected = SubmissionLedger.project(record, baseView(record))
            assertEquals(1, projected.queue.size)
            assertTrue(projected.queue.single().canEdit)
            assertTrue(projected.queue.single().canRemove)

            assertThrows(IllegalStateException::class.java) {
                SubmissionLedger.restoreUnsavedToComposer(record, "unsaved-1") { failStore.saveDurable(listOf(record)) }
            }
            assertEquals("newer-draft-while-saving", record.draft)

            record.draft = ""
            assertThrows(SubmissionPersistenceFailure::class.java) {
                SubmissionLedger.restoreUnsavedToComposer(record, "unsaved-1") { failStore.saveDurable(listOf(record)) }
            }
            assertEquals("", record.draft)
            assertTrue(record.images.isEmpty())
            assertTrue(record.skills.isEmpty())
            val stillBlocked = SubmissionLedger.find(record, "unsaved-1")!!
            assertTrue(SubmissionLedger.isUnsavedBlocked(stillBlocked))

            val writableStore = SessionStore(File(dir, "writable-restore.json")) { f, bytes -> f.writeBytes(bytes) }
            SubmissionLedger.restoreUnsavedToComposer(record, "unsaved-1") { writableStore.saveDurable(listOf(record)) }
            assertEquals("blocked-payload", record.draft)
            assertEquals(listOf("img-1"), record.images.map { it.id })
            assertEquals(listOf("skill-1"), record.skills.map { it.id })
            assertTrue(record.submissions.isEmpty())
            assertEquals(setOf("fence-1", "fence-2"), record.receiptRecoveryRequired)
            assertEquals(listOf("dismiss-1", "dismiss-2"), record.queueDismissals.map { it.id })
            val persisted = decodeSessionIndex(JSONObject(File(dir, "writable-restore.json").readText(Charsets.UTF_8))).single()
            assertEquals("blocked-payload", persisted.draft)
            assertEquals(listOf("img-1"), persisted.images.map { it.id })
            assertTrue(persisted.submissions.isEmpty())
        }
    }

    @Test fun admitAsyncRereadsLiveStateAfterPersistAndDegradesToLocalOnDisconnectOrCancelBeforeSend() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "admit-async-live-reread.json")
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val calls = AtomicInteger(0)
            val store = SessionStore(target) { file, bytes ->
                if (calls.incrementAndGet() == 1) {
                    writeEntered.countDown()
                    assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                }
                file.writeBytes(bytes)
            }
            val record = baseRecord(draft = "send-then-disconnect")
            val connected = AtomicBoolean(true)
            val dispatchCalls = AtomicInteger(0)
            val queuedLocalNotified = AtomicBoolean(false)
            val mutex = Mutex()

            val job = launch(Dispatchers.Default) {
                SubmissionLedger.admitAsync(
                    record = record,
                    id = "reread-dc",
                    mutex = mutex,
                    persistAsync = { store.saveDurableAsync(listOf(record), Dispatchers.IO) },
                    initialBusy = false,
                    onQueuedLocal = { queuedLocalNotified.set(true) },
                    setSending = {},
                    isRejected = { false },
                ) {
                    if (!connected.get()) {
                        OptimisticSubmissionPlan(dispatchNow = false, busy = true)
                    } else {
                        OptimisticSubmissionPlan(dispatchNow = true, busy = false, send = { dispatchCalls.incrementAndGet() })
                    }
                }
            }

            try {
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS))
                connected.set(false)
                record.draft = "draft-after-dc"
                record.draftRevision++
                releaseWrite.countDown()
                job.join()
            } finally {
                releaseWrite.countDown()
            }

            assertEquals(0, dispatchCalls.get())
            assertTrue(queuedLocalNotified.get())
            assertEquals("draft-after-dc", record.draft)
            val sub = SubmissionLedger.find(record, "reread-dc")!!
            assertEquals("local", sub.state)
            assertTrue(sub.durablePersisted)
            assertTrue(SubmissionLedger.isLocal(sub))
            val reloaded = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertEquals("local", reloaded.submissions.single().state)
        }
    }

    @Test fun admitAsyncCancellationDuringPersistNeverSwallowsAndDemotesToDurableLocal() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "admit-async-cancel.json")
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val calls = AtomicInteger(0)
            val store = SessionStore(target) { file, bytes ->
                if (calls.incrementAndGet() == 1) {
                    writeEntered.countDown()
                    assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                }
                file.writeBytes(bytes)
            }
            val record = baseRecord(draft = "cancel-during-persist")
            val dispatchCalls = AtomicInteger(0)
            val caughtCancel = AtomicBoolean(false)
            val mutex = Mutex()

            val job = launch(Dispatchers.Default) {
                try {
                    SubmissionLedger.admitAsync(
                        record = record,
                        id = "cancel-p",
                        mutex = mutex,
                        persistAsync = { store.saveDurableAsync(listOf(record), Dispatchers.IO) },
                        initialBusy = false,
                        setSending = {},
                        isRejected = { false },
                    ) {
                        OptimisticSubmissionPlan(dispatchNow = true, busy = false, send = { dispatchCalls.incrementAndGet() })
                    }
                } catch (_: CancellationException) {
                    caughtCancel.set(true)
                }
            }

            try {
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS))
                job.cancel()
                releaseWrite.countDown()
                job.join()
            } finally {
                releaseWrite.countDown()
            }

            assertTrue(caughtCancel.get())
            assertEquals(0, dispatchCalls.get())
            val sub = SubmissionLedger.find(record, "cancel-p")!!
            assertEquals("local", sub.state)
            assertTrue(sub.durablePersisted)
            assertTrue(SubmissionLedger.isLocal(sub))
            val reloaded = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertEquals("local", reloaded.submissions.single().state)
        }
    }

    @Test fun saveDurableAsyncPreservesMonotonicOrderAgainstConcurrentSaveAndCallbacks() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "monotonic-store.json")
            val firstWriteStarted = CountDownLatch(1)
            val releaseFirstWrite = CountDownLatch(1)
            val writeCount = AtomicInteger(0)
            val store = SessionStore(target) { file, bytes ->
                if (writeCount.incrementAndGet() == 1) {
                    firstWriteStarted.countDown()
                    assertTrue(releaseFirstWrite.await(5, TimeUnit.SECONDS))
                }
                file.writeBytes(bytes)
            }
            val r0 = baseRecord(id = "s-mono", draft = "v0")
            store.save(listOf(r0))
            assertTrue(firstWriteStarted.await(5, TimeUnit.SECONDS))

            val r1 = baseRecord(id = "s-mono", draft = "v1")
            val r2 = baseRecord(id = "s-mono", draft = "v2")
            r2.submissions += StoredSubmission("sub-new", "must-survive", state = "local")
            val committedLatch = CountDownLatch(1)
            val committedDiskHasSub = AtomicBoolean(false)

            val asyncJob = launch(Dispatchers.Unconfined) {
                store.saveDurableAsync(listOf(r1), Dispatchers.IO)
            }
            store.save(listOf(r2)) {
                val decoded = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
                committedDiskHasSub.set(decoded.submissions.any { it.id == "sub-new" })
                committedLatch.countDown()
            }
            releaseFirstWrite.countDown()
            asyncJob.join()
            store.flush()

            assertTrue(committedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(committedDiskHasSub.get())
            val finalRecord = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertEquals("v2", finalRecord.draft)
            assertEquals(listOf("sub-new"), finalRecord.submissions.map { it.id })
        }
    }

    @Test fun admitAsyncRechecksTerminalAndDismissedStateAfterPersistSuspension() = runBlocking {
        val recordAccepted = baseRecord(draft = "accepted-during-persist")
        val persistEntered = CompletableDeferred<Unit>()
        val releasePersist = CompletableDeferred<Unit>()
        val sendCalls = AtomicInteger(0)
        val mutex = Mutex()

        val job1 = launch(Dispatchers.Default) {
            SubmissionLedger.admitAsync(
                record = recordAccepted,
                id = "sub-late-ack",
                mutex = mutex,
                persistAsync = {
                    persistEntered.complete(Unit)
                    releasePersist.await()
                },
                initialBusy = false,
                setSending = {},
                isRejected = { false },
            ) {
                OptimisticSubmissionPlan(dispatchNow = true, busy = false, send = { sendCalls.incrementAndGet() })
            }
        }
        persistEntered.await()
        SubmissionLedger.accepted(recordAccepted, id = "sub-late-ack")
        releasePersist.complete(Unit)
        job1.join()
        assertEquals(0, sendCalls.get())
        assertFalse(mutex.isLocked)

        val recordDismissed = baseRecord(draft = "dismissed-during-persist")
        val persistEntered2 = CompletableDeferred<Unit>()
        val releasePersist2 = CompletableDeferred<Unit>()
        val sendCalls2 = AtomicInteger(0)
        val job2 = launch(Dispatchers.Default) {
            SubmissionLedger.admitAsync(
                record = recordDismissed,
                id = "sub-late-dismiss",
                mutex = mutex,
                persistAsync = {
                    persistEntered2.complete(Unit)
                    releasePersist2.await()
                },
                initialBusy = false,
                setSending = {},
                isRejected = { false },
            ) {
                OptimisticSubmissionPlan(dispatchNow = true, busy = false, send = { sendCalls2.incrementAndGet() })
            }
        }
        persistEntered2.await()
        SubmissionLedger.find(recordDismissed, "sub-late-dismiss")!!.dismissed = true
        releasePersist2.complete(Unit)
        job2.join()
        assertEquals(0, sendCalls2.get())
        assertFalse(mutex.isLocked)
    }

    @Test fun dismissRefusesInFlightUnsavedSubmission() {
        val record = baseRecord(draft = "saving-now")
        val sub = StoredSubmission("sub-inflight", "saving-now", state = "pending", queuePresentation = true).apply {
            durablePersisted = false
            unsavedBlockedSeq = 0L
        }
        record.submissions += sub
        var persisted = false
        val entry = QueueEntry("submission-sub-inflight", "saving-now", "", clientUserMessageId = "sub-inflight", localSubmission = true)
        SubmissionLedger.dismiss(record, entry) { persisted = true }
        assertFalse(persisted)
        assertFalse(sub.dismissed)
        assertEquals("pending", sub.state)
    }

    @Test fun admitAsyncPlanReleaseMutexBeforeReplyFalseSerializesIdleDispatches() = runBlocking {
        val record = baseRecord(draft = "")
        val mutex = Mutex()
        val firstInSend = CompletableDeferred<Unit>()
        val releaseFirstSend = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val jobA = launch(Dispatchers.Default) {
            SubmissionLedger.admitAsync(
                record = record,
                id = "idle-a",
                mutex = mutex,
                persistAsync = {},
                input = ManagedSubmission("idle-a", "msg-a", emptyList(), emptyList(), prepared = false),
                initialBusy = false,
                releaseMutexBeforeReply = true,
                setSending = {},
                isRejected = { false },
            ) {
                events.add("prepare-a")
                OptimisticSubmissionPlan(
                    dispatchNow = true,
                    busy = false,
                    releaseMutexBeforeReply = false,
                    send = {
                        events.add("send-a-start")
                        firstInSend.complete(Unit)
                        releaseFirstSend.await()
                        events.add("send-a-end")
                    },
                )
            }
        }
        firstInSend.await()
        val jobB = launch(Dispatchers.Default) {
            SubmissionLedger.admitAsync(
                record = record,
                id = "idle-b",
                mutex = mutex,
                persistAsync = {},
                input = ManagedSubmission("idle-b", "msg-b", emptyList(), emptyList(), prepared = false),
                initialBusy = false,
                releaseMutexBeforeReply = true,
                setSending = {},
                isRejected = { false },
            ) {
                events.add("prepare-b")
                OptimisticSubmissionPlan(
                    dispatchNow = true,
                    busy = true,
                    releaseMutexBeforeReply = true,
                    send = { events.add("send-b") },
                )
            }
        }
        kotlinx.coroutines.delay(40)
        assertFalse("prepare-b" in events)
        releaseFirstSend.complete(Unit)
        jobA.join()
        jobB.join()
        assertEquals(listOf("prepare-a", "send-a-start", "send-a-end", "prepare-b", "send-b"), events)
    }

    @Test fun discardAndRestoreUnsavedPersistToDiskEvenAfterIncidentalSaveSucceededAndSecondWriteFailed() = runBlocking {
        withTempDir { dir ->
            val target = File(dir, "audit-a-discard.json")
            val writeAttempt = AtomicInteger(0)
            val failThirdWrite = AtomicBoolean(true)
            val store = SessionStore(target) { file, bytes ->
                val attempt = writeAttempt.incrementAndGet()
                if (attempt == 2) throw IOException("dedicated durable write failed")
                if (attempt == 3 && failThirdWrite.get()) throw IOException("discard write failed")
                file.writeBytes(bytes)
            }
            val record = baseRecord(id = "offline-a", draft = "offline-payload")
            record.images += StoredImage("orig-img", "file:///orig", "/tmp/orig.png", "orig.png")
            val gateTasks = ArrayDeque<Runnable>()
            val gate = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    gateTasks.addLast(block)
                }
            }
            val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    SubmissionLedger.admitAsync<Unit>(
                        record = record,
                        id = "X",
                        mutex = Mutex(),
                        persistAsync = { store.saveDurableAsync(listOf(record), gate) },
                        initialBusy = true,
                        initialDispatchNow = false,
                        onOptimisticUpdated = {
                            store.save(listOf(record))
                            store.flush()
                        },
                        onPersistenceFailed = { 3L },
                        setSending = {},
                        isRejected = { false },
                    ) { error("offline") }
                } catch (_: SubmissionPersistenceFailure) {
                }
            }
            store.flush()
            while (gateTasks.isNotEmpty()) {
                val task = gateTasks.removeFirst()
                withContext(Dispatchers.IO) { task.run() }
            }
            job.join()

            assertTrue(SubmissionLedger.isUnsavedBlocked(SubmissionLedger.find(record, "X")!!))
            record.draft = "newer-draft"
            record.images += StoredImage("new-img", "file:///new", "/tmp/new.png", "new.png")

            assertThrows(SubmissionPersistenceFailure::class.java) {
                SubmissionLedger.discardUnsaved(record, "X") { store.saveDurable(listOf(record)) }
            }
            val retained = SubmissionLedger.find(record, "X")!!
            assertTrue(SubmissionLedger.isUnsavedBlocked(retained))
            assertEquals("newer-draft", record.draft)
            assertEquals(listOf("new-img"), record.images.map { it.id })

            failThirdWrite.set(false)
            assertTrue(SubmissionLedger.discardUnsaved(record, "X") { store.saveDurable(listOf(record)) })
            assertTrue(record.submissions.isEmpty())
            assertEquals("newer-draft", record.draft)
            assertEquals(listOf("new-img"), record.images.map { it.id })
            val reloaded = decodeSessionIndex(JSONObject(target.readText(Charsets.UTF_8))).single()
            assertTrue(reloaded.submissions.filter(SubmissionLedger::isLocal).isEmpty())
            assertTrue(reloaded.submissions.isEmpty())
            assertEquals("newer-draft", reloaded.draft)
            assertEquals(listOf("new-img"), reloaded.images.map { it.id })
        }
    }

    @Test fun admitAsyncNeverDispatchesWhenRemoteOrNativeEvidenceArrivesDuringPersist() = runBlocking {
        for (action in listOf("accepted", "rejected", "cancelled", "dismissed", "queued", "consumed", "boundQueue", "takebackReady")) {
            val r = baseRecord(id = "evidence-$action", draft = "body")
            SubmissionLedger.begin(r, "X")
            SubmissionLedger.state(r, "X", "local")
            val calls = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val mutex = Mutex()
            val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                SubmissionLedger.admitAsync<Unit>(
                    record = r,
                    id = "X",
                    mutex = mutex,
                    persistAsync = { gate.await() },
                    input = ManagedSubmission("X", "body", emptyList(), emptyList(), prepared = true),
                    initialBusy = false,
                    setSending = {},
                    isRejected = { false },
                ) {
                    OptimisticSubmissionPlan(dispatchNow = true, busy = false, send = { calls.incrementAndGet(); Unit })
                }
            }
            val sub = SubmissionLedger.find(r, "X")!!
            when (action) {
                "accepted" -> SubmissionLedger.accepted(r, id = "X")
                "rejected" -> SubmissionLedger.rejected(r, "X")
                "cancelled" -> SubmissionLedger.state(r, "X", "cancelled")
                "dismissed" -> sub.dismissed = true
                "queued" -> {
                    SubmissionLedger.state(r, "X", "queued")
                    sub.nativeQueued = true
                }
                "consumed" -> SubmissionLedger.consumed(r, "X")
                "boundQueue" -> SubmissionLedger.bindQueue(r, "X", "native-q-1")
                "takebackReady" -> sub.takebackState = "ready"
            }
            gate.complete(Unit)
            job.join()
            assertEquals("unexpected send for $action", 0, calls.get())
            assertFalse("mutex leaked for $action", mutex.isLocked)
        }
    }

    @Test fun secondaryPersistFailuresNeverSwallowAndDistinguishUndispatchedVsDispatched() = runBlocking {
        withTempDir { dir ->
            val target1 = File(dir, "audit-c-fallback.json")
            val writes1 = AtomicInteger(0)
            val store1 = SessionStore(target1) { file, bytes ->
                if (writes1.incrementAndGet() == 2) throw IOException("local checkpoint failed")
                file.writeBytes(bytes)
            }
            val r1 = baseRecord(id = "dc-1", draft = "disconnect-body")
            val blocked1 = AtomicBoolean(false)
            val thrown = try {
                SubmissionLedger.admitAsync<Unit>(
                    record = r1,
                    id = "Y",
                    mutex = Mutex(),
                    persistAsync = { store1.saveDurableAsync(listOf(r1), Dispatchers.IO) },
                    initialBusy = true,
                    onPersistenceFailed = {
                        blocked1.set(true)
                        7L
                    },
                    setSending = {},
                    isRejected = { false },
                ) { OptimisticSubmissionPlan(dispatchNow = false) }
                null
            } catch (failure: SubmissionPersistenceFailure) {
                failure
            }
            assertNotNull(thrown)
            assertEquals(2, writes1.get())
            assertTrue(blocked1.get())
            val sub1 = SubmissionLedger.find(r1, "Y")!!
            assertEquals("local", sub1.state)
            assertFalse(sub1.durablePersisted)
            assertFalse(SubmissionLedger.isLocal(sub1))
            assertTrue(SubmissionLedger.isUnsavedBlocked(sub1))
            assertEquals("unknown", decodeSessionIndex(JSONObject(target1.readText(Charsets.UTF_8))).single().submissions.single().state)

            store1.saveDurable(listOf(r1))
            assertEquals("local", decodeSessionIndex(JSONObject(target1.readText(Charsets.UTF_8))).single().submissions.single().state)

            val target2 = File(dir, "audit-c-unknown.json")
            val writes2 = AtomicInteger(0)
            val store2 = SessionStore(target2) { file, bytes ->
                if (writes2.incrementAndGet() == 2) throw IOException("unknown checkpoint failed")
                file.writeBytes(bytes)
            }
            val r2 = baseRecord(id = "dc-2", draft = "unknown-body")
            val blocked2 = AtomicBoolean(false)
            val unknownCalled = AtomicBoolean(false)
            SubmissionLedger.admitAsync<Unit>(
                record = r2,
                id = "Z",
                mutex = Mutex(),
                persistAsync = { store2.saveDurableAsync(listOf(r2), Dispatchers.IO) },
                initialBusy = false,
                onPersistenceFailed = {
                    blocked2.set(true)
                    9L
                },
                setSending = {},
                isRejected = { false },
                onUnknown = { unknownCalled.set(true) },
            ) {
                OptimisticSubmissionPlan(dispatchNow = true, busy = false, send = { throw IOException("network drop") })
            }
            assertTrue(blocked2.get())
            assertTrue(unknownCalled.get())
            assertEquals("unknown", SubmissionLedger.find(r2, "Z")!!.state)
            assertEquals("unknown", decodeSessionIndex(JSONObject(target2.readText(Charsets.UTF_8))).single().submissions.single().state)
        }
    }

    @Test fun crossSessionStoreMixOfSaveSaveDurableSaveDurableAsyncAndFlushPreservesMonotonicDiskState() = runBlocking {
        withTempDir { dir ->
            val file = File(dir, "audit-e-cross-session.json")
            val store = SessionStore(file) { f, bytes -> f.writeBytes(bytes) }
            val a = baseRecord(id = "A", draft = "a0")
            val b = baseRecord(id = "B", draft = "b0")
            val gateTasks = ArrayDeque<Runnable>()
            val gate = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    gateTasks.addLast(block)
                }
            }
            val oldA = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                store.saveDurableAsync(listOf(a, b), gate)
            }
            SubmissionLedger.begin(b, "B1")
            SubmissionLedger.state(b, "B1", "local")
            store.saveDurableAsync(listOf(a, b), Dispatchers.IO)
            assertEquals(listOf("B1"), decodeSessionIndex(JSONObject(file.readText())).last().submissions.map { it.id })

            SubmissionLedger.begin(a, "A1")
            SubmissionLedger.state(a, "A1", "local")
            store.save(listOf(a, b))
            store.saveDurable(listOf(a, b))
            store.flush()
            while (gateTasks.isNotEmpty()) {
                val task = gateTasks.removeFirst()
                withContext(Dispatchers.IO) { task.run() }
            }
            oldA.join()
            store.flush()

            val reloaded = decodeSessionIndex(JSONObject(file.readText()))
            assertEquals(listOf("A1"), reloaded.first { it.id == "A" }.submissions.map { it.id })
            assertEquals(listOf("B1"), reloaded.first { it.id == "B" }.submissions.map { it.id })
        }
    }

    @Test fun acceptedDuringLockOrWriteFailureNeverBlocksSubsequentYWhileGenuineUnsavedXStillBlocksY() = runBlocking {
        withTempDir { dir ->
            for (phase in listOf("lock", "writeFail", "fallbackFail")) {
                val r = baseRecord(id = "acc-$phase", draft = "body")
                SubmissionLedger.begin(r, "X")
                SubmissionLedger.state(r, "X", "local")
                val f = File(dir, "acc-$phase.json")
                val store = SessionStore(f) { file, bytes -> file.writeBytes(bytes) }
                fun save() = store.saveDurable(listOf(r))
                save()

                val mutex = Mutex(locked = (phase == "lock"))
                val gate = CompletableDeferred<Unit>()
                var writes = 0
                val sends = mutableListOf<String>()
                val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    try {
                        SubmissionLedger.admitAsync<Unit>(
                            record = r,
                            id = "X",
                            mutex = mutex,
                            persistAsync = {
                                writes++
                                if (phase == "writeFail" || (phase == "fallbackFail" && writes == 2)) {
                                    gate.await()
                                    throw IOException("fail-$phase")
                                } else {
                                    save()
                                }
                            },
                            input = ManagedSubmission("X", "body", emptyList(), emptyList(), prepared = true),
                            initialBusy = false,
                            setSending = {},
                            isRejected = { false },
                            onPersistenceFailed = { 4L },
                        ) {
                            if (phase == "fallbackFail") {
                                OptimisticSubmissionPlan(dispatchNow = false)
                            } else {
                                OptimisticSubmissionPlan(dispatchNow = true, send = { sends.add("X"); Unit })
                            }
                        }
                    } catch (_: SubmissionPersistenceFailure) {
                    }
                }
                SubmissionLedger.accepted(r, id = "X")
                if (phase == "lock") mutex.unlock()
                gate.complete(Unit)
                job.join()
                assertTrue("X must not resend in $phase: $sends", sends.isEmpty())
                val xAfter = SubmissionLedger.find(r, "X")!!
                assertEquals("accepted", xAfter.state)
                if (phase == "lock") {
                    assertTrue("lock+accepted did not lose prior durability", xAfter.durablePersisted)
                } else {
                    assertFalse("$phase+accepted must not falsely report durable after failed write", xAfter.durablePersisted)
                    assertEquals(4L, xAfter.unsavedBlockedSeq)
                }
                save()

                r.draft = "second"
                SubmissionLedger.admitAsync<Unit>(
                    record = r,
                    id = "Y",
                    mutex = mutex,
                    persistAsync = { save() },
                    initialBusy = false,
                    setSending = {},
                    isRejected = { false },
                ) {
                    OptimisticSubmissionPlan(dispatchNow = true, send = { sends.add("Y"); Unit })
                }
                assertEquals("Y must dispatch once in $phase", listOf("Y"), sends)
                assertFalse(SubmissionLedger.isLocal(decodeSessionIndex(JSONObject(f.readText())).single().submissions.first { it.id == "X" }))
            }

            val control = baseRecord(id = "unsaved-control", draft = "first-unsaved")
            val unsavedMutex = Mutex()
            val controlSends = mutableListOf<String>()
            try {
                SubmissionLedger.admitAsync<Unit>(
                    record = control,
                    id = "X",
                    mutex = unsavedMutex,
                    persistAsync = { throw IOException("still failing") },
                    initialBusy = false,
                    onPersistenceFailed = { 9L },
                    setSending = {},
                    isRejected = { false },
                ) {
                    OptimisticSubmissionPlan(dispatchNow = true, send = { controlSends.add("X"); Unit })
                }
            } catch (_: SubmissionPersistenceFailure) {
            }
            assertTrue(SubmissionLedger.isUnsavedBlocked(SubmissionLedger.find(control, "X")!!))
            control.draft = "second-cannot-overtake"
            SubmissionLedger.admitAsync<Unit>(
                record = control,
                id = "Y",
                mutex = unsavedMutex,
                persistAsync = {},
                initialBusy = false,
                setSending = {},
                isRejected = { false },
            ) {
                OptimisticSubmissionPlan(dispatchNow = true, send = { controlSends.add("Y"); Unit })
            }
            assertTrue("Y must not overtake genuinely unsaved local X", controlSends.isEmpty())
            assertEquals("local", SubmissionLedger.find(control, "Y")!!.state)
        }
    }

    @Test fun dispatchingAndUnknownWithWriteFailureOrLockCancelNeverResendOrRevertToLocal() = runBlocking {
        withTempDir { dir ->
            val rDisp = baseRecord(id = "disp", draft = "body")
            SubmissionLedger.begin(rDisp, "X")
            SubmissionLedger.state(rDisp, "X", "local")
            val dispGate = CompletableDeferred<Unit>()
            val dispSends = mutableListOf<String>()
            val dispJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                SubmissionLedger.admitAsync<Unit>(
                    record = rDisp,
                    id = "X",
                    mutex = Mutex(),
                    persistAsync = { dispGate.await() },
                    input = ManagedSubmission("X", "body", emptyList(), emptyList(), prepared = true),
                    initialBusy = false,
                    setSending = {},
                    isRejected = { false },
                ) {
                    OptimisticSubmissionPlan(dispatchNow = true, send = { dispSends.add("X"); Unit })
                }
            }
            SubmissionLedger.markNativeDispatched(rDisp, "X")
            SubmissionLedger.state(rDisp, "X", "pending")
            dispGate.complete(Unit)
            dispJob.join()
            assertTrue("dispatching must suppress local resend", dispSends.isEmpty())

            val rDispBareState = baseRecord(id = "disp-bare", draft = "body")
            SubmissionLedger.begin(rDispBareState, "X")
            SubmissionLedger.state(rDispBareState, "X", "local")
            val bareGate = CompletableDeferred<Unit>()
            val bareSends = mutableListOf<String>()
            val bareJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                SubmissionLedger.admitAsync<Unit>(
                    record = rDispBareState,
                    id = "X",
                    mutex = Mutex(),
                    persistAsync = { bareGate.await() },
                    input = ManagedSubmission("X", "body", emptyList(), emptyList(), prepared = true),
                    initialBusy = false,
                    setSending = {},
                    isRejected = { false },
                ) {
                    OptimisticSubmissionPlan(dispatchNow = true, send = { bareSends.add("X"); Unit })
                }
            }
            SubmissionLedger.state(rDispBareState, "X", "pending")
            bareGate.complete(Unit)
            bareJob.join()
            assertTrue("external state(pending) clears attempt ownership and suppresses resend", bareSends.isEmpty())

            val rUnkFail = baseRecord(id = "unk-fail", draft = "body")
            SubmissionLedger.begin(rUnkFail, "X")
            SubmissionLedger.state(rUnkFail, "X", "local")
            val fUnk = File(dir, "unk-fail.json")
            val storeUnk = SessionStore(fUnk) { file, bytes -> file.writeBytes(bytes) }
            storeUnk.saveDurable(listOf(rUnkFail))
            val unkGate = CompletableDeferred<Unit>()
            val unkSends = mutableListOf<String>()
            val unkJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    SubmissionLedger.admitAsync<Unit>(
                        record = rUnkFail,
                        id = "X",
                        mutex = Mutex(),
                        persistAsync = { unkGate.await(); throw IOException("fail") },
                        input = ManagedSubmission("X", "body", emptyList(), emptyList(), prepared = true),
                        initialBusy = false,
                        onPersistenceFailed = { 5L },
                        setSending = {},
                        isRejected = { false },
                    ) {
                        OptimisticSubmissionPlan(dispatchNow = true, send = { unkSends.add("X"); Unit })
                    }
                } catch (_: SubmissionPersistenceFailure) {
                }
            }
            SubmissionLedger.state(rUnkFail, "X", "unknown")
            unkGate.complete(Unit)
            unkJob.join()
            assertEquals("unknown", SubmissionLedger.find(rUnkFail, "X")!!.state)
            assertTrue(unkSends.isEmpty())
            storeUnk.saveDurable(listOf(rUnkFail))
            assertFalse(SubmissionLedger.isLocal(decodeSessionIndex(JSONObject(fUnk.readText())).single().submissions.single()))

            val rLockCancel = baseRecord(id = "lock-cancel-unk", draft = "body")
            SubmissionLedger.begin(rLockCancel, "X")
            SubmissionLedger.state(rLockCancel, "X", "local")
            val heldMutex = Mutex(locked = true)
            val lockJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    SubmissionLedger.admitAsync<Unit>(
                        record = rLockCancel,
                        id = "X",
                        mutex = heldMutex,
                        persistAsync = {},
                        input = ManagedSubmission("X", "body", emptyList(), emptyList(), prepared = true),
                        initialBusy = false,
                        setSending = {},
                        isRejected = { false },
                    ) {
                        OptimisticSubmissionPlan(dispatchNow = true, send = { Unit })
                    }
                } catch (_: CancellationException) {
                }
            }
            SubmissionLedger.state(rLockCancel, "X", "unknown")
            lockJob.cancel()
            lockJob.join()
            assertEquals("unknown", SubmissionLedger.find(rLockCancel, "X")!!.state)
            assertFalse(SubmissionLedger.isLocal(SubmissionLedger.find(rLockCancel, "X")!!))
        }
    }
}
