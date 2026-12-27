package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.ManagedTerminalRequest
import io.github.modao7067.luma.gui.runtime.AgentRuntime
import io.github.modao7067.luma.gui.session.FilePreview
import io.github.modao7067.luma.gui.session.FilePreviewKind
import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.root.ManagedTerminalRequest as RootManagedTerminalRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DotsPreviewPolicyTest {
    private fun validDotsPreview(
        source: String = "/project/demo.dots.py",
        cwd: String? = "/project",
        kind: FilePreviewKind = FilePreviewKind.TEXT,
        loading: Boolean = false,
        error: String? = null,
        truncated: Boolean = false,
        diffOverlay: String? = null,
    ): FilePreview = FilePreview(
        path = source.substringAfterLast('/'),
        text = "import lumadots\nlumadots.run(lambda s, t: s.clear())\n",
        loading = loading,
        cwd = cwd,
        sourceResource = MediaResource(source, cwd = cwd),
        kind = kind,
        error = error,
        truncated = truncated,
        diffOverlay = diffOverlay,
    )

    @Test
    fun enablesRunOnlyForCompleteLocalDotsPyFiles() {
        assertTrue(filePreviewCanRunDots(validDotsPreview()))
        assertTrue(filePreviewCanRunDots(validDotsPreview(source = "/project/Sub/TOY.DOTS.PY")))
        assertTrue(filePreviewCanRunDots(validDotsPreview(source = "relative/toy.dots.py", cwd = "/project")))
    }

    @Test
    fun rejectsNonDotsPyDiffTruncatedRemoteAndInvalidStates() {
        assertFalse(filePreviewCanRunDots(validDotsPreview(source = "/project/plain.py")))
        assertFalse(filePreviewCanRunDots(validDotsPreview(source = "/project/demo.dots.py.bak")))
        assertFalse(filePreviewCanRunDots(validDotsPreview(loading = true)))
        assertFalse(filePreviewCanRunDots(validDotsPreview(error = "read failed")))
        assertFalse(filePreviewCanRunDots(validDotsPreview(truncated = true)))
        assertFalse(filePreviewCanRunDots(validDotsPreview(kind = FilePreviewKind.DIFF)))
        assertFalse(filePreviewCanRunDots(validDotsPreview(kind = FilePreviewKind.MARKDOWN)))
        assertFalse(filePreviewCanRunDots(validDotsPreview(kind = FilePreviewKind.MEDIA)))
        assertFalse(filePreviewCanRunDots(validDotsPreview(diffOverlay = "@@ -1 +1 @@\n+x")))
        assertFalse(filePreviewCanRunDots(validDotsPreview(source = "https://example.test/toy.dots.py")))
        assertFalse(filePreviewCanRunDots(validDotsPreview(source = "data:text/plain;base64,QQ==")))
        assertFalse(filePreviewCanRunDots(validDotsPreview(source = "content://other/toy.dots.py")))
        assertFalse(filePreviewCanRunDots(validDotsPreview(cwd = null)))
        assertFalse(filePreviewCanRunDots(validDotsPreview(cwd = "relative")))
        assertFalse(filePreviewCanRunDots(validDotsPreview().copy(sourceResource = null)))
    }

    @Test
    fun managedTerminalRequestSupportsDedicatedProgramModeDistinctFromSessionMode() {
        val raw = JSONObject()
            .put("environment", "noroot")
            .put("windowId", "0123456789abcdef0123456789abcdef")
            .put("title", "Dots · demo.dots.py")
            .put("cwd", "/project")
            .put("script", "/bin/bash --login -c 'echo ok'")
            .put("terminalMode", "program")
            .toString()
        val req = ManagedTerminalRequest.restore(raw, "noroot")
        assertNotNull(req)
        assertTrue(req!!.isProgramTerminal())
        assertTrue(req.isDedicatedTerminal())
        assertFalse(req.isSessionTerminal())
        assertFalse(req.isOrdinaryTerminal())
        assertEquals("program", req.terminalMode)
        val roundTrip = ManagedTerminalRequest.restore(req.save(), "noroot")
        assertEquals("program", roundTrip!!.terminalMode)

        val rootRaw = JSONObject()
            .put("environment", "root")
            .put("windowId", "fedcba9876543210fedcba9876543210")
            .put("title", "Dots · demo.dots.py")
            .put("cwd", "/project")
            .put("script", "/bin/bash --login -c 'echo ok'")
            .put("terminalMode", "program")
            .toString()
        val rootReq = RootManagedTerminalRequest.restore(rootRaw, "root")
        assertNotNull(rootReq)
        assertTrue(rootReq!!.isProgramTerminal())
        assertTrue(rootReq.isDedicatedTerminal())
        assertFalse(rootReq.isSessionTerminal())
    }

    @Test
    fun sha256HexMatchesStandardDigest() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            AgentRuntime.sha256Hex(ByteArray(0)),
        )
    }
}
