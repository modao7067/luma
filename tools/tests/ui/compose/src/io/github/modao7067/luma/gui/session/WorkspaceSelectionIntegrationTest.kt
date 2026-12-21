package io.github.modao7067.luma.gui.session

import android.app.Application
import android.os.Looper
import com.sun.net.httpserver.HttpServer
import io.github.modao7067.luma.gui.agent.CodexRpc
import io.github.modao7067.luma.gui.agent.CodexTransport
import io.github.modao7067.luma.gui.agent.OpenCodeClient
import io.github.modao7067.luma.gui.agent.obj
import io.github.modao7067.luma.gui.runtime.AgentRuntime
import io.github.modao7067.luma.gui.runtime.RuntimeEndpoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WorkspaceSelectionIntegrationTest {
    private class Paused : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {}
    }

    private class Fixture : AutoCloseable {
        val app: Application = RuntimeEnvironment.getApplication()
        val controller = SessionController(app)
        var scope = CoroutineScope(SupervisorJob() + Paused())

        init {
            (field(controller, "scope") as CoroutineScope).cancel()
            set(controller, "scope", scope)
        }

        fun live(id: String): Any = (field(controller, "sessions") as Map<*, *>)[id]!!
        fun record(id: String) = field(live(id), "record") as SessionRecord
        fun generation(id: String) = field(live(id), "generation") as Int
        fun publish() {
            controller.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }.invoke(controller)
        }

        override fun close() {
            scope.cancel()
        }
    }

    @Test fun emptySessionWorkspaceSwitchIsDeferredUntilSendAndRecordsRecentOnSend() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace", "")
        val initial = f.controller.state.value.selected!!
        val id = initial.summary.id
        assertTrue(initial.workspaceMutable)
        assertEquals("/workspace", initial.summary.cwd)
        val genBefore = f.generation(id)

        f.controller.draft("检查构建配置")
        f.controller.selectWorkspace("/workspace/project")
        val switched = f.controller.state.value.selected!!
        assertEquals("/workspace/project", switched.summary.cwd)
        assertEquals("检查构建配置", switched.draft)
        assertEquals(genBefore, f.generation(id))
        assertTrue(f.controller.state.value.recentWorkspaces.isEmpty())

        f.record(id).threadId = "old-workspace-thread"
        f.record(id).needsName = false
        f.controller.send()

        val afterSend = f.controller.state.value.selected!!
        assertTrue(afterSend.preparingFirstSend)
        assertFalse(afterSend.workspaceMutable)
        assertEquals(StoredPendingRebind.STAGE_DESTROY_OLD, f.record(id).pendingRebind?.stage)
        assertEquals(genBefore + 1, f.generation(id))
        assertEquals(listOf("/workspace/project"), f.controller.state.value.recentWorkspaces)

        val live = f.live(id)
        val prepare = f.controller.javaClass.getDeclaredMethod(
            "preparePendingRebindBeforeConnect",
            live.javaClass,
            kotlin.coroutines.Continuation::class.java,
        ).apply { isAccessible = true }
        runBlocking {
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                prepare.invoke(f.controller, live, cont)
            }
        }
        assertNull(f.record(id).threadId)
        assertTrue(f.record(id).needsName)
        assertEquals(StoredPendingRebind.STAGE_CONNECT_NEW, f.record(id).pendingRebind?.stage)
    }

    @Test fun switchingBackToConnectedWorkspaceSkipsDeferredReload() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace", "")
        val id = f.controller.state.value.selected!!.summary.id
        val genBefore = f.generation(id)

        f.controller.selectWorkspace("/workspace/project")
        f.controller.selectWorkspace("/workspace")
        assertEquals("/workspace", f.controller.state.value.selected!!.summary.cwd)
        assertEquals(genBefore, f.generation(id))
    }

    @Test fun pickWorkspaceWorksOnBlankConversationAndUpdatesBlankCwd() = Fixture().use { f ->
        assertNull(f.controller.state.value.selected)
        f.controller.pickWorkspace("/workspace")
        val browser = f.controller.state.value.fileBrowser
        assertNotNull(browser)
        assertTrue(browser!!.pickingDirectory)

        f.controller.selectWorkspace("/workspace/project/")
        assertNull(f.controller.state.value.fileBrowser)
        assertEquals("/workspace/project", f.controller.state.value.blank.cwd)
    }

    @Test fun openCodeApplyInitialConfigRetriesColdCatalogAndAppliesModelWithoutDefaultVariant() {
        val modelRequests = AtomicInteger(0)
        val postedModels = CopyOnWriteArrayList<JSONObject>()
        val postedAgents = CopyOnWriteArrayList<JSONObject>()
        var serverModel: JSONObject? = null
        var serverAgent: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            val bodyText = ex.requestBody.bufferedReader().use { it.readText() }
            var status = 200
            val response: String = when {
                method == "GET" && path == "/api/model" -> {
                    val attempt = modelRequests.incrementAndGet()
                    if (attempt == 1) {
                        """{"data":[]}"""
                    } else {
                        JSONObject().put(
                            "data",
                            JSONArray().put(
                                JSONObject()
                                    .put("providerID", "demo")
                                    .put("id", "fast")
                                    .put("name", "Fast")
                                    .put("enabled", true)
                                    .put("variants", JSONArray().put(JSONObject().put("id", "low")).put(JSONObject().put("id", "high"))),
                            ),
                        ).toString()
                    }
                }
                method == "GET" && path == "/api/agent" -> {
                    if (modelRequests.get() <= 1) {
                        """{"data":[]}"""
                    } else {
                        JSONObject().put(
                            "data",
                            JSONArray()
                                .put(JSONObject().put("id", "build").put("name", "Build").put("mode", "primary"))
                                .put(JSONObject().put("id", "plan").put("name", "Plan").put("mode", "primary")),
                        ).toString()
                    }
                }
                method == "POST" && path == "/api/session/ses_rebound/model" -> {
                    val parsed = JSONObject(bodyText)
                    postedModels.add(parsed)
                    serverModel = parsed.getJSONObject("model")
                    status = 204
                    ""
                }
                method == "POST" && path == "/api/session/ses_rebound/agent" -> {
                    val parsed = JSONObject(bodyText)
                    postedAgents.add(parsed)
                    serverAgent = parsed.getString("agent")
                    status = 204
                    ""
                }
                method == "GET" && path == "/api/session/ses_rebound" -> {
                    val data = JSONObject()
                        .put("id", "ses_rebound")
                        .put("location", JSONObject().put("directory", "/workspace/project"))
                    serverModel?.let { data.put("model", it) }
                    serverAgent?.let { data.put("agent", it) }
                    JSONObject().put("data", data).toString()
                }
                method == "GET" && path == "/api/session/active" -> """{"data":{}}"""
                else -> """{"data":[]}"""
            }
            val bytes = response.toByteArray()
            if (status == 204) {
                ex.sendResponseHeaders(204, -1)
            } else {
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(status, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
        val port = server.address.port
        val client = OpenCodeClient("http://127.0.0.1:$port", "secret-token")
        try {
            val app = RuntimeEnvironment.getApplication()
            val record = SessionRecord(
                id = "oc-rebind",
                title = "新建会话",
                environment = "ubuntu",
                cwd = "/workspace/project",
                model = "demo/fast",
                effort = "default",
                threadId = "ses_rebound",
                cli = "OpenCode",
            )
            var latestView: SessionView? = null
            val session = OpenCodeSession(
                record = record,
                runtime = AgentRuntime(app),
                persist = {},
                bindBrowser = { "" },
                changed = { view, _ -> latestView = view },
            )
            set(session, "client", client)
            val currentView = field(session, "view") as SessionView
            set(session, "view", currentView.copy(connected = true))

            runBlocking {
                session.applyInitialConfig("demo/fast", "default", "plan")
            }

            assertTrue(modelRequests.get() >= 2)
            assertEquals(1, postedModels.size)
            val sentModel = postedModels.single().getJSONObject("model")
            assertEquals("demo", sentModel.getString("providerID"))
            assertEquals("fast", sentModel.getString("id"))
            assertFalse(sentModel.has("variant"))
            assertEquals(1, postedAgents.size)
            assertEquals("plan", postedAgents.single().getString("agent"))
            assertEquals("plan", latestView?.permission)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test fun creationUnknownBlocksWorkspaceSelectionAndRebindEvenWhenFreshEmpty() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace", "")
        val id = f.controller.state.value.selected!!.summary.id
        f.record(id).creationUnknown = true
        f.publish()

        assertFalse(f.controller.state.value.selected!!.workspaceMutable)
        f.controller.selectWorkspace("/workspace/project")
        assertEquals("/workspace", f.record(id).cwd)
        assertTrue(f.record(id).creationUnknown)

        f.record(id).cwd = "/workspace/project"
        f.record(id).boundCwd = "/workspace"
        f.controller.draft("hello")
        f.controller.send()
        assertTrue(f.record(id).creationUnknown)
        assertEquals("hello", f.record(id).draft)
        assertNotNull(f.controller.state.value.selected!!.error)
    }

    @Test fun managedSendAfterWorkspaceSwitchRebindsAndBlocksLocalDispatchUntilConfirmed() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace", "")
        val id = f.controller.state.value.selected!!.summary.id
        f.record(id).threadId = "old-thread"
        f.record(id).boundCwd = "/workspace"
        val live = f.live(id)
        val currentView = field(live, "view") as SessionView
        set(live, "view", currentView.copy(connected = true, loading = false))
        set(live, "observing", true)
        f.publish()

        f.controller.selectWorkspace("/workspace/project")
        assertEquals("/workspace/project", f.record(id).cwd)
        assertEquals("/workspace", f.record(id).boundCwd)

        val canDispatchMethod = f.controller.javaClass.getDeclaredMethod("canDispatchLocal", live.javaClass).apply { isAccessible = true }
        assertFalse(canDispatchMethod.invoke(f.controller, live) as Boolean)

        val genBefore = f.generation(id)
        runBlocking {
            f.controller.manage(
                JSONObject()
                    .put("action", "send")
                    .put("requestId", "req-rebind-1")
                    .put("id", id)
                    .put("text", "run in B"),
            )
        }

        assertEquals("old-thread", f.record(id).threadId)
        assertEquals("/workspace", f.record(id).boundCwd)
        val rebind = f.record(id).pendingRebind
        assertNotNull(rebind)
        assertEquals(StoredPendingRebind.STAGE_DESTROY_OLD, rebind?.stage)
        assertEquals("/workspace/project", rebind?.targetCwd)
        assertEquals("old-thread", rebind?.previousThreadId)
        assertEquals("/workspace", rebind?.previousBoundCwd)
        assertEquals(genBefore + 1, f.generation(id))
        assertFalse(canDispatchMethod.invoke(f.controller, live) as Boolean)
    }

    @Test fun managedSendCrashBeforeRebindPersistsStageAndRecoversWithoutSendingToOldThread() {
        val app: Application = RuntimeEnvironment.getApplication()
        val id: String
        Fixture().use { f ->
            f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace", "")
            id = f.controller.state.value.selected!!.summary.id
            f.record(id).threadId = "old-thread"
            f.record(id).boundCwd = "/workspace"
            f.record(id).model = "gpt-5"
            val live = f.live(id)
            val currentView = field(live, "view") as SessionView
            set(live, "view", currentView.copy(connected = true, loading = false, planMode = true, planModeSupported = true))
            set(live, "observing", true)
            f.publish()

            f.controller.selectWorkspace("/workspace/project")
            runBlocking {
                f.controller.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-crash-win1")
                        .put("id", id)
                        .put("text", "must run in B with plan"),
                )
            }
            assertEquals(StoredPendingRebind.STAGE_DESTROY_OLD, f.record(id).pendingRebind?.stage)
            assertEquals(true, f.record(id).pendingRebind?.planMode)
        }

        val onDiskBeforeReload = SessionStore(app).load().single { it.id == id }
        assertEquals("old-thread", onDiskBeforeReload.threadId)
        assertEquals("/workspace", onDiskBeforeReload.boundCwd)
        assertEquals("/workspace/project", onDiskBeforeReload.cwd)
        assertEquals(StoredPendingRebind.STAGE_DESTROY_OLD, onDiskBeforeReload.pendingRebind?.stage)
        assertEquals(true, onDiskBeforeReload.pendingRebind?.planMode)
        assertEquals(1, onDiskBeforeReload.submissions.size)
        assertEquals("local", onDiskBeforeReload.submissions.single().state)
        assertTrue(SessionIdlePolicy.restoreObservation(onDiskBeforeReload, listOf("pending")))

        val reloaded = SessionController(app)
        (field(reloaded, "scope") as CoroutineScope).cancel()
        val paused = CoroutineScope(SupervisorJob() + Paused())
        set(reloaded, "scope", paused)
        try {
            val live = (field(reloaded, "sessions") as Map<*, *>)[id]!!
            val record = field(live, "record") as SessionRecord
            val canDispatch = reloaded.javaClass.getDeclaredMethod("canDispatchLocal", live.javaClass).apply { isAccessible = true }
            assertFalse(canDispatch.invoke(reloaded, live) as Boolean)
            assertNull(record.threadId)
            assertNull(record.boundCwd)
            assertEquals("/workspace/project", record.cwd)
            assertEquals(StoredPendingRebind.STAGE_CONNECT_NEW, record.pendingRebind?.stage)
            assertEquals(true, record.pendingRebind?.planMode)
            assertEquals("/workspace/project", effectiveConnectCwd(record))

            val retry = runBlocking {
                reloaded.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-crash-win1")
                        .put("id", id)
                        .put("text", "must run in B with plan"),
                )
            }
            assertEquals("pending", retry.getString("state"))
            assertEquals(1, record.submissions.size)
            assertFalse(canDispatch.invoke(reloaded, live) as Boolean)
        } finally {
            paused.cancel()
        }
    }

    @Test fun managedSendCrashAfterNewThreadCreatedBlocksDispatchUntilPlanConfirmedThenSendsOnce() {
        val app: Application = RuntimeEnvironment.getApplication()
        val id: String
        Fixture().use { f ->
            f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace", "")
            id = f.controller.state.value.selected!!.summary.id
            f.record(id).threadId = "old-thread"
            f.record(id).boundCwd = "/workspace"
            f.record(id).model = "gpt-5"
            val live = f.live(id)
            val currentView = field(live, "view") as SessionView
            set(live, "view", currentView.copy(connected = true, loading = false, planMode = true, planModeSupported = true))
            set(live, "observing", true)
            f.publish()

            f.controller.selectWorkspace("/workspace/project")
            runBlocking {
                f.controller.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-crash-win2")
                        .put("id", id)
                        .put("text", "plan only task"),
                )
            }
            val record = f.record(id)
            record.threadId = "new-thread-b"
            record.boundCwd = "/workspace/project"
            record.pendingRebind = record.pendingRebind!!.copy(stage = StoredPendingRebind.STAGE_APPLY_CONFIG)
            f.controller.javaClass.getDeclaredMethod("persist").apply { isAccessible = true }.invoke(f.controller)
        }

        val allowPlanUpdate = AtomicBoolean(false)
        val settingsUpdates = CopyOnWriteArrayList<JSONObject>()
        val dispatchedMessages = CopyOnWriteArrayList<JSONObject>()
        lateinit var reloaded: SessionController
        lateinit var live: Any
        val transport = object : CodexTransport {
            lateinit var receive: (String) -> Unit
            override fun connect(opened: () -> Unit, message: (String) -> Unit, failed: (Throwable) -> Unit) {
                receive = message
                opened()
            }
            override fun send(message: String): Boolean {
                val frame = JSONObject(message)
                val method = frame.optString("method")
                val reqId = frame.opt("id")
                when (method) {
                    "thread/settings/update" -> {
                        settingsUpdates += frame
                        if (!allowPlanUpdate.get()) {
                            receive(obj("id" to reqId, "error" to obj("code" to -32000, "message" to "plan unavailable")).toString())
                        } else {
                            val current = field(live, "view") as SessionView
                            set(live, "view", current.copy(planMode = true))
                            val waiter = field(live, "settingsWaiter") as? kotlinx.coroutines.CompletableDeferred<JSONObject>
                            receive(obj("id" to reqId, "result" to JSONObject()).toString())
                            waiter?.complete(JSONObject())
                        }
                    }
                    "thread/queue/add", "turn/steer" -> {
                        dispatchedMessages += frame
                        receive(obj("id" to reqId, "result" to JSONObject()).toString())
                    }
                    "thread/queue/list" -> {
                        receive(obj("id" to reqId, "result" to obj("submissions" to JSONArray())).toString())
                    }
                    else -> {
                        if (reqId != null) receive(obj("id" to reqId, "result" to JSONObject()).toString())
                    }
                }
                return true
            }
            override fun close() {}
        }

        reloaded = SessionController(app)
        (field(reloaded, "scope") as CoroutineScope).cancel()
        val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        set(reloaded, "scope", liveScope)
        val rpc = CodexRpc("unused", null, {}, {}, transport)
        try {
            runBlocking { rpc.connect() }
            live = (field(reloaded, "sessions") as Map<*, *>)[id]!!
            val record = field(live, "record") as SessionRecord
            assertEquals("new-thread-b", record.threadId)
            assertEquals("/workspace/project", record.boundCwd)
            assertEquals(StoredPendingRebind.STAGE_APPLY_CONFIG, record.pendingRebind?.stage)
            assertEquals(true, record.pendingRebind?.planMode)

            set(live, "rpc", rpc)
            set(live, "models", listOf(ModelOption("gpt-5", "GPT-5", listOf("high"))))
            set(live, "observing", true)
            set(
                live,
                "view",
                SessionView(
                    SessionSummary(id, record.title, record.environment, record.cwd, model = "gpt-5", threadId = "new-thread-b", cli = "Codex"),
                    connected = true,
                    loading = false,
                    planMode = false,
                    planModeSupported = true,
                ),
            )
            val publish = reloaded.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }
            publish.invoke(reloaded)

            val deadlineFail = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < deadlineFail && !(field(live, "rebindPaused") as Boolean)) {
                Thread.sleep(10)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
            assertTrue(field(live, "rebindPaused") as Boolean)
            assertEquals(1, settingsUpdates.size)
            assertEquals(0, dispatchedMessages.size)
            assertNotNull(record.pendingRebind)
            assertEquals(1, record.submissions.size)
            assertEquals("local", record.submissions.single().state)
            assertNotNull((field(live, "view") as SessionView).error)

            allowPlanUpdate.set(true)
            runBlocking {
                reloaded.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-crash-win2")
                        .put("id", id)
                        .put("text", "plan only task"),
                )
            }
            val deadlineOk = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadlineOk && (dispatchedMessages.isEmpty() || record.pendingRebind != null)) {
                Thread.sleep(10)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
            assertNull(record.pendingRebind)
            assertTrue((field(live, "view") as SessionView).planMode)
            assertEquals(2, settingsUpdates.size)
            assertEquals(1, dispatchedMessages.size)
            assertEquals("new-thread-b", dispatchedMessages.single().getJSONObject("params").getString("threadId"))
        } finally {
            liveScope.cancel()
            rpc.close()
        }
    }

    @Test fun bridgedRebindDestroyFailureRollsBackOldBindingAndPreservesMessage() {
        val destroyCount = AtomicInteger(0)
        val allowDestroy = AtomicBoolean(false)
        val sendCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when {
                path == "/health" -> {
                    val bytes = """{"protocol":1,"deliveryProtocol":2,"queueTakebackProtocol":1,"conditionalDestroyProtocol":1,"clis":["pi"],"carrierRevision":"cli-bridge-v123"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                path.endsWith("/destroy") -> {
                    destroyCount.incrementAndGet()
                    val status = if (allowDestroy.get()) 200 else 409
                    val body = if (allowDestroy.get()) """{"destroyed":true}""" else """{"error":"session busy"}"""
                    val bytes = body.toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(status, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                path.endsWith("/send") -> {
                    sendCount.incrementAndGet()
                    val bytes = """{"error":"unexpected"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(500, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                else -> {
                    val bytes = """{"error":"unexpected"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(404, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
            }
            ex.close()
        }
        server.start()
        try {
            Fixture().use { f ->
                f.controller.createCliSession("pi", "", f.controller.environment, "/workspace", "")
                val id = f.controller.state.value.selected!!.summary.id
                val record = f.record(id)
                record.threadId = "old-pi-thread"
                record.boundCwd = "/workspace"
                val live = f.live(id)
                val endpoint = RuntimeEndpoint("http://127.0.0.1:${server.address.port}", "secret-tok", record.environment)
                set(live, "endpoint", endpoint)
                set(live, "view", (field(live, "view") as SessionView).copy(connected = true, loading = false))
                set(live, "observing", true)
                f.publish()

                f.controller.selectWorkspace("/workspace/project")
                runBlocking {
                    f.controller.manage(
                        JSONObject()
                            .put("action", "send")
                            .put("requestId", "req-bridge-destroy-fail")
                            .put("id", id)
                            .put("text", "run in B"),
                    )
                }

                val prepare = f.controller.javaClass.getDeclaredMethod(
                    "preparePendingRebindBeforeConnect",
                    live.javaClass,
                    kotlin.coroutines.Continuation::class.java,
                ).apply { isAccessible = true }

                var failed = false
                runBlocking {
                    try {
                        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                            prepare.invoke(f.controller, live, cont)
                        }
                    } catch (_: Exception) {
                        failed = true
                    }
                }
                assertTrue(failed)
                assertEquals(1, destroyCount.get())
                assertEquals(0, sendCount.get())
                assertEquals("old-pi-thread", record.threadId)
                assertEquals("/workspace", record.boundCwd)
                assertEquals(StoredPendingRebind.STAGE_DESTROY_OLD, record.pendingRebind?.stage)
                assertTrue(field(live, "rebindPaused") as Boolean)
                assertEquals(1, record.submissions.size)
                assertEquals("local", record.submissions.single().state)

                allowDestroy.set(true)
                runBlocking {
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                        prepare.invoke(f.controller, live, cont)
                    }
                }
                assertEquals(2, destroyCount.get())
                assertNull(record.threadId)
                assertNull(record.boundCwd)
                assertEquals(StoredPendingRebind.STAGE_CONNECT_NEW, record.pendingRebind?.stage)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun bridgedRebindRefusesDestroyAgainstOlderBridgeWithoutSendingDestroyWhileArchiveStillWorks() {
        val healthCount = AtomicInteger(0)
        val destroyCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            when {
                path == "/health" -> {
                    healthCount.incrementAndGet()
                    val bytes = """{"protocol":1,"deliveryProtocol":2,"queueTakebackProtocol":1,"clis":["pi"],"carrierRevision":"cli-bridge-v120"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                path.endsWith("/destroy") -> {
                    destroyCount.incrementAndGet()
                    val bytes = """{"destroyed":true}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                else -> {
                    val bytes = """{"error":"unexpected"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(404, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
            }
            ex.close()
        }
        server.start()
        try {
            Fixture().use { f ->
                f.controller.createCliSession("pi", "", f.controller.environment, "/workspace", "")
                val id = f.controller.state.value.selected!!.summary.id
                val record = f.record(id)
                record.threadId = "old-pi-thread"
                record.boundCwd = "/workspace"
                val live = f.live(id)
                val endpoint = RuntimeEndpoint("http://127.0.0.1:${server.address.port}", "secret-tok", record.environment)
                set(live, "endpoint", endpoint)
                set(live, "view", (field(live, "view") as SessionView).copy(connected = true, loading = false))
                set(live, "observing", true)
                f.publish()

                f.controller.selectWorkspace("/workspace/project")
                runBlocking {
                    f.controller.manage(
                        JSONObject()
                            .put("action", "send")
                            .put("requestId", "req-old-bridge-block")
                            .put("id", id)
                            .put("text", "run safely"),
                    )
                }

                val prepare = f.controller.javaClass.getDeclaredMethod(
                    "preparePendingRebindBeforeConnect",
                    live.javaClass,
                    kotlin.coroutines.Continuation::class.java,
                ).apply { isAccessible = true }

                var failure: Throwable? = null
                runBlocking {
                    try {
                        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                            prepare.invoke(f.controller, live, cont)
                        }
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        failure = e.targetException
                    } catch (e: Throwable) {
                        failure = e
                    }
                }
                assertTrue(failure is io.github.modao7067.luma.gui.runtime.NativeCliRuntimePolicy.CarrierUpdateRequired)
                assertEquals(1, healthCount.get())
                assertEquals(0, destroyCount.get())
                assertEquals("old-pi-thread", record.threadId)
                assertEquals("/workspace", record.boundCwd)
                assertEquals(StoredPendingRebind.STAGE_DESTROY_OLD, record.pendingRebind?.stage)
                assertTrue(field(live, "rebindPaused") as Boolean)
                assertTrue((field(live, "view") as SessionView).cliServiceUpdateRequired)
                assertEquals(1, record.submissions.size)
                assertEquals("local", record.submissions.single().state)

                runBlocking {
                    AgentRuntime(RuntimeEnvironment.getApplication()).destroyBridgedSessionIfRunning(
                        "pi",
                        record.environment,
                        id,
                        endpoint,
                        deleteState = true,
                        requireConfirmed = false,
                    )
                }
                assertEquals(1, destroyCount.get())
                assertTrue(field(live, "rebindAwaitingCarrierUpdate") as Boolean)

                val newHealth = AtomicInteger(0)
                val newDestroyBodies = java.util.Collections.synchronizedList(mutableListOf<String>())
                val upgraded = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
                upgraded.createContext("/") { ex ->
                    val path = ex.requestURI.path
                    val (status, bytes) = when {
                        path == "/health" -> { newHealth.incrementAndGet(); 200 to """{"protocol":1,"deliveryProtocol":2,"queueTakebackProtocol":1,"conditionalDestroyProtocol":1,"clis":["pi"],"carrierRevision":"cli-bridge-v123"}""".toByteArray() }
                        path.endsWith("/destroy") -> { newDestroyBodies.add(ex.requestBody.readBytes().decodeToString()); 200 to """{"destroyed":true}""".toByteArray() }
                        else -> 404 to """{"error":"unexpected"}""".toByteArray()
                    }
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(status, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                    ex.close()
                }
                upgraded.start()
                try {
                    assertTrue(upgraded.address.port != server.address.port)
                    val restarted = RuntimeEndpoint("http://127.0.0.1:${upgraded.address.port}", "secret-tok", record.environment)
                    f.controller.javaClass.getDeclaredMethod("adoptRestartedBridgeEndpoint", live.javaClass, RuntimeEndpoint::class.java)
                        .apply { isAccessible = true }
                        .invoke(f.controller, live, restarted)
                    assertEquals(restarted, field(live, "endpoint"))
                    assertFalse(field(live, "rebindPaused") as Boolean)
                    assertFalse(field(live, "rebindAwaitingCarrierUpdate") as Boolean)

                    runBlocking {
                        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                            prepare.invoke(f.controller, live, cont)
                        }
                    }
                    assertEquals(1, healthCount.get())
                    assertEquals(1, destroyCount.get())
                    assertEquals(1, newHealth.get())
                    assertEquals(1, newDestroyBodies.size)
                    val body = JSONObject(newDestroyBodies.single())
                    assertEquals("old-pi-thread", body.getString("expectedNativeId"))
                    assertEquals("/workspace", body.getString("expectedCwd"))
                    assertEquals(StoredPendingRebind.STAGE_CONNECT_NEW, record.pendingRebind?.stage)
                    assertEquals(1, record.submissions.size)
                    assertEquals("local", record.submissions.single().state)
                } finally {
                    upgraded.stop(0)
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun openCodeApplyInitialConfigFailsWhenTargetAgentMissingOrRejected() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var rejectAgent = false
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            var status = 200
            val response = when {
                method == "GET" && path == "/api/model" -> """{"data":[]}"""
                method == "GET" && path == "/api/agent" -> {
                    if (rejectAgent) {
                        JSONObject().put(
                            "data",
                            JSONArray()
                                .put(JSONObject().put("id", "build").put("name", "Build").put("mode", "primary"))
                                .put(JSONObject().put("id", "plan").put("name", "Plan").put("mode", "primary")),
                        ).toString()
                    } else {
                        JSONObject().put(
                            "data",
                            JSONArray().put(JSONObject().put("id", "build").put("name", "Build").put("mode", "primary")),
                        ).toString()
                    }
                }
                method == "POST" && path == "/api/session/ses_missing/agent" -> {
                    status = 403
                    """{"error":"forbidden"}"""
                }
                else -> """{"data":{}}"""
            }
            val bytes = response.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        server.start()
        val client = OpenCodeClient("http://127.0.0.1:${server.address.port}", "secret-token")
        try {
            val app = RuntimeEnvironment.getApplication()
            val record = SessionRecord(
                id = "oc-missing",
                title = "新建会话",
                environment = "ubuntu",
                cwd = "/workspace/project",
                threadId = "ses_missing",
                cli = "OpenCode",
            )
            val session = OpenCodeSession(
                record = record,
                runtime = AgentRuntime(app),
                persist = {},
                bindBrowser = { "" },
                changed = { _, _ -> },
            )
            set(session, "client", client)
            val currentView = field(session, "view") as SessionView
            set(session, "view", currentView.copy(connected = true))

            var missingThrew = false
            runBlocking {
                try {
                    session.applyInitialConfig("", "", "plan")
                } catch (_: IllegalStateException) {
                    missingThrew = true
                }
            }
            assertTrue(missingThrew)

            rejectAgent = true
            set(session, "view", currentView.copy(connected = true, permissions = emptyList(), permission = "build"))
            set(session, "nativeAgents", JSONArray())
            var rejectedThrew = false
            runBlocking {
                try {
                    session.applyInitialConfig("", "", "plan")
                } catch (_: Exception) {
                    rejectedThrew = true
                }
            }
            assertTrue(rejectedThrew)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test fun codexConfigRestoreFailureKeepsDraftAndBlocksAutoFirstSend() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace", "")
        val id = f.controller.state.value.selected!!.summary.id
        f.record(id).threadId = "th-new"
        f.record(id).boundCwd = "/workspace/project"
        f.record(id).cwd = "/workspace/project"
        f.record(id).draft = "keep this draft"
        val live = f.live(id)
        val view = field(live, "view") as SessionView
        set(live, "view", view.copy(connected = true, loading = false, permission = "default", permissions = listOf(RequestChoice("default", "Default")), planModeSupported = false))
        set(live, "observing", true)
        val missingPermConfig = StoredPendingRebind(
            targetCwd = "/workspace/project",
            stage = StoredPendingRebind.STAGE_APPLY_CONFIG,
            permission = "strict-plan",
            planMode = true,
        )

        val applyMethod = f.controller.javaClass.getDeclaredMethod("applyPendingWorkspaceConfig", live.javaClass, StoredPendingRebind::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
        set(live, "rpc", CodexRpc("ws://127.0.0.1:1", null, onEvent = {}, onDisconnect = {}))

        var failed = false
        runBlocking {
            try {
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                    applyMethod.invoke(f.controller, live, missingPermConfig, cont)
                }
            } catch (_: Exception) {
                failed = true
            }
        }
        assertTrue(failed)
        assertEquals("keep this draft", f.record(id).draft)
    }

    @Test fun managedSendRejectsWhenWorkspaceChangesDuringReserveDurable() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace/a", "")
        val id = f.controller.state.value.selected!!.summary.id
        f.record(id).threadId = "old-thread"
        f.record(id).boundCwd = "/workspace/a"
        val live = f.live(id)
        val baseView = field(live, "view") as SessionView
        set(live, "view", baseView.copy(connected = true, loading = false))
        set(live, "observing", true)
        f.publish()

        var hook: (() -> Unit)? = null
        f.controller.ioDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val pending = hook
                if (pending != null) {
                    hook = null
                    pending()
                }
                block.run()
            }
        }

        hook = { f.controller.selectWorkspace("/workspace/b") }
        var abRejected = false
        runBlocking {
            try {
                f.controller.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-race-ab")
                        .put("id", id)
                        .put("text", "send during a to b"),
                )
            } catch (_: IllegalStateException) {
                abRejected = true
            }
        }
        assertTrue(abRejected)
        assertEquals("/workspace/b", f.record(id).cwd)
        assertEquals("/workspace/a", f.record(id).boundCwd)
        assertNull(f.record(id).pendingRebind)
        assertTrue(f.record(id).submissions.isEmpty())
        val abStatus = runBlocking {
            f.controller.manage(JSONObject().put("action", "status").put("requestId", "req-race-ab"))
        }
        assertEquals("rejected", abStatus.getString("state"))

        hook = { f.controller.selectWorkspace("/workspace/c") }
        var bcRejected = false
        runBlocking {
            try {
                f.controller.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-race-bc")
                        .put("id", id)
                        .put("text", "send during b to c"),
                )
            } catch (_: IllegalStateException) {
                bcRejected = true
            }
        }
        assertTrue(bcRejected)
        assertEquals("/workspace/c", f.record(id).cwd)
        assertEquals("/workspace/a", f.record(id).boundCwd)
        assertNull(f.record(id).pendingRebind)
        assertTrue(f.record(id).submissions.isEmpty())
        val bcStatus = runBlocking {
            f.controller.manage(JSONObject().put("action", "status").put("requestId", "req-race-bc"))
        }
        assertEquals("rejected", bcStatus.getString("state"))
    }

    @Test fun managedSendRejectsWhenPlanModeChangesDuringReserveDurableAndBlocksStaleQueuedPlanDispatch() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace/a", "")
        val id = f.controller.state.value.selected!!.summary.id
        f.record(id).threadId = "old-thread"
        f.record(id).boundCwd = "/workspace/a"
        val live = f.live(id)
        val baseView = field(live, "view") as SessionView
        set(live, "view", baseView.copy(connected = true, loading = false, planModeSupported = true, planMode = false))
        set(live, "observing", true)
        f.publish()

        var hook: (() -> Unit)? = null
        f.controller.ioDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val pending = hook
                if (pending != null) {
                    hook = null
                    pending()
                }
                block.run()
            }
        }

        f.controller.selectWorkspace("/workspace/b")
        hook = {
            val cur = field(live, "view") as SessionView
            set(live, "view", cur.copy(planMode = true))
        }
        var rebindPlanRejected = false
        runBlocking {
            try {
                f.controller.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-race-plan-rebind")
                        .put("id", id)
                        .put("text", "rebind during plan toggle"),
                )
            } catch (_: IllegalStateException) {
                rebindPlanRejected = true
            }
        }
        assertTrue(rebindPlanRejected)
        assertTrue((field(live, "view") as SessionView).planMode)
        assertNull(f.record(id).pendingRebind)
        assertTrue(f.record(id).submissions.isEmpty())
        val rebindPlanStatus = runBlocking {
            f.controller.manage(JSONObject().put("action", "status").put("requestId", "req-race-plan-rebind"))
        }
        assertEquals("rejected", rebindPlanStatus.getString("state"))

        f.controller.selectWorkspace("/workspace/a")
        hook = {
            val cur = field(live, "view") as SessionView
            set(live, "view", cur.copy(planMode = false))
        }
        var localPlanRejected = false
        runBlocking {
            try {
                f.controller.manage(
                    JSONObject()
                        .put("action", "send")
                        .put("requestId", "req-race-plan-local")
                        .put("id", id)
                        .put("text", "send during plan off"),
                )
            } catch (_: IllegalStateException) {
                localPlanRejected = true
            }
        }
        assertTrue(localPlanRejected)
        assertFalse((field(live, "view") as SessionView).planMode)
        assertTrue(f.record(id).submissions.isEmpty())
        val localPlanStatus = runBlocking {
            f.controller.manage(JSONObject().put("action", "status").put("requestId", "req-race-plan-local"))
        }
        assertEquals("rejected", localPlanStatus.getString("state"))

        set(live, "view", (field(live, "view") as SessionView).copy(connected = false, loading = true, planMode = true))
        runBlocking {
            f.controller.manage(
                JSONObject()
                    .put("action", "send")
                    .put("requestId", "req-queued-plan-drift")
                    .put("id", id)
                    .put("text", "queued while plan on"),
            )
        }
        assertEquals(1, f.record(id).submissions.size)
        assertEquals("true", f.record(id).submissions.single().settings["planMode"])

        val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            set(f.controller, "scope", liveScope)
            set(live, "connectJob", null)
            set(live, "view", (field(live, "view") as SessionView).copy(connected = true, loading = false, planMode = false))
            f.publish()
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline && f.record(id).submissions.single().state == "local") {
                Thread.sleep(10)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals("rejected", f.record(id).submissions.single().state)
            assertNotNull((field(live, "view") as SessionView).error)
        } finally {
            liveScope.cancel()
        }
    }

    @Test fun retrySameRequestIdResumesPausedConnectNewFailureButBlocksCreationUnknown() = Fixture().use { f ->
        f.controller.createCliSession("Codex", "", f.controller.environment, "/workspace/a", "")
        val id = f.controller.state.value.selected!!.summary.id
        f.record(id).threadId = "old-thread"
        f.record(id).boundCwd = "/workspace/a"
        val live = f.live(id)
        val baseView = field(live, "view") as SessionView
        set(live, "view", baseView.copy(connected = true, loading = false))
        set(live, "observing", true)
        f.publish()

        f.controller.selectWorkspace("/workspace/b")
        val req = JSONObject()
            .put("action", "send")
            .put("requestId", "req-connect-new-retry")
            .put("id", id)
            .put("text", "retry once")
        runBlocking { f.controller.manage(req) }

        f.record(id).threadId = null
        f.record(id).boundCwd = null
        f.record(id).pendingRebind = f.record(id).pendingRebind!!.copy(stage = StoredPendingRebind.STAGE_CONNECT_NEW)
        set(live, "observing", true)
        set(live, "rebindPaused", false)
        set(live, "connectJob", null)
        set(live, "view", (field(live, "view") as SessionView).copy(connected = false, loading = false, error = "service unavailable"))
        f.publish()
        assertTrue(field(live, "rebindPaused") as Boolean)

        val genBeforeRetry = f.generation(id)
        val retryReply = runBlocking { f.controller.manage(req) }
        assertEquals("pending", retryReply.getString("state"))
        assertEquals(genBeforeRetry + 1, f.generation(id))
        assertFalse(field(live, "rebindPaused") as Boolean)
        assertEquals(1, f.record(id).submissions.size)

        f.record(id).creationUnknown = true
        set(live, "rebindPaused", true)
        val genBeforeBlocked = f.generation(id)
        runBlocking { f.controller.manage(req) }
        assertEquals(genBeforeBlocked, f.generation(id))
        assertTrue(field(live, "rebindPaused") as Boolean)
        assertEquals(1, f.record(id).submissions.size)
    }

    @Test fun openCodeApplyInitialConfigRequiresServerConfirmedAgentInsteadOfUiDefault() {
        val postedAgents = CopyOnWriteArrayList<JSONObject>()
        var serverAgent: String? = null
        var echoPostedAgent = true
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            val bodyText = ex.requestBody.bufferedReader().use { it.readText() }
            var status = 200
            val response = when {
                method == "GET" && path == "/api/model" -> """{"data":[]}"""
                method == "GET" && path == "/api/agent" -> JSONObject().put(
                    "data",
                    JSONArray()
                        .put(JSONObject().put("id", "build").put("name", "Build").put("mode", "primary"))
                        .put(JSONObject().put("id", "plan").put("name", "Plan").put("mode", "primary")),
                ).toString()
                method == "POST" && path == "/api/session/ses_agent_confirm/agent" -> {
                    val parsed = JSONObject(bodyText)
                    postedAgents.add(parsed)
                    if (echoPostedAgent) serverAgent = parsed.getString("agent")
                    status = 204
                    ""
                }
                method == "GET" && path == "/api/session/ses_agent_confirm" -> {
                    val data = JSONObject()
                        .put("id", "ses_agent_confirm")
                        .put("location", JSONObject().put("directory", "/workspace/project"))
                    serverAgent?.let { data.put("agent", it) }
                    JSONObject().put("data", data).toString()
                }
                method == "GET" && path == "/api/session/active" -> """{"data":{}}"""
                else -> """{"data":[]}"""
            }
            val bytes = response.toByteArray()
            if (status == 204) {
                ex.sendResponseHeaders(204, -1)
            } else {
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(status, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
        val client = OpenCodeClient("http://127.0.0.1:${server.address.port}", "secret-token")
        try {
            val app = RuntimeEnvironment.getApplication()
            val record = SessionRecord(
                id = "oc-agent-confirm",
                title = "新建会话",
                environment = "ubuntu",
                cwd = "/workspace/project",
                threadId = "ses_agent_confirm",
                cli = "OpenCode",
            )
            val session = OpenCodeSession(
                record = record,
                runtime = AgentRuntime(app),
                persist = {},
                bindBrowser = { "" },
                changed = { _, _ -> },
            )
            set(session, "client", client)
            val currentView = field(session, "view") as SessionView
            set(session, "view", currentView.copy(connected = true, permission = "build"))

            runBlocking { session.applyInitialConfig("", "", "build") }
            assertEquals(1, postedAgents.size)
            assertEquals("build", postedAgents.single().getString("agent"))

            postedAgents.clear()
            serverAgent = null
            echoPostedAgent = false
            set(session, "nativeSession", JSONObject())
            var unconfirmedThrew = false
            runBlocking {
                try {
                    session.applyInitialConfig("", "", "build")
                } catch (_: IllegalStateException) {
                    unconfirmedThrew = true
                }
            }
            assertTrue(unconfirmedThrew)
            assertEquals(1, postedAgents.size)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    companion object {
        private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
        private fun set(owner: Any, name: String, value: Any?) {
            owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
        }
    }
}
