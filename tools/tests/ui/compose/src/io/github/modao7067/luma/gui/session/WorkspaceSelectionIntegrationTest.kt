package io.github.modao7067.luma.gui.session

import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.github.modao7067.luma.gui.agent.OpenCodeClient
import io.github.modao7067.luma.gui.runtime.AgentRuntime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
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
        assertNull(f.record(id).threadId)
        assertTrue(f.record(id).needsName)
        assertEquals(genBefore + 1, f.generation(id))
        assertEquals(listOf("/workspace/project"), f.controller.state.value.recentWorkspaces)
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

    companion object {
        private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
        private fun set(owner: Any, name: String, value: Any) {
            owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
        }
    }
}
