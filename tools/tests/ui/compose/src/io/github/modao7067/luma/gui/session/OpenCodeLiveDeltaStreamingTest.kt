package io.github.modao7067.luma.gui.session

import android.app.Application
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.github.modao7067.luma.gui.agent.*
import io.github.modao7067.luma.gui.runtime.AgentRuntime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import android.os.Looper
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class OpenCodeLiveDeltaStreamingTest {
    private class EphemeralCarrier : AutoCloseable {
        val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val calls = CopyOnWriteArrayList<String>()
        @Volatile var closed = false
        @Volatile var persistedReasoning = ""
        @Volatile var persistedText = ""
        @Volatile var stepStreamed = false

        private fun turnMessage() = obj(
            "id" to "msg_turn",
            "type" to "assistant",
            "time" to (if (stepStreamed) obj("created" to 1, "completed" to 2) else obj("created" to 1)),
            "content" to JSONArray()
                .put(obj("type" to "reasoning", "text" to persistedReasoning, "time" to (if (stepStreamed) obj("created" to 1, "completed" to 2) else obj("created" to 1))))
                .put(obj("type" to "text", "text" to persistedText)),
        )

        val worker = Thread {
            while (!closed) try {
                listener.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val first = reader.readLine() ?: return@use
                    while (reader.readLine().isNotEmpty()) {}
                    calls += first
                    val path = first.split(' ')[1]
                    val response = when {
                        path.endsWith("/message/msg_turn") -> obj("data" to turnMessage())
                        path.contains("/message?") -> obj(
                            "data" to JSONArray()
                                .put(obj("id" to "msg_hist", "type" to "user", "text" to "Historical prompt"))
                                .put(turnMessage()),
                        )
                        path.startsWith("/api/session?parentID=") || path.endsWith("/inbox") || path.endsWith("/permission") || path.endsWith("/form") -> obj("data" to JSONArray())
                        path == "/api/session/active" -> obj("data" to obj("ses_parent" to true))
                        else -> obj("data" to obj("id" to "ses_parent", "title" to "Parent"))
                    }
                    val bytes = response.toString().toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes)
                        flush()
                    }
                }
            } catch (failure: Exception) {
                if (!closed) throw failure
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            closed = true
            listener.close()
            worker.join(1000)
        }
    }

    @Test fun ephemeralReasoningAndTextDeltasStreamLiveWithoutPerDeltaRestPolls() = runBlocking {
        EphemeralCarrier().use { native ->
            val app: Application = RuntimeEnvironment.getApplication()
            val record = SessionRecord("local-stream", "Stream", "noroot", "/workspace", cli = "OpenCode", threadId = "ses_parent")
            var latestView: SessionView? = null
            val session = OpenCodeSession(record, AgentRuntime(app), {}, { "unused" }, { v, _ -> latestView = v }, {})
            set(session, "client", OpenCodeClient("http://127.0.0.1:${native.listener.localPort}", "public-fixture"))
            val invalidate = session.javaClass.getDeclaredMethod("invalidate", JSONObject::class.java).apply { isAccessible = true }
            val refresh = session.javaClass.getDeclaredMethod("refresh", Boolean::class.javaPrimitiveType, List::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
            val publish = session.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }
            try {
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                    refresh.invoke(session, true, emptyList<String>(), cont)
                }
                val currentView = session.javaClass.getDeclaredField("view").apply { isAccessible = true }.get(session) as SessionView
                set(session, "view", currentView.copy(connected = true))
                publish.invoke(session)
                val callsAfterHydration = native.calls.size

                for (piece in listOf("First ", "thinking ", "step.")) {
                    invalidate.invoke(session, obj("type" to "session.reasoning.delta",
                        "data" to obj("sessionID" to "ses_parent", "assistantMessageID" to "msg_turn", "ordinal" to 0, "delta" to piece)))
                }
                for (piece in listOf("Final ", "answer.")) {
                    invalidate.invoke(session, obj("type" to "session.text.delta",
                        "data" to obj("sessionID" to "ses_parent", "assistantMessageID" to "msg_turn", "ordinal" to 0, "delta" to piece)))
                }

                val deadline = System.nanoTime() + 1_500_000_000L
                while (System.nanoTime() < deadline && latestView?.messages?.lastOrNull()?.text != "Final answer.") {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(60))
                    delay(10)
                }
                shadowOf(Looper.getMainLooper()).idle()

                val streamed = checkNotNull(latestView)
                val reasoning = streamed.messages.first { it.kind == "reasoning" }
                val answer = streamed.messages.last { it.role == "assistant" }
                assertEquals("First thinking step.", reasoning.detail)
                assertEquals("running", reasoning.outcome)
                assertEquals("Final answer.", answer.text)
                assertEquals(callsAfterHydration, native.calls.size)

                invalidate.invoke(session, obj("type" to "session.reasoning.ended",
                    "data" to obj("sessionID" to "ses_parent", "assistantMessageID" to "msg_turn", "ordinal" to 0, "text" to "First thinking step.")))
                val endDeadline = System.nanoTime() + 1_500_000_000L
                while (System.nanoTime() < endDeadline && latestView.messages.firstOrNull { it.kind == "reasoning" }?.outcome != "succeeded") {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(60))
                    delay(10)
                }
                val afterReasoningEnded = checkNotNull(latestView).messages.first { it.kind == "reasoning" }
                assertEquals("First thinking step.", afterReasoningEnded.detail)
                assertEquals("succeeded", afterReasoningEnded.outcome)

                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                    refresh.invoke(session, false, listOf("msg_turn"), cont)
                }
                publish.invoke(session)
                assertEquals("First thinking step.", checkNotNull(latestView).messages.first { it.kind == "reasoning" }.detail)
                assertEquals("Final answer.", checkNotNull(latestView).messages.last { it.role == "assistant" }.text)

                native.persistedReasoning = "First thinking step."
                native.persistedText = "Final answer."
                native.stepStreamed = true
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                    refresh.invoke(session, false, listOf("msg_turn"), cont)
                }
                publish.invoke(session)
                assertEquals("First thinking step.", checkNotNull(latestView).messages.first { it.kind == "reasoning" }.detail)
                assertEquals("Final answer.", checkNotNull(latestView).messages.last { it.role == "assistant" }.text)
            } finally {
                session.close()
            }
        }
    }

    @Test fun disconnectedHydrationNeverAccumulatesEphemeralDeltas() = runBlocking {
        EphemeralCarrier().use { native ->
            val app: Application = RuntimeEnvironment.getApplication()
            val record = SessionRecord("local-hydrate", "Hydrate", "noroot", "/workspace", cli = "OpenCode", threadId = "ses_parent")
            var latestView: SessionView? = null
            val session = OpenCodeSession(record, AgentRuntime(app), {}, { "unused" }, { v, _ -> latestView = v }, {})
            set(session, "client", OpenCodeClient("http://127.0.0.1:${native.listener.localPort}", "public-fixture"))
            val invalidate = session.javaClass.getDeclaredMethod("invalidate", JSONObject::class.java).apply { isAccessible = true }
            val refresh = session.javaClass.getDeclaredMethod("refresh", Boolean::class.javaPrimitiveType, List::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
            val publish = session.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }
            try {
                invalidate.invoke(session, obj("type" to "session.text.delta",
                    "data" to obj("sessionID" to "ses_parent", "assistantMessageID" to "msg_turn", "ordinal" to 0, "delta" to "partial-mid-stream")))
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                    refresh.invoke(session, true, emptyList<String>(), cont)
                }
                publish.invoke(session)
                assertEquals("", checkNotNull(latestView).messages.last { it.role == "assistant" }.text)
            } finally {
                session.close()
            }
        }
    }

    @Test fun clearLiveDeltasCancelsWithoutRespawningOrphanJob() {
        EphemeralCarrier().use { native ->
            val app: Application = RuntimeEnvironment.getApplication()
            val record = SessionRecord("local-clear", "Clear", "noroot", "/home/demo", cli = "OpenCode", threadId = "ses_parent")
            val session = OpenCodeSession(record, AgentRuntime(app), {}, { "unused" }, { _, _ -> }, {})
            set(session, "client", OpenCodeClient("http://127.0.0.1:${native.listener.localPort}", "public-fixture"))
            set(session, "lastDeltaPublishNs", System.nanoTime())
            val schedule = session.javaClass.getDeclaredMethod("scheduleDeltaPublish", String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            val clearLive = session.javaClass.getDeclaredMethod("clearLiveDeltas").apply { isAccessible = true }
            val jobField = session.javaClass.getDeclaredField("deltaPublishJob").apply { isAccessible = true }
            val pendingField = session.javaClass.getDeclaredField("pendingDeltaIds").apply { isAccessible = true }
            try {
                schedule.invoke(session, "msg_1", false)
                assertNotNull(jobField.get(session))
                @Suppress("UNCHECKED_CAST")
                (pendingField.get(session) as MutableSet<String>).add("msg_2")
                clearLive.invoke(session)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(jobField.get(session))
                @Suppress("UNCHECKED_CAST")
                assertTrue((pendingField.get(session) as Set<String>).isEmpty())
            } finally {
                session.close()
            }
        }
    }

    @Test fun crossSessionPersistDurableUnblocksAndPublishesPeerSession() {
        val app: Application = RuntimeEnvironment.getApplication()
        val controller = SessionController(app)
        try {
            val sessionsField = controller.javaClass.getDeclaredField("sessions").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val sessionsMap = sessionsField.get(controller) as MutableMap<String, Any>
            val liveClass = Class.forName("io.github.modao7067.luma.gui.session.SessionController\$Live")
            val liveCtor = liveClass.getDeclaredConstructor(SessionRecord::class.java).apply { isAccessible = true }
            val recA = SessionRecord("sess-a", "A", "noroot", "/home/demo", cli = "Codex")
            val recB = SessionRecord("sess-b", "B", "noroot", "/home/demo", cli = "Codex")
            val subB = StoredSubmission("sub-b1", "queued-on-b", state = "local", queuePresentation = true).apply {
                durablePersisted = false
            }
            recB.submissions += subB
            val liveA = liveCtor.newInstance(recA)
            val liveB = liveCtor.newInstance(recB)
            sessionsMap["sess-a"] = liveA
            sessionsMap["sess-b"] = liveB

            val markBlocked = controller.javaClass.getDeclaredMethod("markStorageBlocked", liveClass).apply { isAccessible = true }
            val blockedSeq = markBlocked.invoke(controller, liveB) as Long
            subB.unsavedBlockedSeq = blockedSeq

            val publishAll = controller.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }
            publishAll.invoke(controller)
            shadowOf(Looper.getMainLooper()).idle()

            val blockedField = liveClass.getDeclaredField("dispatchStorageBlocked").apply { isAccessible = true }
            val lastViewField = liveClass.getDeclaredField("lastPublishedView").apply { isAccessible = true }
            assertEquals(true, blockedField.get(liveB))

            val persistDurable = controller.javaClass.getDeclaredMethod("persistDurable").apply { isAccessible = true }
            persistDurable.invoke(controller)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(false, blockedField.get(liveB))
            assertTrue(subB.durablePersisted)
            assertEquals(0L, subB.unsavedBlockedSeq)
            val publishedB = lastViewField.get(liveB) as SessionView
            assertTrue(publishedB.queue.any { it.clientUserMessageId == "sub-b1" })
            val dirtyField = controller.javaClass.getDeclaredField("dirtySessionIds").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            assertTrue((dirtyField.get(controller) as Set<String>).isEmpty())
        } finally {
            val scopeField = controller.javaClass.getDeclaredField("scope").apply { isAccessible = true }
            (scopeField.get(controller) as kotlinx.coroutines.CoroutineScope).coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test fun realControllerOfflineDiscardPersistsAndColdReloadNeverRedispatches() = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication()
        val controller = SessionController(app)
        val tmpDir = java.nio.file.Files.createTempDirectory("ctrl-audit-a").toFile()
        try {
            val target = java.io.File(tmpDir, "sessions.json")
            val failAll = java.util.concurrent.atomic.AtomicBoolean(true)
            val customStore = SessionStore(target) { file, bytes ->
                if (failAll.get()) throw java.io.IOException("simulated disk failure")
                file.writeBytes(bytes)
            }
            set(controller, "store", customStore)
            val sessionsField = controller.javaClass.getDeclaredField("sessions").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val sessionsMap = sessionsField.get(controller) as MutableMap<String, Any>
            val liveClass = Class.forName("io.github.modao7067.luma.gui.session.SessionController\$Live")
            val liveCtor = liveClass.getDeclaredConstructor(SessionRecord::class.java).apply { isAccessible = true }
            val record = SessionRecord("ctrl-a", "OfflineA", "noroot", "/home/demo", cli = "Codex", threadId = "t-a", draft = "delete-me")
            val live = liveCtor.newInstance(record)
            sessionsMap["ctrl-a"] = live
            set(controller, "selected", "ctrl-a")
            set(controller, "ioDispatcher", kotlinx.coroutines.Dispatchers.IO)

            val publishAll = controller.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }
            publishAll.invoke(controller)
            shadowOf(Looper.getMainLooper()).idle()

            controller.send()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                val cur = record.submissions.singleOrNull()
                if (cur != null && SubmissionLedger.isUnsavedBlocked(cur)) break
                Thread.sleep(10)
            }
            val sub = record.submissions.single()
            assertTrue(SubmissionLedger.isUnsavedBlocked(sub))

            failAll.set(false)
            customStore.save(listOf(record))
            customStore.flush()
            assertEquals(listOf(sub.id), SessionStore(target).load().single { it.id == "ctrl-a" }.submissions.filter(SubmissionLedger::isLocal).map { it.id })

            failAll.set(true)
            val queueId = controller.state.value.selected!!.queue.single().id
            controller.removeQueued(queueId)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, record.submissions.size)
            assertTrue(SubmissionLedger.isUnsavedBlocked(record.submissions.single()))
            assertNotNull(controller.state.value.selected!!.error)

            failAll.set(false)
            controller.removeQueued(queueId)
            shadowOf(Looper.getMainLooper()).idle()
            customStore.flush()
            assertTrue(record.submissions.isEmpty())

            val reloaded = SessionStore(target).load().single { it.id == "ctrl-a" }
            assertTrue(reloaded.submissions.filter(SubmissionLedger::isLocal).isEmpty())
            assertTrue(reloaded.submissions.isEmpty())
        } finally {
            val scopeField = controller.javaClass.getDeclaredField("scope").apply { isAccessible = true }
            (scopeField.get(controller) as kotlinx.coroutines.CoroutineScope).coroutineContext[kotlinx.coroutines.Job]?.cancel()
            tmpDir.deleteRecursively()
        }
    }

    @Test fun openCodeAsyncMalformedAndMismatchedResponseTransitionsToUnknownWithoutSecondPost() = runBlocking {
        for (payload in listOf("""{"data":{"wrong":true}}""", """{"data":{"id":"wrong-id"}}""")) {
            val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            val posts = java.util.concurrent.atomic.AtomicInteger(0)
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val server = Thread {
                while (!closed.get()) {
                    try {
                        listener.accept().use { socket ->
                            socket.soTimeout = 3000
                            val input = socket.getInputStream().bufferedReader()
                            val first = input.readLine() ?: return@use
                            var len = 0
                            while (true) {
                                val line = input.readLine()
                                if (line.isNullOrEmpty()) break
                                if (line.startsWith("Content-Length:", true)) len = line.substringAfter(':').trim().toInt()
                            }
                            if (len > 0) input.read(CharArray(len))
                            if (first.startsWith("POST")) posts.incrementAndGet()
                            val body = payload.toByteArray()
                            val out = socket.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(body)
                            out.flush()
                        }
                    } catch (_: Exception) {
                        if (closed.get()) break
                    }
                }
            }.apply { isDaemon = true; start() }
            val app: Application = RuntimeEnvironment.getApplication()
            val record = SessionRecord("oc-async-d", "OC", "noroot", "/home/demo", cli = "OpenCode", threadId = "ses_d")
            var latestView: SessionView? = null
            val tmpDir = java.nio.file.Files.createTempDirectory("oc-audit-d").toFile()
            val store = SessionStore(java.io.File(tmpDir, "oc.json")) { f, b -> f.writeBytes(b) }
            val session = OpenCodeSession(
                record = record,
                runtime = AgentRuntime(app),
                persist = { store.save(listOf(record)) },
                bindBrowser = { "unused" },
                changed = { v, _ -> latestView = v },
                persistCheckpointAsync = { store.saveDurableAsync(listOf(record), kotlinx.coroutines.Dispatchers.IO) },
            )
            val api = OpenCodeClient("http://127.0.0.1:${listener.localPort}", "public-fixture")
            set(session, "client", api)
            set(session, "view", SessionView(SessionSummary(record.id, "OC", "noroot", "/home/demo", cli = "OpenCode"), connected = true, activeTurnId = "turn-1"))
            try {
                session.submitManaged(ManagedSubmission("msg_async_d", "hello"))
                assertEquals(1, posts.get())
                assertEquals("unknown", record.submissions.single().state)
                val viewField = session.javaClass.getDeclaredField("view").apply { isAccessible = true }
                val currentView = viewField.get(session) as SessionView
                assertNotNull(currentView.error)
                assertNotNull(latestView?.error)
            } finally {
                session.close()
                api.close()
                closed.set(true)
                listener.close()
                server.join(1500)
                tmpDir.deleteRecursively()
            }
        }
    }

    @Test fun realNativeCliDispatchingAndUnknownSnapshotsSuppressResendAndPreventLocalRevert() = runBlocking {
        for (deliveryState in listOf("dispatching", "unknown")) {
            val app: Application = RuntimeEnvironment.getApplication()
            val record = SessionRecord("nc-$deliveryState", "NC", "noroot", "/home/demo", cli = "Claude Code", threadId = "nc_t")
            SubmissionLedger.begin(record, "X")
            SubmissionLedger.state(record, "X", "local")
            val tmpDir = java.nio.file.Files.createTempDirectory("nc-audit-$deliveryState").toFile()
            val storeFile = java.io.File(tmpDir, "nc.json")
            val store = SessionStore(storeFile) { f, b -> f.writeBytes(b) }
            store.saveDurable(listOf(record))
            val submitPosts = java.util.concurrent.atomic.AtomicInteger(0)
            val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val server = Thread {
                while (!closed.get()) {
                    try {
                        listener.accept().use { socket ->
                            socket.soTimeout = 3000
                            val input = socket.getInputStream().bufferedReader()
                            val first = input.readLine() ?: return@use
                            var len = 0
                            while (true) {
                                val line = input.readLine()
                                if (line.isNullOrEmpty()) break
                                if (line.startsWith("Content-Length:", true)) len = line.substringAfter(':').trim().toInt()
                            }
                            if (len > 0) input.read(CharArray(len))
                            if (first.startsWith("POST") && first.contains("/submit")) submitPosts.incrementAndGet()
                            val body = """{"data":{}}""".toByteArray()
                            val out = socket.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(body)
                            out.flush()
                        }
                    } catch (_: Exception) {
                        if (closed.get()) break
                    }
                }
            }.apply { isDaemon = true; start() }
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val failWrite = deliveryState == "unknown"
            val session = NativeCliSession(
                record = record,
                runtime = AgentRuntime(app),
                persist = { store.save(listOf(record)) },
                bindBrowser = { "unused" },
                changed = { _, _ -> },
                persistCheckpointAsync = {
                    gate.await()
                    if (failWrite) throw java.io.IOException("disk fail")
                    store.saveDurableAsync(listOf(record), kotlinx.coroutines.Dispatchers.IO)
                },
                onPersistenceBlocked = { 5L },
            )
            val api = NativeCliClient("http://127.0.0.1:${listener.localPort}", "public-fixture")
            set(session, "api", api)
            set(session, "reliableDelivery", true)
            set(session, "view", SessionView(SessionSummary(record.id, "NC", "noroot", "/home/demo", cli = "Claude Code"), connected = true))
            val applyMethod = session.javaClass.getDeclaredMethod("apply", JSONObject::class.java).apply { isAccessible = true }
            try {
                val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    try {
                        session.submitManaged(ManagedSubmission("X", "body", emptyList(), emptyList(), prepared = true))
                    } catch (_: SubmissionPersistenceFailure) {
                    }
                }
                val snapshot = obj(
                    "revision" to 1,
                    "connected" to true,
                    "nativeId" to "nc_t",
                    "model" to "fixture",
                    "running" to true,
                    "messages" to JSONArray(),
                    "queue" to JSONArray(),
                    "hostQueue" to JSONArray(),
                    "deliveries" to obj("X" to obj("state" to deliveryState)),
                    "receipts" to obj("X" to "unknown"),
                )
                applyMethod.invoke(session, snapshot)
                gate.complete(Unit)
                job.join()
                assertEquals("no submit POST allowed for $deliveryState", 0, submitPosts.get())
                store.saveDurable(listOf(record))
                val reloadedRecord = SessionStore(storeFile).load().single()
                val reloaded = reloadedRecord.submissions.single()
                assertFalse("cold reload must not be local for $deliveryState", SubmissionLedger.isLocal(reloaded))
                assertTrue("nativeDispatched must survive cold reload for $deliveryState", reloaded.nativeDispatched)
                assertEquals("unknown", reloaded.state)
                if (deliveryState == "unknown") {
                    assertEquals("unknown", record.submissions.single().state)
                } else {
                    assertTrue(record.submissions.single().nativeDispatched)
                }
                val reconnected = NativeCliSession(
                    record = reloadedRecord,
                    runtime = AgentRuntime(app),
                    persist = { store.save(listOf(reloadedRecord)) },
                    bindBrowser = { "unused" },
                    changed = { _, _ -> },
                )
                try {
                    set(reconnected, "reliableDelivery", true)
                    val emptyReconnect = obj(
                        "revision" to 2,
                        "connected" to true,
                        "nativeId" to "nc_t",
                        "model" to "fixture",
                        "running" to false,
                        "messages" to JSONArray(),
                        "queue" to JSONArray(),
                        "hostQueue" to JSONArray(),
                        "deliveries" to JSONObject(),
                        "receipts" to JSONObject(),
                    )
                    reconnected.javaClass.getDeclaredMethod("apply", JSONObject::class.java).apply { isAccessible = true }.invoke(reconnected, emptyReconnect)
                    assertEquals("reconnect must not revert $deliveryState to local", "unknown", reloadedRecord.submissions.single().state)
                    assertFalse(SubmissionLedger.isLocal(reloadedRecord.submissions.single()))
                } finally {
                    reconnected.close()
                }
            } finally {
                session.close()
                api.close()
                closed.set(true)
                listener.close()
                server.join(1500)
                tmpDir.deleteRecursively()
            }
        }
    }

    private fun set(owner: Any, name: String, value: Any) {
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
    }
}
