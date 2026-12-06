package io.github.modao7067.luma.gui.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SessionOutboxStoreTest {
    @Test fun explicitCarrierReplacementKeepsUncertainIdentityAcrossAppReload() {
        val record = SessionRecord("local", "Title", "noroot", "/work", cli = "Grok Build", draft = "unsent")
        record.submissions += StoredSubmission("old-write", "may have reached native", state = "unknown")
        record.receiptRecoveryRequired += "old-write"
        val restored = decodeSessionIndex(JSONObject(encodeSessionIndex(listOf(record)).toString())).single()
        assertEquals(setOf("old-write"), restored.receiptRecoveryRequired)
        assertEquals("unknown", restored.submissions.single().state)
        assertEquals("unsent", restored.draft)
    }
    @Test fun allPendingPayloadsSurviveReloadWithoutNativeHistory() {
        val r = SessionRecord("local", "Title", "noroot", "/work", threadId = "native", draft = "你好",
            images = mutableListOf(StoredImage("image", "content://private/image", "/image", "image")),
            cli = "DeepSeek Harness", skills = mutableListOf(DraftSkill("skill", "Skill", "/skill")))
        SubmissionLedger.begin(r, "submission", 100)
        val json = encodeSessionIndex(listOf(r)); val restored = decodeSessionIndex(JSONObject(json.toString())).single()
        assertEquals("local", restored.id); assertEquals("native", restored.threadId)
        assertEquals("", restored.draft); assertEquals("你好", restored.submissionText)
        assertEquals(0L, restored.submissionDeadlineMs); assertTrue(SubmissionLedger.pending(restored))
        assertFalse(SubmissionLedger.expire(restored, 30_099)); assertFalse(SubmissionLedger.expire(restored, 30_100))
        assertEquals("", restored.draft); assertEquals(listOf("image"), restored.submissions.single().images.map { it.id })
        assertEquals(listOf("skill"), restored.submissions.single().skills.map { it.id })
        assertFalse(json.toString().contains("messages")); assertFalse(json.toString().contains("deliveryResults"))
    }
    @Test fun legacyUnknownInputIsKeptUntilRealConfirmation() {
        val legacy = JSONObject("""{"version":1,"sessions":[{"id":"local","title":"Old","environment":"noroot","cwd":"/work","draft":"old","submissionId":"submission","submissionText":"old","submissionImages":[],"images":[]}]}""")
        val r = decodeSessionIndex(legacy).single()
        assertTrue(r.receiptRecoveryRequired.isEmpty())
        assertTrue(SubmissionLedger.uncertain(r)); assertEquals("old", r.draft); assertEquals("", r.submissionRecovery)
        SubmissionLedger.accepted(r); assertEquals("old", r.draft); assertNull(r.submissionId)
    }
    @Test fun newerIndexVersionCannotBeSilentlyReinterpreted() {
        assertThrows(IllegalArgumentException::class.java) { decodeSessionIndex(JSONObject("""{"version":2,"sessions":[]}""")) }
    }

    @Test fun coalescedDurableWritersBothReceiveBatchFailureAndLaterSuccessDoesNotHideEarlierFailure() {
        val dir = File(System.getProperty("java.io.tmpdir"), "luma-store-test-${System.nanoTime()}").apply { mkdirs() }
        val file = File(dir, "sessions.json")
        val calls = AtomicInteger(0)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val store = SessionStore(file) { _, _ ->
            val n = calls.incrementAndGet()
            if (n == 1) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                throw IOException("first batch failed")
            }
        }
        val r1 = SessionRecord("s1", "One", "noroot", "/work")
        val r2 = SessionRecord("s2", "Two", "noroot", "/work")
        val firstErr = AtomicReference<Throwable?>()
        val t1 = Thread {
            try { store.saveDurable(listOf(r1)) } catch (t: Throwable) { firstErr.set(t) }
        }
        try {
            t1.start()
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val secondErr = AtomicReference<Throwable?>()
            val thirdErr = AtomicReference<Throwable?>()
            val t2 = Thread {
                try { store.saveDurable(listOf(r1, r2)) } catch (t: Throwable) { secondErr.set(t) }
            }
            val t3 = Thread {
                try { store.saveDurable(listOf(r1, r2)) } catch (t: Throwable) { thirdErr.set(t) }
            }
            t2.start()
            t3.start()
            Thread.sleep(50)
            releaseFirst.countDown()
            t1.join(5000)
            t2.join(5000)
            t3.join(5000)
            assertTrue(firstErr.get() is IOException)
            assertNull(secondErr.get())
            assertNull(thirdErr.get())

            val calls2 = AtomicInteger(0)
            val gateEntered = CountDownLatch(1)
            val gateRelease = CountDownLatch(1)
            val file2 = File(dir, "sessions-coalesced-fail.json")
            val store2 = SessionStore(file2) { _, _ ->
                val n = calls2.incrementAndGet()
                if (n == 1) {
                    gateEntered.countDown()
                    gateRelease.await(5, TimeUnit.SECONDS)
                } else {
                    throw IOException("coalesced batch failed")
                }
            }
            val lead = Thread { store2.saveDurable(listOf(r1)) }
            val coalErr1 = AtomicReference<Throwable?>()
            val coalErr2 = AtomicReference<Throwable?>()
            val c1 = Thread { try { store2.saveDurable(listOf(r1, r2)) } catch (t: Throwable) { coalErr1.set(t) } }
            val c2 = Thread { try { store2.saveDurable(listOf(r2)) } catch (t: Throwable) { coalErr2.set(t) } }
            try {
                lead.start()
                assertTrue(gateEntered.await(5, TimeUnit.SECONDS))
                c1.start()
                c2.start()
                Thread.sleep(60)
                gateRelease.countDown()
                lead.join(5000)
                c1.join(5000)
                c2.join(5000)
                assertTrue(coalErr1.get() is IOException)
                assertTrue(coalErr2.get() is IOException)
            } finally {
                gateRelease.countDown()
                file2.delete()
            }
        } finally {
            releaseFirst.countDown()
            file.delete()
            dir.delete()
        }
    }

    @Test fun commandStoreUpdateDurableFailureDoesNotClobberNewerState() = runBlocking {
        val dir = File(System.getProperty("java.io.tmpdir"), "luma-cmd-test-${System.nanoTime()}").apply { mkdirs() }
        val file = File(dir, "commands.json")
        val calls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = SessionCommandStore(file, reader = { null }, writer = { _, _ ->
            if (calls.incrementAndGet() == 2) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                throw IOException("disk error")
            }
        })
        try {
            val req = JSONObject("""{"action":"send","requestId":"req-1","id":"s1","text":"hi"}""")
            val entry = store.reserveDurable(req, "s1", "sub-1", Dispatchers.IO)
            val err = AtomicReference<Throwable?>()
            val job = launch(Dispatchers.Default) {
                try { store.updateDurable(entry, "pending", dispatcher = Dispatchers.IO) }
                catch (t: Throwable) { err.set(t) }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            entry.state = "accepted"
            release.countDown()
            job.join()
            assertTrue(err.get() is IOException)
            assertEquals("accepted", entry.state)
        } finally {
            release.countDown()
            file.delete()
            dir.delete()
        }
    }
}
