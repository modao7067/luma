package io.github.modao7067.luma.gui.session

import android.content.Context
import io.github.modao7067.luma.gui.agent.obj
import io.github.modao7067.luma.gui.agent.stringOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal const val STARTUP_RESTORE_FAILURE_THRESHOLD = 2

internal data class StartupRestoreState(
    val environment: String = "",
    val sessionId: String? = null,
    val consecutiveFailures: Int = 0,
    val inFlight: Boolean = false,
)

internal data class StartupRestoreDecision(
    val selectedId: String?,
    val fallbackSessionId: String?,
    val priorFailures: Int,
    val armed: Boolean,
)

internal class StartupRestoreGuard(private val file: File) {
    constructor(context: Context) : this(File(context.filesDir, "startup-restore-guard.json"))

    private val backupFile get() = File("${file.path}.bak")
    private val tempFile get() = File("${file.path}.tmp")

    fun load(): StartupRestoreState {
        val candidates = listOf(file, backupFile)
        for (candidate in candidates) {
            if (!candidate.isFile) continue
            try {
                val root = JSONObject(candidate.readText(Charsets.UTF_8))
                return StartupRestoreState(
                    environment = root.optString("environment"),
                    sessionId = root.stringOrNull("sessionId")?.takeIf { it.isNotBlank() },
                    consecutiveFailures = root.optInt("consecutiveFailures", 0).coerceAtLeast(0),
                    inFlight = root.optBoolean("inFlight", false),
                )
            } catch (_: Exception) {
            }
        }
        return StartupRestoreState()
    }

    fun clear() {
        runCatching {
            file.delete()
            backupFile.delete()
            tempFile.delete()
        }
    }

    fun saveSync(state: StartupRestoreState) {
        if (state.sessionId.isNullOrBlank() || (state.consecutiveFailures <= 0 && !state.inFlight)) {
            clear()
            return
        }
        runCatching {
            file.parentFile?.mkdirs()
            val bytes = obj(
                "environment" to state.environment,
                "sessionId" to state.sessionId,
                "consecutiveFailures" to state.consecutiveFailures.coerceAtLeast(0),
                "inFlight" to state.inFlight,
            ).toString().toByteArray(Charsets.UTF_8)
            val tmp = tempFile
            FileOutputStream(tmp).use { stream ->
                stream.write(bytes)
                stream.flush()
                runCatching { stream.fd.sync() }
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            backupFile.delete()
        }
    }

    fun evaluateStartup(
        environment: String,
        candidateId: String?,
        armImmediately: Boolean,
        threshold: Int = STARTUP_RESTORE_FAILURE_THRESHOLD,
    ): StartupRestoreDecision {
        val current = load()
        if (candidateId == null) {
            if (current.sessionId != null) clear()
            return StartupRestoreDecision(selectedId = null, fallbackSessionId = null, priorFailures = 0, armed = false)
        }
        val sameTarget = current.environment == environment && current.sessionId == candidateId
        val priorFailures = if (sameTarget) current.consecutiveFailures + (if (current.inFlight) 1 else 0) else 0
        if (priorFailures >= threshold) {
            clear()
            return StartupRestoreDecision(
                selectedId = null,
                fallbackSessionId = candidateId,
                priorFailures = priorFailures,
                armed = false,
            )
        }
        if (armImmediately) {
            saveSync(
                StartupRestoreState(
                    environment = environment,
                    sessionId = candidateId,
                    consecutiveFailures = priorFailures,
                    inFlight = true,
                ),
            )
            return StartupRestoreDecision(
                selectedId = candidateId,
                fallbackSessionId = null,
                priorFailures = priorFailures,
                armed = true,
            )
        }
        if (!sameTarget && current.sessionId != null) {
            clear()
        } else if (current.inFlight) {
            saveSync(
                StartupRestoreState(
                    environment = environment,
                    sessionId = candidateId,
                    consecutiveFailures = priorFailures,
                    inFlight = false,
                ),
            )
        }
        return StartupRestoreDecision(
            selectedId = candidateId,
            fallbackSessionId = null,
            priorFailures = priorFailures,
            armed = false,
        )
    }

    fun armAttempt(environment: String, sessionId: String, priorFailures: Int) {
        saveSync(
            StartupRestoreState(
                environment = environment,
                sessionId = sessionId,
                consecutiveFailures = priorFailures.coerceAtLeast(0),
                inFlight = true,
            ),
        )
    }

    fun disarmInFlight(environment: String, sessionId: String) {
        val current = load()
        if (current.environment != environment || current.sessionId != sessionId) return
        if (current.consecutiveFailures <= 0) {
            clear()
        } else if (current.inFlight) {
            saveSync(current.copy(inFlight = false))
        }
    }

    fun markRendered(environment: String, sessionId: String) {
        val current = load()
        if (current.environment == environment && current.sessionId == sessionId) {
            clear()
        }
    }
}
