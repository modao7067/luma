package io.github.modao7067.luma.gui.session

import android.app.Application
import io.github.modao7067.luma.gui.agent.NativeCliClient
import io.github.modao7067.luma.gui.agent.obj
import io.github.modao7067.luma.gui.runtime.AgentRuntime
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class NativeDeliveryReconcileTest {
    private class Fixture(reliable: Boolean = true) {
        val record = SessionRecord("local", "Title", "root", "/work", threadId = "native", cli = "Qoder CLI", draft = "first")
        var saves = 0
        val adapter = NativeCliSession(record, AgentRuntime(RuntimeEnvironment.getApplication()), { saves++ }, { error("No browser bind") }, { _, _ -> }, {})
        init {
            SubmissionLedger.begin(record, "one")
            adapter.javaClass.getDeclaredField("reliableDelivery").apply { isAccessible = true }.set(adapter, reliable)
        }
        fun apply(revision: Int, deliveries: JSONObject = JSONObject(), receipts: JSONObject = JSONObject(), queue: JSONArray = JSONArray(), host: JSONArray = JSONArray()) {
            val value = obj("revision" to revision, "connected" to true, "nativeId" to "native", "model" to "fixture", "deliveries" to deliveries,
                "receipts" to receipts, "queue" to queue, "hostQueue" to host)
            adapter.javaClass.getDeclaredMethod("apply", JSONObject::class.java).apply { isAccessible = true }.invoke(adapter, value)
        }
    }
    @Test fun onlyDurableProtocolAbsenceProvesSafeSameIdReadmission() {
        val f = Fixture(); SubmissionLedger.state(f.record, "one", "unknown")
        f.apply(1)
        assertEquals("local", f.record.submissions.single().state)
        assertEquals("one", f.record.submissions.single().id); assertEquals("first", f.record.submissions.single().text)
        assertTrue(f.saves > 0)
        val legacy = Fixture(false); SubmissionLedger.state(legacy.record, "one", "unknown"); legacy.apply(1)
        assertEquals("unknown", legacy.record.submissions.single().state)
    }
    @Test fun CrossedBoundaryUnknownCannotBeReplayedAndLateAckCannotEraseAnotherDraft() {
        val f = Fixture(); f.record.draft = "new draft"; f.record.draftRevision++
        f.apply(1, obj("one" to obj("state" to "unknown")), obj("one" to "unknown"))
        assertEquals("unknown", f.record.submissions.single().state)
        f.apply(3, obj("one" to obj("state" to "accepted")), obj("one" to "accepted"))
        f.apply(2, obj("one" to obj("state" to "queued")))
        f.apply(4, obj("one" to obj("state" to "unknown")), obj("one" to "unknown"))
        assertEquals("accepted", f.record.submissions.single().state); assertEquals("new draft", f.record.draft)
    }
    @Test fun NativeQueueOwnershipIsPersistentButHostQueueDoesNotHideLaterUnknown() {
        val queued = JSONArray().put(obj("id" to "queue-id", "text" to "first", "clientUserMessageId" to "one"))
        val native = Fixture(); native.apply(1, receipts = obj("one" to "accepted"), queue = queued)
        assertTrue(native.record.submissions.single().nativeQueued); assertTrue(native.saves > 0)
        val host = Fixture(); queued.getJSONObject(0).put("hostOwned", true)
        host.apply(1, obj("one" to obj("state" to "queued")), host = queued)
        assertFalse(host.record.submissions.single().nativeQueued)
        host.apply(2, obj("one" to obj("state" to "unknown")), obj("one" to "unknown"))
        assertEquals("pending", SubmissionLedger.messages(host.record, emptyList()).single().delivery)
    }
    @Test fun dismissedBridgeErrorStaysHiddenAcrossIdenticalSnapshotsAndTransientTimeoutIsSuppressedWhenConnected() {
        val record = SessionRecord("local", "Title", "root", "/work", threadId = "native", cli = "Kimi Code")
        var latestView: SessionView? = null
        val adapter = NativeCliSession(record, AgentRuntime(RuntimeEnvironment.getApplication()), {}, { error("No browser bind") }, { v, _ -> latestView = v }, {})
        val apply = adapter.javaClass.getDeclaredMethod("apply", JSONObject::class.java).apply { isAccessible = true }
        try {
            apply.invoke(adapter, obj("revision" to 1, "connected" to true, "nativeId" to "native", "model" to "kimi", "error" to "timed out"))
            assertNull(latestView?.error)
            apply.invoke(adapter, obj("revision" to 2, "connected" to true, "nativeId" to "native", "model" to "kimi", "error" to "Real bridge error"))
            assertEquals("Real bridge error", latestView?.error)
            adapter.dismissError()
            assertNull(latestView?.error)
            apply.invoke(adapter, obj("revision" to 3, "connected" to true, "nativeId" to "native", "model" to "kimi", "error" to "Real bridge error"))
            assertNull(latestView?.error)
            apply.invoke(adapter, obj("revision" to 4, "connected" to true, "nativeId" to "native", "model" to "kimi", "error" to "New distinct error"))
            assertEquals("New distinct error", latestView?.error)
        } finally {
            adapter.close()
        }
    }
    @Test fun refreshDashboardSwallowsTransientTimeoutWhenConnectedAndTriggersPullLatest() {
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val closed = AtomicBoolean(false)
        val refreshHits = AtomicInteger(0)
        val pullHits = AtomicInteger(0)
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
                        val isRefresh = first.startsWith("POST") && first.contains("/refresh")
                        val status = if (isRefresh) {
                            refreshHits.incrementAndGet()
                            "500 Internal Server Error"
                        } else {
                            pullHits.incrementAndGet()
                            "200 OK"
                        }
                        val body = if (isRefresh) """{"message":"timed out","rejected":false}"""
                        else """{"unchanged":true,"revision":1}"""
                        val bytes = body.toByteArray()
                        val out = socket.getOutputStream()
                        out.write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(bytes)
                        out.flush()
                    }
                } catch (_: Exception) {
                    if (closed.get()) break
                }
            }
        }.apply { isDaemon = true; start() }
        val record = SessionRecord("local-refresh", "Title", "root", "/work", threadId = "native", cli = "Kimi Code")
        var latestView: SessionView? = null
        val adapter = NativeCliSession(record, AgentRuntime(RuntimeEnvironment.getApplication()), {}, { error("No browser bind") }, { v, _ -> latestView = v }, {})
        val api = NativeCliClient("http://127.0.0.1:${listener.localPort}", "public-fixture")
        try {
            adapter.javaClass.getDeclaredField("api").apply { isAccessible = true }.set(adapter, api)
            adapter.javaClass.getDeclaredMethod("apply", JSONObject::class.java).apply { isAccessible = true }.invoke(
                adapter,
                obj("revision" to 1, "connected" to true, "nativeId" to "native", "model" to "kimi"),
            )
            adapter.refreshDashboard()
            val deadline = System.nanoTime() + 5_000_000_000L
            while ((refreshHits.get() == 0 || pullHits.get() == 0) && System.nanoTime() < deadline) {
                Thread.sleep(15)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            }
            assertEquals(1, refreshHits.get())
            assertTrue(pullHits.get() >= 1)
            assertNull(latestView?.error)
        } finally {
            adapter.close()
            api.close()
            closed.set(true)
            listener.close()
            server.join(1500)
        }
    }
}
