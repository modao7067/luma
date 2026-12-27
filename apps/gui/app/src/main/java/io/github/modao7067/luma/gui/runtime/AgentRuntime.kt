package io.github.modao7067.luma.gui.runtime
import io.github.modao7067.luma.gui.diag.LumaDiag

import io.github.modao7067.luma.gui.i18n.tr

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import io.github.modao7067.luma.gui.i18n.LumaI18n
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class RuntimeEndpoint(
    val url: String,
    val authToken: String?,
    val environment: String,
    val externalSocket: String? = null,
    val initialHealth: JSONObject? = null,
) {
    override fun toString() = "RuntimeEndpoint(environment=$environment, url=$url)"
}
data class RuntimeFile(val name: String, val path: String, val directory: Boolean, val size: Long? = null, val modified: Long? = null)

class AgentRuntime(context: Context) {
    private val app = context.applicationContext
    private val safeNativeId = Regex("[A-Za-z0-9_-]{1,128}")
    suspend fun connect(environment: String): RuntimeEndpoint = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        serviceLockFor(environment, "codex").withLock {
            val directory = privateDirectory(environment)
            val tokenFile = File(directory, "capability-token")
            if (!tokenFile.exists()) writePrivate(tokenFile, randomToken())
            val token = tokenFile.readText().trim()
            if (usesRootExecution(environment) && token.isNotEmpty()) {
                val candidates = if (environment == "root" && !io.github.modao7067.luma.gui.GuiProduct.isRoot) {
                    listOf("server.json")
                } else {
                    listOf("codex.json", "server.json")
                }
                for (stateName in candidates) {
                    val cachedUrl = readSavedLoopbackUrl(File(directory, stateName), "ws://127.0.0.1:") ?: continue
                    val warmOk = try {
                        currentCoroutineContext().ensureActive()
                        verifyAuthenticatedUpgrade(cachedUrl, token, 1_500)
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (warmOk) {
                        writeEndpointIfChanged(File(directory, "endpoint.json"), cachedUrl)
                        return@withLock RuntimeEndpoint(cachedUrl, token, environment)
                    }
                }
            }
            val url = if (environment == "root" && io.github.modao7067.luma.gui.GuiProduct.isRoot) {
                rootService(environment, "codex", listOf("codex", "app-server", "--listen", "{url}", "--ws-auth", "capability-token", "--ws-token-file", hostPath(tokenFile)), "/readyz")
            } else if (environment == "root") {
                val script = File(directory, "app-server.py")
                writePrivate(script, RuntimeScripts.rootServer)
                for (name in listOf("server.lock", "server.log")) {
                    val file = File(directory, name)
                    if (!file.exists()) writePrivate(file, "")
                }
                JSONObject(rootExecute(listOf("/usr/bin/python3", "-I", hostPath(script), hostPath(directory)))).getString("url")
            } else if (usesRootExecution(environment)) {
                rootService(environment, "codex", listOf("codex", "app-server", "--listen", "{url}", "--ws-auth", "capability-token", "--ws-token-file", runtimePath(environment, "capability-token")), "/readyz")
            } else {
                NoRootRuntime.connect(app, guestPath(environment, "capability-token"))
            }
            verifyAuthenticatedUpgrade(url, token)
            writeEndpointIfChanged(File(directory, "endpoint.json"), url)
            RuntimeEndpoint(url, token, environment)
        }
    }

    fun externalCodex(environment: String, socket: String): RuntimeEndpoint {
        check(io.github.modao7067.luma.gui.GuiProduct.isRoot && environment == "root") { tr("外部 Codex 接入已不再支持", "External Codex attachment is no longer supported") }
        ExternalCodexPolicy.validateSocket(socket)
        return RuntimeEndpoint("unix://$socket", null, environment, externalSocket = socket)
    }

    suspend fun recoverExternalCodex(environment: String, socket: String) = withContext(Dispatchers.IO) {
        externalCodex(environment, socket)
        serviceLockFor(environment, "codex").withLock {
            rootExecute(listOf("/usr/bin/python3", "-I", "-c", RuntimeScripts.externalCodexRecovery, socket))
        }
    }

    fun codexTransport(endpoint: RuntimeEndpoint): io.github.modao7067.luma.gui.agent.CodexTransport? = endpoint.externalSocket?.let { socket ->
        check(io.github.modao7067.luma.gui.GuiProduct.isRoot && endpoint.environment == "root") { tr("外部 Codex 接入已不再支持", "External Codex attachment is no longer supported") }
        ExternalCodexPolicy.validateSocket(socket)
        val logFile = File(privateDirectory("root"), "external-codex.log")
        val log = io.github.modao7067.luma.gui.agent.CodexProxyLog(logFile)
        io.github.modao7067.luma.gui.agent.CodexProcessTransport(
            start = { ProcessBuilder(ExternalCodexPolicy.proxyCommand(app, socket)).start() },
            diagnostic = { event ->
                try { log.append(event); Os.chmod(logFile.absolutePath, 0x180) }
                catch (error: Exception) { android.util.Log.e("LumaExternalCodex", "无法写入外部 Codex 私有诊断", error) }
            })
    }

    fun recordOpenCodeDelivery(environment: String, event: String) {
        val fields = LinkedHashMap<String, Any?>()
        fields["site"] = "AgentRuntime.recordOpenCodeDelivery"
        fields["mode"] = if (environment == "root") "root" else "noroot"
        fields["source"] = "live"
        if (event.startsWith("event=admission-unknown")) {
            fields["result"] = "unknown"
            fields["reason"] = "unknown"
            LumaDiag.emit("traces", "delivery.admission_unknown", fields)
        } else {
            fields["result"] = "other"
            LumaDiag.emit("traces", "delivery.event", fields)
        }
    }

    suspend fun connectOpenCode(environment: String = io.github.modao7067.luma.gui.GuiProduct.environment): RuntimeEndpoint = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        serviceLockFor(environment, "opencode").withLock {
            val directory = privateDirectory(environment)
            val passwordFile = File(directory, "opencode-password")
            if (!passwordFile.exists()) writePrivate(passwordFile, randomToken())
            val password = passwordFile.readText().trim()
            if (usesRootExecution(environment) && password.isNotEmpty()) {
                val cachedUrl = readSavedLoopbackUrl(File(directory, "opencode.json"), "http://127.0.0.1:")
                if (cachedUrl != null) {
                    val info = try {
                        val client = io.github.modao7067.luma.gui.agent.OpenCodeClient(cachedUrl, password)
                        try { client.probe("/api/info", 1_500L) } finally { client.close() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (info != null && info.optString("version").removePrefix("v").startsWith("2.")) {
                        return@withLock RuntimeEndpoint(cachedUrl, password, environment)
                    }
                }
            }
            val launcherFile = File(directory, "opencode-launch.py")
            val launcherContent = RuntimeScripts.openCodeServer.replace("/opt/luma/agent/skills", skillsPath(environment))
            if (!launcherFile.isFile || runCatching { launcherFile.readText() }.getOrNull() != launcherContent) {
                writePrivate(launcherFile, launcherContent)
            }
            val url = if (usesRootExecution(environment)) rootService(environment, "opencode", listOf("/usr/bin/python3", runtimePath(environment, "opencode-launch.py"), "{port}", runtimePath(environment, "opencode-password")), "/api/info")
                else NoRootRuntime.connectOpenCode(app, runtimePath(environment, "opencode-password"), runtimePath(environment, "opencode-launch.py"))
            val endpoint = RuntimeEndpoint(url, password, environment)
            val client = io.github.modao7067.luma.gui.agent.OpenCodeClient(endpoint.url, endpoint.authToken!!)
            val info = try { client.probe("/api/info", 5_000L) } finally { client.close() }
            check(info.getString("version").removePrefix("v").startsWith("2.")) { tr("当前适配需要 OpenCode 2.x 原生 API", "OpenCode 2.x native API is required") }
            endpoint
        }
    }

    suspend fun stopIdleOpenCode(environment: String = io.github.modao7067.luma.gui.GuiProduct.environment, lastEndpoint: RuntimeEndpoint? = null) = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        serviceLockFor(environment, "opencode").withLock {
            if (usesRootExecution(environment)) {
                val directory = privateDirectory(environment)
                if (!File(directory, "opencode.json").isFile) return@withLock
                val script = File(directory, "opencode-idle-stop.py")
                writePrivate(script, RuntimeScripts.openCodeIdleStop)
                try {
                    rootExecute(listOf("/usr/bin/python3", "-I", runtimePath(environment, "opencode-idle-stop.py"), runtimeBasePath(environment)))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            } else {
                val passwordFile = File(privateDirectory(environment), "opencode-password")
                val token = lastEndpoint?.authToken ?: runCatching { passwordFile.readText().trim() }.getOrNull()
                if (lastEndpoint != null && !token.isNullOrEmpty()) {
                    val active = runCatching {
                        val client = io.github.modao7067.luma.gui.agent.OpenCodeClient(lastEndpoint.url, token)
                        try { client.probe("/api/session/active", 2_500L).optJSONObject("data")?.length() ?: -1 }
                        finally { client.close() }
                    }.onFailure { if (it is CancellationException) throw it }.getOrDefault(-1)
                    if (active != 0) return@withLock
                }
                runCatching { NoRootRuntime.stopOpenCodeIfIdle(app) }
            }
        }
    }

    suspend fun stopIdleCodex(environment: String = io.github.modao7067.luma.gui.GuiProduct.environment) = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        serviceLockFor(environment, "codex").withLock {
            if (usesRootExecution(environment)) {
                val directory = privateDirectory(environment)
                if (!File(directory, "codex.json").isFile && !File(directory, "server.json").isFile) return@withLock
                val script = File(directory, "codex-idle-stop.py")
                writePrivate(script, RuntimeScripts.codexIdleStop)
                try {
                    rootExecute(listOf("/usr/bin/python3", "-I", runtimePath(environment, "codex-idle-stop.py"), runtimeBasePath(environment)))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            } else {
                runCatching { NoRootRuntime.stopCodexIfIdle(app) }
            }
        }
    }

    private fun resolveExistingBridgeEndpoint(cli: String, environment: String, known: RuntimeEndpoint?): RuntimeEndpoint? {
        if (known?.authToken != null) return known
        if (!usesRootExecution(environment)) return null
        val directory = privateDirectory(environment)
        val token = runCatching { File(directory, "cli-bridge-token").readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val stateFile = File(directory, "${NativeCliRuntimePolicy.task(cli)}.json")
        val url = runCatching { JSONObject(stateFile.readText()).optString("url") }.getOrNull()?.takeIf { it.startsWith("http://127.0.0.1:") } ?: return null
        return RuntimeEndpoint(url, token, environment)
    }

    suspend fun releaseBridgedSessionIfRunning(
        cli: String,
        environment: String,
        sessionId: String,
        nativeId: String?,
        nativeProtocol: String?,
        known: RuntimeEndpoint?,
    ) = withContext(Dispatchers.IO) {
        if (nativeId.isNullOrBlank()) return@withContext
        val target = resolveExistingBridgeEndpoint(cli, environment, known) ?: return@withContext
        val client = io.github.modao7067.luma.gui.agent.NativeCliClient(target.url, target.authToken!!)
        try {
            val payload = JSONObject().put("nativeId", nativeId)
            if (nativeProtocol != null) payload.put("nativeProtocol", nativeProtocol)
            runCatching { client.call("/sessions/$sessionId/release", payload) }
        } finally {
            client.close()
        }
    }

    suspend fun destroyBridgedSessionIfRunning(
        cli: String,
        environment: String,
        sessionId: String,
        known: RuntimeEndpoint?,
        deleteState: Boolean = true,
        requireConfirmed: Boolean = false,
        expectedThreadId: String? = null,
        expectedCwd: String? = null,
    ) = withContext(Dispatchers.IO) {
        var freshHealth: JSONObject? = null
        val target = if (!requireConfirmed) {
            resolveExistingBridgeEndpoint(cli, environment, known) ?: return@withContext
        } else if (known?.authToken != null) {
            known
        } else {
            val saved = resolveExistingBridgeEndpoint(cli, environment, null)
            val probed = if (saved != null) probeNativeCliHealthFast(saved.url, checkNotNull(saved.authToken)) else null
            if (saved != null && probed != null) {
                freshHealth = probed
                saved
            } else {
                val directory = privateDirectory(environment)
                val sessionsDir = File(directory, "cli-sessions")
                val hasDiskState = File(sessionsDir, "$sessionId.json").exists() ||
                    File(sessionsDir, "$sessionId.native").exists()
                val hasTaskState = File(directory, "${NativeCliRuntimePolicy.task(cli)}.json").exists()
                if (!hasDiskState && !hasTaskState && expectedThreadId.isNullOrBlank()) {
                    return@withContext
                }
                connectNativeCli(cli, environment).also { freshHealth = it.initialHealth }
            }
        }
        val client = io.github.modao7067.luma.gui.agent.NativeCliClient(target.url, target.authToken!!)
        try {
            val payload = JSONObject().put("deleteState", deleteState)
            if (requireConfirmed) {
                val health = freshHealth ?: client.call("/health")
                NativeCliRuntimePolicy.requireConditionalDestroy(health)
                payload.put("expectedNativeId", expectedThreadId ?: JSONObject.NULL)
                if (!expectedCwd.isNullOrBlank()) payload.put("expectedCwd", expectedCwd)
                payload.put("rejectCreationUnknown", true)
                val reply = client.call("/sessions/$sessionId/destroy", payload)
                check(reply.optBoolean("destroyed")) {
                    tr("旧 CLI 会话销毁未确认，已保留原绑定", "Previous CLI session destroy was not confirmed; kept original binding")
                }
            } else {
                runCatching { client.call("/sessions/$sessionId/destroy", payload) }
            }
        } finally {
            client.close()
        }
    }

    suspend fun connectNativeCli(cli: String = "pi", environment: String = io.github.modao7067.luma.gui.GuiProduct.environment): RuntimeEndpoint = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        serviceLockFor(environment, NativeCliRuntimePolicy.task(cli)).withLock { connectNativeCliLocked(cli, environment) }
    }

    suspend fun prewarmAntigravity(environment: String, cwd: String, skipPermissions: Boolean?, replace: Boolean) = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        if (!usesRootExecution(environment) && !NoRootRuntime.isReady(app)) return@withContext
        val endpoint = connectNativeCli("Antigravity", environment)
        val client = io.github.modao7067.luma.gui.agent.NativeCliClient(endpoint.url, checkNotNull(endpoint.authToken))
        try {
            val payload = JSONObject().put("cli", "Antigravity").put("cwd", cwd).put("replace", replace)
            if (skipPermissions != null) payload.put("skipPermissions", skipPermissions)
            client.call("/prewarm", payload)
        } finally {
            client.close()
        }
    }

    suspend fun restartNativeCliBridge(cli: String, environment: String, confirmed: Boolean): RuntimeEndpoint {
        NativeCliRuntimePolicy.requireRestartConsent(cli, confirmed)
        validateEnvironment(environment)
        val task = NativeCliRuntimePolicy.task(cli)
        return withContext(Dispatchers.IO) {
            serviceLockFor(environment, task).withLock {
                val startedNs = System.nanoTime()
                val base = LinkedHashMap<String, Any?>()
                base["site"] = "AgentRuntime.restartNativeCliBridge"
                base["mode"] = if (environment == "root") "root" else "noroot"
                base["revision"] = NativeCliRuntimePolicy.revision
                base["source"] = "live"
                LumaDiag.emit("runtime", "bridge.restart.begin", base, urgent = true)
                try {
                    prepareNativeCliAssets(environment)
                    val directory = privateDirectory(environment)
                    if (usesRootExecution(environment)) {
                        val script = File(directory, "cli-bridge-stop.py")
                        writePrivate(script, RuntimeScripts.cliBridgeStop)
                        rootExecute(listOf("/usr/bin/python3", "-I", runtimePath(environment, "cli-bridge-stop.py"), runtimeBasePath(environment), task, "confirmed"))
                    } else NoRootRuntime.stopNativeCli(app, task)
                    prunedRevisions.remove("${directory.absolutePath}:${NativeCliRuntimePolicy.revision}")
                    val endpoint = connectNativeCliLocked(cli, environment, allowFastPath = false)
                    val done = LinkedHashMap<String, Any?>(base)
                    done["result"] = "ok"
                    done["durationMs"] = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                    LumaDiag.emit("runtime", "bridge.restart.end", done, urgent = true)
                    endpoint
                } catch (e: Throwable) {
                    val failed = LinkedHashMap<String, Any?>(base)
                    failed["result"] = "error"
                    failed["errorType"] = io.github.modao7067.luma.gui.diag.DiagSanitizer.errorTypeOf(e)
                    failed["durationMs"] = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                    LumaDiag.emit("runtime", "bridge.restart.end", failed, urgent = true)
                    throw e
                }
            }
        }
    }

    private fun prepareNativeCliAssets(environment: String) {
        synchronized(nativeAssetsLock) {
            val startedNs = System.nanoTime()
            val directory = privateDirectory(environment)
            val token = File(directory, "cli-bridge-token")
            if (!token.exists()) writePrivate(token, randomToken())
            val revision = NativeCliRuntimePolicy.revision
            val code = File(directory, revision)
            var staged = false
            if (!code.isDirectory) {
                staged = true
                val staging = File(directory, "$revision-${UUID.randomUUID()}").apply { mkdirs(); Os.chmod(absolutePath, 0x1C0) }
                fun copyAssets(asset: String, target: File) {
                    val children = app.assets.list(asset).orEmpty()
                    if (children.isEmpty()) {
                        app.assets.open(asset).use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                        Os.chmod(target.absolutePath, 0x180)
                    } else {
                        target.mkdirs(); Os.chmod(target.absolutePath, 0x1C0)
                        children.filterNot { it == "__pycache__" }.forEach { copyAssets("$asset/$it", File(target, it)) }
                    }
                }
                copyAssets("cli_bridge", staging)
                check(staging.renameTo(code)) { tr("无法发布 CLI 运行文件", "Failed to publish CLI runtime files") }
            }
            if (prunedRevisions.add("${directory.absolutePath}:$revision")) {
                pruneOldBridgeRevisions(directory, revision)
            }
            val fields = LinkedHashMap<String, Any?>()
            fields["site"] = "AgentRuntime.prepareNativeCliAssets"
            fields["mode"] = if (environment == "root") "root" else "noroot"
            fields["revision"] = revision
            fields["result"] = if (staged) "ok" else "other"
            fields["durationMs"] = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            fields["source"] = "live"
            LumaDiag.emit("runtime", "assets.stage", fields, urgent = staged)
        }
    }

    internal fun pruneOldBridgeRevisions(directory: File, currentRevision: String) {
        pruneOldBridgeRevisions(directory, app.cacheDir, currentRevision)
    }

    private suspend fun connectNativeCliLocked(cli: String, environment: String, allowFastPath: Boolean = true): RuntimeEndpoint {
        prepareNativeCliAssets(environment)
        val directory = privateDirectory(environment)
        val token = File(directory, "cli-bridge-token").readText().trim()
        val task = NativeCliRuntimePolicy.task(cli)
        if (allowFastPath && usesRootExecution(environment) && token.isNotEmpty()) {
            val cachedUrl = readSavedLoopbackUrl(File(directory, "$task.json"), "http://127.0.0.1:")
            if (cachedUrl != null) {
                val health = probeNativeCliHealthFast(cachedUrl, token)
                if (health != null && runCatching { NativeCliRuntimePolicy.acceptHealth(cli, health) }.isSuccess) {
                    LumaDiag.recordBridgeHealth(health, null, cachedUrl, token)
                    return RuntimeEndpoint(cachedUrl, token, environment, initialHealth = health)
                }
            }
        }
        val revision = NativeCliRuntimePolicy.revision
        val launcher = runtimePath(environment, "$revision/main.py")
        val secret = runtimePath(environment, "cli-bridge-token")
        val sessions = runtimePath(environment, "cli-sessions")
        val url = if (usesRootExecution(environment)) rootService(environment, task, listOf("/usr/bin/python3", "-I", "-B", launcher, "{port}", secret, sessions), "/health")
            else NoRootRuntime.connectNativeCli(app, launcher, secret, sessions, task)
        val client = io.github.modao7067.luma.gui.agent.NativeCliClient(url, token)
        val health = try {
            client.call("/health").also { NativeCliRuntimePolicy.acceptHealth(cli, it) }
        } finally { client.close() }
        LumaDiag.recordBridgeHealth(health, null, url, token)
        return RuntimeEndpoint(url, token, environment, initialHealth = health)
    }

    suspend fun importImage(environment: String, source: Uri): String = withContext(Dispatchers.IO) {
        try {
            validateEnvironment(environment)
            val mime = app.contentResolver.getType(source) ?: throw IOException(tr("无法识别图片类型", "Unrecognized image type"))
            if (!mime.startsWith("image/")) throw IOException(tr("附件不是图片", "Attachment is not an image"))
            val extension = when (mime) {
                "image/png" -> "png"; "image/jpeg" -> "jpg"; "image/webp" -> "webp"
                "image/gif" -> "gif"; else -> throw IOException(tr("请选择 PNG、JPEG、WebP 或 GIF 图片", "Please choose a PNG, JPEG, WebP, or GIF image"))
            }
            val folder = File(privateDirectory(environment), "attachments").apply { mkdirs(); Os.chmod(absolutePath, 0x1C0) }
            val file = File(folder, "${UUID.randomUUID()}.$extension")
            try {
                app.contentResolver.openInputStream(source)?.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(8192); var bytes = 0L
                        while (true) {
                            val n = input.read(buffer); if (n < 0) break
                            bytes += n
                            if (bytes > 20L * 1024 * 1024) throw IOException(tr("图片超过 20 MiB，请缩小后再发送", "Image exceeds 20 MiB; resize it before sending"))
                            output.write(buffer, 0, n)
                        }
                        if (bytes == 0L) throw IOException(tr("图片为空", "Image is empty"))
                    }
                } ?: throw IOException(tr("无法读取所选图片，请重新选择", "Unable to read selected image; please select it again"))
                Os.chmod(file.absolutePath, 0x180)
                if (environment == "root") hostPath(file) else guestPath(environment, "attachments/${file.name}")
            } catch (error: Exception) { file.delete(); throw error }
        } finally {
            io.github.modao7067.luma.gui.camera.PhotoCaptureStore(app).importFinished(source)
        }
    }

    fun imagePreviewUri(environment: String, cliPath: String): String? {
        if (environment != "root" && environment != "noroot") return null
        val directory = File(app.filesDir, "${io.github.modao7067.luma.gui.GuiProduct.agentRuntimePath(environment)}/attachments")
        val prefix = if (environment == "root") hostPath(directory) + "/" else guestPath(environment, "attachments/")
        if (!cliPath.startsWith(prefix)) return null
        val name = cliPath.removePrefix(prefix)
        if (!name.matches(Regex("[a-fA-F0-9-]{36}\\.(png|jpg|webp|gif)"))) return null
        val file = File(directory, name)
        return if (file.isFile && file.canonicalFile.parentFile == directory.canonicalFile) Uri.fromFile(file).toString() else null
    }

    internal fun importedImageFile(environment: String, source: String): File? =
        resolveManagedRuntimeFile(app.filesDir, environment, source)

    internal fun managedSkillEntry(environment: String, path: String): Pair<File, String>? {
        if (environment != "root" && environment != "noroot") return null
        val skillsDir = File(app.filesDir, "${io.github.modao7067.luma.gui.GuiProduct.agentRuntimePath(environment)}/skills")
        val prefix = if (environment == "root") hostPath(skillsDir) else guestPath(environment, "skills")
        if (path != prefix && !path.startsWith("$prefix/")) return null
        val rel = path.removePrefix(prefix).trimStart('/')
        val target = if (rel.isEmpty()) skillsDir else File(skillsDir, rel)
        val canonicalBase = skillsDir.canonicalFile
        val canonicalTarget = target.canonicalFile
        val basePath = canonicalBase.path
        val targetPath = canonicalTarget.path
        if (targetPath != basePath && !targetPath.startsWith("$basePath/")) return null
        if (!canonicalTarget.canRead()) return null
        val logicalPath = if (rel.isEmpty()) prefix else "$prefix/" + targetPath.removePrefix(basePath).trimStart('/')
        return canonicalTarget to logicalPath
    }

    internal fun managedRootProtectedTarget(environment: String, source: String): ManagedProtectedTarget? =
        resolveManagedRootProtectedTarget(app.filesDir, environment, source, usesRootExecution(environment))

    internal fun managedRootProtectedPath(environment: String, source: String): String? =
        resolveManagedRootProtectedPath(app.filesDir, environment, source, usesRootExecution(environment))

    internal fun copyMediaFile(environment: String, path: String, destination: File, limit: Long) {
        validateEnvironment(environment); validatePath(path)
        importedImageFile(environment, path)?.let { local ->
            local.inputStream().use { MediaByteReader.copy(it, destination, limit) }
            return
        }
        val usesRoot = usesRootExecution(environment)
        resolveManagedRootProtectedTarget(app.filesDir, environment, path, usesRoot)?.let { target ->
            io.github.modao7067.luma.root.GuiRuntimeBridge.copyFile(app, target.guestPath, destination, limit, target.allowedPrefix)
            return
        }
        val normalized = File(path).toPath().normalize().toString()
        resolveSharedStorageTarget(environment, normalized, usesRoot)?.let { target ->
            if (usesRoot) io.github.modao7067.luma.root.GuiRuntimeBridge.copyFile(app, target.guestPath, destination, limit, target.allowedPrefix)
            else NoRootRuntime.copyFile(app, target.guestPath, destination, limit)
            return
        }
        if (MediaSourcePolicy.isForbiddenGuestPath(normalized)) throw IOException(tr("不允许读取系统伪文件系统路径", "Reading system pseudo-filesystem paths is not allowed"))
        if (usesRoot) io.github.modao7067.luma.root.GuiRuntimeBridge.copyFile(app, normalized, destination, limit)
        else NoRootRuntime.copyFile(app, normalized, destination, limit)
    }
    suspend fun mediaMetadata(environment: String, source: String, cwd: String): Pair<Long, String> = withContext(Dispatchers.IO) {
        val imported = importedImageFile(environment, source)
        if (imported != null) return@withContext imported.length() to MediaSourcePolicy.mime(imported.name)
        val usesRoot = usesRootExecution(environment)
        val protectedTarget = resolveManagedRootProtectedTarget(app.filesDir, environment, source, usesRoot)
        val target = protectedTarget ?: MediaSourcePolicy.guestPath(source, cwd).let { guest ->
            resolveSharedStorageTarget(environment, guest, usesRoot) ?: ManagedProtectedTarget(guest, null)
        }
        val command = buildList {
            add("/usr/bin/python3")
            add("-I")
            add("-c")
            add(RuntimeScripts.mediaMetadata)
            add(target.guestPath)
            target.allowedPrefix?.let(::add)
        }
        val result = JSONObject(execute(environment, command))
        if (result.optBoolean("missing")) throw java.io.FileNotFoundException(tr("找不到文件：$source", "File not found: $source"))
        result.getLong("size") to result.optString("mime")
    }
    suspend fun inspectMedia(environment: String, resource: io.github.modao7067.luma.gui.session.MediaResource): io.github.modao7067.luma.gui.session.MediaResource = withContext(Dispatchers.IO) {
        if (resource.sizeBytes != null && resource.mimeType.isNotBlank() && resource.mimeType != "application/octet-stream") return@withContext resource
        if (resource.source.startsWith("content:")) {
            val uri = Uri.parse(resource.source)
            val authority = uri.authority?.trim().orEmpty()
            if (authority.isEmpty() || authority == app.packageName || authority.startsWith("${app.packageName}.") ||
                app.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED
            ) {
                return@withContext resource
            }
            var result = resource.copy(mimeType = app.contentResolver.getType(uri) ?: resource.mimeType)
            app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) result = result.copy(name = resource.name.ifBlank { if (cursor.isNull(0)) "" else cursor.getString(0) },
                    sizeBytes = if (cursor.isNull(1)) null else cursor.getLong(1).takeIf { it >= 0 })
            }
            return@withContext result
        }
        if (MediaSourcePolicy.relativeHttp(resource.source, resource.cwd) != resource.source) return@withContext resource
        if (resource.source.startsWith("http:") || resource.source.startsWith("https:") || resource.source.startsWith("data:") || resource.source.startsWith("codex-file:") || resource.source.startsWith("codex-mcp:") || resource.source.startsWith("luma-error:")) return@withContext resource
        val (size, mime) = mediaMetadata(environment, resource.source, resource.cwd ?: throw IOException(tr("资源缺少所属工作目录", "Resource is missing working directory")))
        resource.copy(sizeBytes = size, mimeType = resource.mimeType.takeUnless { it.isBlank() || it.endsWith("/*") } ?: mime)
    }
    @Volatile private var mediaResolverInitialized = false
    private val mediaResolver by lazy {
        mediaResolverInitialized = true
        SessionMediaResolver(app, this)
    }
    internal suspend fun <T> withInspectionImage(
        environment: String,
        resource: io.github.modao7067.luma.gui.session.MediaResource,
        decode: (io.github.modao7067.luma.gui.session.ResolvedMedia) -> T,
    ): T = mediaResolver.withInspectionImage(environment, resource, decode)

    suspend fun resolveMedia(environment: String, resource: io.github.modao7067.luma.gui.session.MediaResource, forceRefresh: Boolean = false) =
        withContext(Dispatchers.IO) { mediaResolver.resolve(environment, resource, forceRefresh) }
    internal suspend fun readBoundedTextPreview(
        environment: String,
        resource: io.github.modao7067.luma.gui.session.MediaResource,
        maxBytes: Int = io.github.modao7067.luma.gui.session.MAX_FILE_PREVIEW_BYTES,
        focusLine: Int? = null,
        focusEndLine: Int? = null,
    ): io.github.modao7067.luma.gui.session.BoundedTextPreview =
        mediaResolver.readBoundedTextPreview(environment, resource, maxBytes, focusLine, focusEndLine)
    internal suspend fun readGuestBoundedTextPreview(
        environment: String,
        path: String,
        allowedPrefix: String?,
        fallbackName: String,
        fallbackMime: String,
        maxBytes: Int,
        focusLine: Int?,
        focusEndLine: Int?,
    ): io.github.modao7067.luma.gui.session.BoundedTextPreview = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        validatePath(path)
        val safeMaxBytes = maxBytes.coerceIn(1, MAX_GUEST_TEXT_PREVIEW_BYTES)
        val sharedTarget = if (allowedPrefix == null) {
            resolveSharedStorageTarget(environment, File(path).toPath().normalize().toString(), usesRootExecution(environment))
        } else {
            null
        }
        val effectivePath = sharedTarget?.guestPath ?: path
        val effectiveAllowedPrefix = allowedPrefix ?: sharedTarget?.allowedPrefix
        val command = buildList {
            add("/usr/bin/python3")
            add("-I")
            add("-c")
            add(boundedTextPreviewScript)
            add(effectivePath)
            add(safeMaxBytes.toString())
            add((focusLine ?: 0).coerceAtLeast(0).toString())
            add((focusEndLine ?: 0).coerceAtLeast(0).toString())
            effectiveAllowedPrefix?.let(::add)
        }
        val payload = JSONObject(execute(environment, command))
        parseGuestBoundedTextPreview(payload, fallbackName, fallbackMime)
    }
    suspend fun openMediaExternally(environment: String, resource: io.github.modao7067.luma.gui.session.MediaResource, chooseApp: Boolean = false) = mediaResolver.open(environment, resource, chooseApp)
    suspend fun saveMedia(environment: String, resource: io.github.modao7067.luma.gui.session.MediaResource): String = mediaResolver.save(environment, resource)
    fun onAppForegrounded() {
        if (!mediaResolverInitialized &&
            !File(app.cacheDir, ExternalOpenTempStore.OPEN_DIR_NAME).isDirectory &&
            !File(app.cacheDir, "session-export").isDirectory
        ) {
            return
        }
        mediaResolver.cleanOpenCacheAsync(maxAgeMs = SessionMediaResolver.FOREGROUND_CLEAN_GRACE_MS)
        mediaResolver.scheduleOpenCacheCleanup(SessionMediaResolver.FOREGROUND_CLEAN_GRACE_MS)
    }

    suspend fun listFiles(environment: String, path: String): List<RuntimeFile> = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        validatePath(path)
        managedSkillEntry(environment, path)?.let { (dir, logicalBase) ->
            if (!dir.isDirectory) throw IOException(tr("目录不存在：$path", "Directory does not exist: $path"))
            val children = dir.listFiles().orEmpty()
            if (children.size > 5000) throw IOException(tr("目录超过 5000 项，请输入更具体的路径", "Directory has over 5,000 entries; enter a more specific path"))
            return@withContext children
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                .map { child ->
                    RuntimeFile(
                        name = child.name,
                        path = "${logicalBase.trimEnd('/')}/${child.name}",
                        directory = child.isDirectory,
                        size = if (child.isFile) child.length() else null,
                        modified = child.lastModified() / 1000L,
                    )
                }
        }
        val normalized = File(path).toPath().normalize().toString()
        val usesRoot = usesRootExecution(environment)
        val sharedTarget = resolveSharedStorageTarget(environment, normalized, usesRoot)
        val skillsRootAllowed = if (sharedTarget == null && environment == "root") {
            val skillsPrefix = hostPath(File(app.filesDir, "${io.github.modao7067.luma.gui.GuiProduct.agentRuntimePath("root")}/skills"))
            if (normalized == skillsPrefix || normalized.startsWith("$skillsPrefix/")) skillsPrefix else null
        } else null
        val targetPath = sharedTarget?.guestPath ?: normalized
        val allowedPrefix = sharedTarget?.allowedPrefix ?: skillsRootAllowed
        if (allowedPrefix == null && MediaSourcePolicy.isForbiddenGuestPath(targetPath)) throw IOException(tr("不允许访问系统伪文件系统路径", "Accessing system pseudo-filesystem paths is not allowed"))
        val listCmd = buildList {
            add("/usr/bin/python3"); add("-I"); add("-c"); add(RuntimeScripts.listFiles); add(targetPath)
            allowedPrefix?.let(::add)
        }
        val entries = JSONArray(execute(environment, listCmd))
        val logicalBase = normalized.trimEnd('/')
        List(entries.length()) { index -> entries.getJSONObject(index).let {
            val name = it.getString("name")
            val entryPath = if (sharedTarget != null) {
                if (logicalBase.isEmpty()) "/$name" else "$logicalBase/$name"
            } else {
                it.getString("path")
            }
            RuntimeFile(name, entryPath, it.getBoolean("directory"),
                if (it.isNull("size")) null else it.optLong("size"), if (it.isNull("mtime")) null else it.optLong("mtime"))
        } }
    }
    suspend fun readFile(environment: String, path: String): String = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        validatePath(path)
        val localManaged = managedSkillEntry(environment, path)?.first ?: importedImageFile(environment, path)
        if (localManaged != null && localManaged.isFile && localManaged.canRead()) {
            val data = localManaged.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 524288) throw IOException(tr("文件超过 512 KiB，请在终端查看", "File exceeds 512 KiB; view it in the terminal"))
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            return@withContext try {
                decoder.decode(java.nio.ByteBuffer.wrap(data)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw IOException(tr("该文件不是 UTF-8 文本，请在终端使用原生文件预览", "Not a UTF-8 text file; preview it in the terminal"))
            }
        }
        val usesRoot = usesRootExecution(environment)
        resolveManagedRootProtectedTarget(app.filesDir, environment, path, usesRoot)?.let { target ->
            val command = buildList {
                add("/usr/bin/python3")
                add("-I")
                add("-c")
                add(RuntimeScripts.readFile)
                add(target.guestPath)
                target.allowedPrefix?.let(::add)
            }
            return@withContext execute(environment, command)
        }
        val normalized = File(path).toPath().normalize().toString()
        val sharedTarget = resolveSharedStorageTarget(environment, normalized, usesRoot)
        val targetPath = sharedTarget?.guestPath ?: normalized
        val allowedPrefix = sharedTarget?.allowedPrefix
        if (allowedPrefix == null && MediaSourcePolicy.isForbiddenGuestPath(targetPath)) throw IOException(tr("不允许读取系统伪文件系统路径", "Reading system pseudo-filesystem paths is not allowed"))
        val command = buildList {
            add("/usr/bin/python3")
            add("-I")
            add("-c")
            add(RuntimeScripts.readFile)
            add(targetPath)
            allowedPrefix?.let(::add)
        }
        execute(environment, command)
    }

    suspend fun readCodexRolloutTokenUsage(environment: String, path: String): JSONObject? = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        validatePath(path)
        runCatching {
            val raw = execute(environment, listOf("/usr/bin/python3", "-I", "-c", RuntimeScripts.codexRolloutTokenUsage, path)).trim()
            if (raw.isEmpty()) null else JSONObject(raw).takeIf { it.length() > 0 }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    suspend fun readCodexSessionPricing(environment: String, rolloutPath: String? = null): JSONObject? = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        val cleanPath = rolloutPath?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanPath != null) validatePath(cleanPath)
        runCatching {
            val script = preparedGlobalUsageScript(environment)
            val cmd = buildList {
                add("/usr/bin/python3")
                add("-I")
                add("-B")
                add(script)
                add("codex-session")
                if (cleanPath != null) add(cleanPath)
            }
            val raw = execute(environment, cmd).trim()
            if (raw.isEmpty()) null else JSONObject(raw).takeIf { it.length() > 0 }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    suspend fun readAntigravitySessionMetrics(
        environment: String,
        nativeId: String,
        model: String,
    ): List<io.github.modao7067.luma.gui.session.Metric> = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        if (!safeNativeId.matches(nativeId)) return@withContext emptyList()
        runCatching {
            prepareNativeCliAssets(environment)
            val bridgeDir = runtimePath(environment, NativeCliRuntimePolicy.revision)
            val raw = execute(
                environment,
                listOf("/usr/bin/python3", "-I", "-B", "-c", RuntimeScripts.antigravitySessionMetrics, bridgeDir, nativeId, model),
            ).trim()
            val arr = JSONArray(raw)
            List(arr.length()) { index ->
                val obj = arr.getJSONObject(index)
                io.github.modao7067.luma.gui.session.Metric(obj.getString("label"), obj.getString("value"))
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    private fun preparedGlobalUsageScript(environment: String): String {
        prepareNativeCliAssets(environment)
        return runtimePath(environment, "${NativeCliRuntimePolicy.revision}/luma_cli/global_usage.py")
    }

    suspend fun readGlobalUsageSummary(
        environment: String,
        days: Int = 30,
        timeZone: String,
        refresh: Boolean = false,
        period: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        val script = preparedGlobalUsageScript(environment)
        val windowArg = period?.trim()?.lowercase()?.takeIf {
            it == "today" || it == "week" || it == "month" || it == "all"
        } ?: days.coerceIn(1, 365).toString()
        val cmd = buildList {
            add("/usr/bin/python3")
            add("-I")
            add("-B")
            add(script)
            add("summary")
            add(windowArg)
            add(timeZone.ifBlank { "UTC" })
            if (refresh) add("--refresh")
        }
        JSONObject(execute(environment, cmd))
    }

    suspend fun readGlobalUsageLimits(
        environment: String,
        fresh: Boolean = false,
    ): JSONObject = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        val script = preparedGlobalUsageScript(environment)
        val cmd = buildList {
            add("/usr/bin/python3")
            add("-I")
            add("-B")
            add(script)
            add("limits")
            if (fresh) add("--fresh")
        }
        JSONObject(execute(environment, cmd))
    }

    fun openTerminal(context: Context, environment: String, endpoint: RuntimeEndpoint?, threadId: String?, cwd: String, shell: Boolean, cli: String = "Codex", nativeTerminal: JSONObject? = null, sessionId: String? = null) {
        validateEnvironment(environment); validatePath(cwd)
        val rootTerminal = usesRootExecution(environment)
        val needsSetup = !rootTerminal && environment == "noroot" && !NoRootRuntime.isReady(app)
        if (needsSetup && !shell) throw IOException(tr("Debian 尚未准备完成，请先打开 NoRoot 终端", "Debian is not ready yet; open the NoRoot terminal first"))
        val key: String
        val command: String
        if (shell) {
            key = UUID.randomUUID().toString().replace("-", "")
            command = "cd ${shellQuote(cwd)} && exec /bin/bash --login"
        } else if (nativeTerminal != null) {
            require(cli in io.github.modao7067.luma.gui.session.CliCatalog.bridged) { tr("未知原生终端协议", "Unknown native terminal protocol") }
            require(nativeTerminal.getString("nativeId") == threadId.orEmpty()) { tr("原生会话身份不符", "Native session identity mismatch") }
            val instance = nativeTerminal.getString("instanceId")
            require(instance.matches(Regex("[a-f0-9]{32}"))) { tr("原生宿主身份无效", "Invalid native host identity") }
            val argv = nativeTerminal.getJSONArray("argv")
            require(argv.length() in 1..32) { tr("原生终端命令无效", "Invalid native terminal command") }
            val arguments = (0 until argv.length()).map { argv.getString(it).also { arg -> require('\u0000' !in arg) } }
            key = TerminalLaunchPolicy.sessionWindowId(environment, cli, instance)
            command = "cd ${shellQuote(cwd)} && exec " + arguments.joinToString(" ", transform = ::shellQuote)
        } else if (cli == "OpenCode") {
            val server = endpoint ?: throw IOException(tr("请先连接 OpenCode 会话", "Connect the OpenCode session first"))
            require(server.environment == environment)
            require(threadId != null && threadId.matches(Regex("ses[a-zA-Z0-9_-]{1,128}")))
            require(server.url.matches(Regex("http://127\\.0\\.0\\.1:[0-9]{1,5}")))
            val password = runtimePath(environment, "opencode-password")
            key = TerminalLaunchPolicy.sessionWindowId(environment, cli, threadId)
            command = "cd ${shellQuote(cwd)} && if ! command -v opencode >/dev/null 2>&1; then export PATH=\"\$PATH:\$HOME/.opencode/bin\"; fi && export OPENCODE_PASSWORD=\"\$(cat ${shellQuote(password)})\" && exec opencode --server ${shellQuote(server.url)} --session ${shellQuote(threadId)}"
        } else {
            require(cli == "Codex") { tr("此 CLI 不支持同一执行进程的实时 TUI 接管，请使用普通终端", "Live TUI takeover is not supported for this CLI; use a regular terminal") }
            val server = endpoint ?: throw IOException(tr("请先连接会话，再打开官方 TUI", "Connect the session before opening the official TUI"))
            require(server.environment == environment) { tr("会话运行环境不匹配", "Session environment mismatch") }
            require(threadId != null && threadId.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) { tr("原生会话标识无效", "Invalid native session ID") }
            if (server.externalSocket == null) require(server.url.matches(Regex("ws://127\\.0\\.0\\.1:[0-9]{1,5}"))) { tr("会话服务地址无效", "Invalid session service URL") }
            val token = if (server.externalSocket != null) null else if (environment == "root") hostPath(File(privateDirectory(environment), "capability-token")) else guestPath(environment, "capability-token")
            key = if (server.externalSocket != null) TerminalLaunchPolicy.sessionWindowId(environment, "$cli:unix:${server.externalSocket}", threadId)
                else if (environment == "noroot" || io.github.modao7067.luma.gui.GuiProduct.isRoot) TerminalLaunchPolicy.sessionWindowId(environment, cli, threadId)
                else UUID.nameUUIDFromBytes((server.url + ":" + threadId).toByteArray()).toString().replace("-", "")
            command = server.externalSocket?.let { ExternalCodexPolicy.remoteCommand(it, threadId, cwd) }
                ?: "cd ${shellQuote(cwd)} && export LUMA_CODEX_REMOTE_TOKEN=\"\$(cat ${shellQuote(checkNotNull(token))})\" && exec codex resume ${shellQuote(threadId)} --remote ${shellQuote(server.url)} --remote-auth-token-env LUMA_CODEX_REMOTE_TOKEN"
        }
        val ticketId = randomToken()
        val directory = File(app.filesDir, "agent-terminal-requests").apply { mkdirs(); Os.chmod(absolutePath, 0x1C0) }
        val now = System.currentTimeMillis()
        directory.listFiles()?.filter { it.isFile && now - it.lastModified() > 3_600_000L }?.forEach { it.delete() }
        val ticketEnv = if (rootTerminal) "root" else environment
        val ticket = JSONObject().put("environment", ticketEnv).put("windowId", key).put("cwd", cwd)
            .put("title", if (shell) "Shell · ${File(cwd).name.ifEmpty { "/" }}" else "$cli · ${threadId?.takeLast(8) ?: tr("启动", "launch")}")
            .put("script", "/bin/bash --login -c ${shellQuote(command)}")
        if (!shell && !sessionId.isNullOrBlank()) ticket.put("sessionId", sessionId)
        if (!shell && nativeTerminal != null) nativeTerminal.optString("instanceId").takeIf { it.isNotBlank() }?.let { ticket.put("instanceId", it) }
        TerminalLaunchPolicy.mode(ticketEnv, shell, io.github.modao7067.luma.gui.GuiProduct.isRoot || rootTerminal)?.let { ticket.put("terminalMode", it) }
        writePrivate(File(directory, "$ticketId.json"), ticket.toString())
        val activity = if (rootTerminal) "io.github.modao7067.luma.root.MainActivity" else if (needsSetup) "io.github.modao7067.luma.SetupActivity" else "io.github.modao7067.luma.MainActivity"
        context.startActivity(Intent().setClassName(app.packageName, activity)
            .putExtra("io.github.modao7067.luma.gui.TERMINAL_TICKET", ticketId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    suspend fun openDotsProgram(
        context: Context,
        environment: String,
        source: String,
        cwd: String,
        expectedText: String,
    ) = withContext(Dispatchers.IO) {
        validateEnvironment(environment)
        validatePath(cwd)
        DotsRuntimeAssets.ensureInstalled(app)
        val rootTerminal = usesRootExecution(environment)
        if (!rootTerminal && environment == "noroot" && !NoRootRuntime.isReady(app)) {
            throw IOException(tr("Debian 尚未准备完成，请先打开 NoRoot 终端", "Debian is not ready yet; open the NoRoot terminal first"))
        }
        val resolvedGuest = MediaSourcePolicy.guestPath(source, cwd)
        if (!resolvedGuest.lowercase(java.util.Locale.ROOT).endsWith(".dots.py")) {
            throw IOException(tr("仅支持直接运行 *.dots.py 程序", "Only *.dots.py programs can be launched directly"))
        }
        val normalized = File(resolvedGuest).toPath().normalize().toString()
        val sharedTarget = resolveSharedStorageTarget(environment, normalized, rootTerminal)
        val effectivePath = sharedTarget?.guestPath ?: normalized
        val allowedPrefix = sharedTarget?.allowedPrefix
        if (allowedPrefix == null && MediaSourcePolicy.isForbiddenGuestPath(effectivePath)) {
            throw IOException(tr("不允许运行系统伪文件系统路径", "Running from system pseudo-filesystem paths is not allowed"))
        }
        val verifyCmd = buildList {
            add("/usr/bin/python3")
            add("-I")
            add("-c")
            add(verifyDotsFileScript)
            add(effectivePath)
            add(MAX_GUEST_TEXT_PREVIEW_BYTES.toString())
            allowedPrefix?.let(::add)
        }
        val meta = JSONObject(execute(environment, verifyCmd))
        val expectedSha = sha256Hex(expectedText.toByteArray(Charsets.UTF_8))
        if (meta.optString("sha256") != expectedSha) {
            throw IOException(tr("文件内容已更新，请先刷新预览后再运行", "File changed on disk; refresh preview before running"))
        }
        val runner = io.github.modao7067.luma.gui.GuiProduct.runtimePath(app.filesDir, "bin/luma-dots")
        val scriptDir = File(effectivePath).parent?.takeIf { it.startsWith("/") } ?: cwd
        val fileName = File(effectivePath).name.ifBlank { "program.dots.py" }
        val command = "cd ${shellQuote(scriptDir)} && exec ${shellQuote(runner)} run --hold-on-error -- ${shellQuote(effectivePath)}"
        val ticketId = randomToken()
        val directory = File(app.filesDir, "agent-terminal-requests").apply { mkdirs(); Os.chmod(absolutePath, 0x1C0) }
        val now = System.currentTimeMillis()
        directory.listFiles()?.filter { it.isFile && now - it.lastModified() > 3_600_000L }?.forEach { it.delete() }
        val ticketEnv = if (rootTerminal) "root" else environment
        val ticket = JSONObject()
            .put("environment", ticketEnv)
            .put("windowId", TerminalLaunchPolicy.programWindowId())
            .put("cwd", scriptDir)
            .put("title", "Dots · $fileName")
            .put("script", "/bin/bash --login -c ${shellQuote(command)}")
        TerminalLaunchPolicy.programMode(ticketEnv, io.github.modao7067.luma.gui.GuiProduct.isRoot || rootTerminal)?.let {
            ticket.put("terminalMode", it)
        }
        writePrivate(File(directory, "$ticketId.json"), ticket.toString())
        val activity = if (rootTerminal) "io.github.modao7067.luma.root.MainActivity" else "io.github.modao7067.luma.MainActivity"
        withContext(Dispatchers.Main.immediate) {
            context.startActivity(
                Intent().setClassName(app.packageName, activity)
                    .putExtra("io.github.modao7067.luma.gui.TERMINAL_TICKET", ticketId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    private fun usesRootExecution(environment: String) = environment == "root" || DebianRootMode.isEnabled(app)
    fun skillsPath(environment: String) = runtimePath(environment, "skills")
    private fun runtimeBasePath(environment: String) =
        if (environment == "root") hostPath(privateDirectory(environment)) else "/opt/luma/${io.github.modao7067.luma.gui.GuiProduct.agentRelative(environment)}"
    private fun runtimePath(environment: String, name: String) =
        if (environment == "root") hostPath(File(privateDirectory(environment), name)) else guestPath(environment, name)

    private fun stageServiceLaunchBinary(directory: File, source: File, environment: String): String {
        val target = File(directory, "luma-service-launch")
        synchronized(serviceLaunchStageLock) {
            stageNativeBinaryIfNeeded(source, target) { file -> Os.chmod(file.absolutePath, 0x1C0) }
        }
        return runtimePath(environment, "luma-service-launch")
    }

    private suspend fun rootService(environment: String, name: String, command: List<String>, probe: String): String {
        val directory = privateDirectory(environment)
        for (suffix in listOf("lock", "json", "log")) {
            val file = File(directory, "$name.$suffix")
            if (!file.exists()) writePrivate(file, "")
        }
        val nativeBin = app.applicationInfo?.nativeLibraryDir
            ?.takeIf { it.isNotBlank() }
            ?.let { File(it, "libluma_service_launch.so") }
            ?.takeIf { it.isFile && it.canRead() && it.canExecute() }
        val invocation = nativeBin?.let { binary ->
            runCatching { stageServiceLaunchBinary(directory, binary, environment) }.getOrNull()?.takeIf { '=' !in it }
                ?.let { executable -> listOf(executable, runtimeBasePath(environment), name, probe, JSONArray(command).toString()) }
        } ?: run {
            val script = File(directory, "service-launch.py")
            if (!script.isFile || runCatching { script.readText() }.getOrNull() != RuntimeScripts.rootService) {
                writePrivate(script, RuntimeScripts.rootService)
            }
            listOf("/usr/bin/python3", "-I", runtimePath(environment, "service-launch.py"), runtimeBasePath(environment), name, probe, JSONArray(command).toString())
        }
        return JSONObject(rootExecute(invocation)).getString("url")
    }

    private fun withLumaLang(command: List<String>): List<String> =
        if (command.firstOrNull() == "/usr/bin/env" && command.any { it.startsWith("LUMA_LANG=") }) command
        else listOf("/usr/bin/env", "LUMA_LANG=${LumaI18n.langCode()}") + command

    private suspend fun execute(environment: String, command: List<String>): String {
        validateEnvironment(environment)
        val envCmd = withLumaLang(command)
        return if (usesRootExecution(environment)) rootExecute(envCmd) else NoRootRuntime.execute(app, envCmd)
    }

    private suspend fun rootExecute(command: List<String>): String {
        currentCoroutineContext().ensureActive()
        val builtinChroot = DebianRootMode.isEnabled(app)
        if (builtinChroot) runCatching { NoRootRuntime.syncGuestDns(app) }
        val launcher = DebianRootMode.rootLauncher(app)
        val lang = LumaI18n.langCode()
        val line = listOf(launcher).plus(withLumaLang(command)).joinToString(" ", transform = ::shellQuote)
        val process = try {
            ProcessBuilder(DebianRootMode.suExecutable(), "-c", "export LUMA_LANG=${shellQuote(lang)}; exec $line").redirectErrorStream(true).start()
        } catch (error: IOException) {
            if (builtinChroot) throw IOException(tr("没拿到 Root 权限。用临时 Root 的话，重新激活后再试", "Root access unavailable. If using temporary root, re-activate it and try again"), error)
            throw error
        }
        runCatching { process.outputStream.close() }
        val output = ByteArrayOutputStream()
        val reader = Thread({
            try {
                process.inputStream.use { input ->
                    val block = ByteArray(8192)
                    while (true) {
                        val n = input.read(block)
                        if (n < 0) break
                        if (output.size() + n > 2 * 1024 * 1024) {
                            process.destroy()
                            break
                        }
                        output.write(block, 0, n)
                    }
                }
            } catch (_: IOException) {
            }
        }, "LumaRootAgentIO").apply {
            isDaemon = true
            start()
        }
        val text = awaitProcessOutput(process, reader, output, 35_000L) {
            throw IOException(if (builtinChroot) tr("Root 操作超时，请确认 Root 授权可用", "Root operation timed out; verify root access") else tr("Root 操作超时，请确认 Root 授权与 Ubuntu 入口可用", "Root operation timed out; verify root access and Ubuntu launcher"))
        }
        if (process.exitValue() != 0) {
            val fallback = if (builtinChroot) tr("Root 模式下执行失败。用临时 Root 的话，确认 Root 还在后再试", "Execution failed in Root mode. If using temporary root, make sure root is still active")
                else tr("Root 操作失败，请确认授权和 Ubuntu 环境", "Root operation failed; check root grant and Ubuntu environment")
            throw IOException(text.trim().ifEmpty { fallback })
        }
        return text
    }

    private fun verifyAuthenticatedUpgrade(url: String, token: String, timeoutMs: Int = 3_000) {
        verifyAuthenticatedUpgradeDirect(url, token, timeoutMs)
    }

    private fun writeEndpointIfChanged(file: File, url: String) {
        val content = JSONObject().put("url", url).toString()
        if (file.isFile && runCatching { file.readText() }.getOrNull() == content) return
        writePrivate(file, content)
    }

    private fun privateDirectory(environment: String): File = File(app.filesDir, io.github.modao7067.luma.gui.GuiProduct.agentRuntimePath(environment)).apply {
        if (!isDirectory && !mkdirs()) throw IOException(tr("无法创建会话运行目录", "Failed to create session runtime directory"))
        Os.chmod(absolutePath, 0x1C0)
    }
    private fun guestPath(environment: String, name: String) = "/opt/luma/${io.github.modao7067.luma.gui.GuiProduct.agentRelative(environment)}/$name"
    private fun hostPath(file: File) = "/proc/1/root" + file.absolutePath
    private fun validatePath(path: String) { require(path.startsWith("/") && path.none { it.isISOControl() }) { tr("请输入绝对路径", "Enter an absolute path") } }
    private fun validateEnvironment(environment: String) { require(environment == "root" || environment == "noroot") { tr("未知运行环境", "Unknown runtime environment") } }
    companion object {
        private const val MAX_GUEST_TEXT_PREVIEW_BYTES = 1024 * 1024
        internal fun sha256Hex(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        internal val verifyDotsFileScript = """
import hashlib,json,os,stat,sys
en=os.environ.get('LUMA_LANG','zh').lower().startswith('en')
err_pseudo=('Accessing system pseudo-filesystem paths is not allowed' if en else '不允许访问系统伪文件系统路径')
err_loops=('Too many levels of symbolic links' if en else '符号链接层级过深')
err_reg=('Only regular files can be run' if en else '只能运行普通文件')
err_large=('File is too large to verify' if en else '文件过大，无法校验')
def forbidden(p):return p in ('/proc','/sys','/dev') or p.startswith(('/proc/','/sys/','/dev/'))
raw=sys.argv[1]
max_bytes=max(1,int(sys.argv[2]))
allowed=sys.argv[3] if len(sys.argv)>3 and sys.argv[3] else None
norm_raw=os.path.normpath(os.path.abspath(raw))
if allowed:
    prefix=os.path.normpath(os.path.abspath(allowed)).rstrip('/')
    if not prefix.startswith('/proc/1/root/') or len(prefix)<=len('/proc/1/root/') or os.path.islink(prefix):
        raise SystemExit(err_pseudo)
    if norm_raw!=prefix and not norm_raw.startswith(prefix+'/'):
        raise SystemExit(err_pseudo)
    rel=norm_raw[len(prefix):].lstrip('/')
    base_path=prefix
else:
    if forbidden(norm_raw):raise SystemExit(err_pseudo)
    rel=norm_raw.lstrip('/')
    base_path='/'
o_dir=getattr(os,'O_DIRECTORY',0)
base_fd=os.open(base_path,os.O_RDONLY|o_dir|os.O_CLOEXEC)
cur_fd=-1;dir_stack=[];cur_parts=[];fd=-1
try:
    cur_fd=os.dup(base_fd)
    stack=[s for s in rel.split('/') if s and s!='.']
    hops=0
    if not stack:raise SystemExit(err_reg)
    while stack:
        seg=stack.pop(0)
        if seg=='..':
            if allowed and not dir_stack:raise SystemExit(err_pseudo)
            if dir_stack:
                os.close(cur_fd);cur_fd=dir_stack.pop();cur_parts.pop()
            continue
        cur_path=(base_path.rstrip('/')+'/'+'/'.join(cur_parts)) if cur_parts else base_path
        nxt_path=(cur_path.rstrip('/')+'/'+seg) if cur_path!='/' else '/'+seg
        if not allowed and forbidden(nxt_path):raise SystemExit(err_pseudo)
        st=os.lstat(seg,dir_fd=cur_fd)
        if stat.S_ISLNK(st.st_mode):
            hops+=1
            if hops>40:raise SystemExit(err_loops)
            target=os.readlink(seg,dir_fd=cur_fd)
            joined=target if os.path.isabs(target) else os.path.join(cur_path,target)
            norm_t=os.path.normpath(joined)
            if allowed:
                if norm_t!=base_path and not norm_t.startswith(base_path+'/'):raise SystemExit(err_pseudo)
                rel_t=norm_t[len(base_path):].lstrip('/')
            else:
                if forbidden(norm_t):raise SystemExit(err_pseudo)
                rel_t=norm_t.lstrip('/')
            os.close(cur_fd)
            for dfd in dir_stack:os.close(dfd)
            dir_stack.clear();cur_parts.clear()
            cur_fd=os.dup(base_fd)
            stack=[s for s in rel_t.split('/') if s and s!='.']+stack
            if not stack:raise SystemExit(err_reg)
        elif not stack:
            if not stat.S_ISREG(st.st_mode):raise SystemExit(err_reg)
            fd=os.open(seg,os.O_RDONLY|os.O_NONBLOCK|os.O_NOFOLLOW|os.O_CLOEXEC,dir_fd=cur_fd)
            fst=os.fstat(fd)
            if not stat.S_ISREG(fst.st_mode):raise SystemExit(err_reg)
            h=hashlib.sha256();total=0
            with os.fdopen(fd,'rb') as f:
                fd=-1
                while True:
                    chunk=f.read(65536)
                    if not chunk:break
                    total+=len(chunk)
                    if total>max_bytes:raise SystemExit(err_large)
                    h.update(chunk)
            print(json.dumps({'path':nxt_path,'size':total,'sha256':h.hexdigest()}))
        else:
            nxt_fd=os.open(seg,os.O_RDONLY|o_dir|os.O_NOFOLLOW|os.O_CLOEXEC,dir_fd=cur_fd)
            dir_stack.append(cur_fd);cur_parts.append(seg);cur_fd=nxt_fd
except FileNotFoundError:raise SystemExit(('File not found: ' if en else '找不到文件：')+raw)
except PermissionError:raise SystemExit(('Permission denied reading file: ' if en else '没有文件读取权限：')+raw)
except (OSError,ValueError) as error:raise SystemExit(str(error))
finally:
    if fd>=0:
        try:os.close(fd)
        except OSError:pass
    if cur_fd>=0:
        try:os.close(cur_fd)
        except OSError:pass
    for dfd in dir_stack:
        try:os.close(dfd)
        except OSError:pass
    os.close(base_fd)
""".trimIndent()
        internal val boundedTextPreviewScript = """
import base64,collections,json,mimetypes,os,stat,sys
def _open_safe_target(raw,allowed_prefix=None):
    en=os.environ.get('LUMA_LANG','zh').lower().startswith('en')
    err_pseudo=('Accessing system pseudo-filesystem paths is not allowed' if en else '不允许访问系统伪文件系统路径')
    err_loops=('Too many levels of symbolic links' if en else '符号链接层级过深')
    err_reg=('Only regular files can be read' if en else '只能读取普通文件')
    def forbidden(p):return p in ('/proc','/sys','/dev') or p.startswith(('/proc/','/sys/','/dev/'))
    norm_raw=os.path.normpath(os.path.abspath(raw))
    if allowed_prefix:
        prefix=os.path.normpath(os.path.abspath(allowed_prefix)).rstrip('/')
        if not prefix.startswith('/proc/1/root/') or len(prefix)<=len('/proc/1/root/') or os.path.islink(prefix):
            raise ValueError(err_pseudo)
        if norm_raw!=prefix and not norm_raw.startswith(prefix+'/'):
            raise ValueError(err_pseudo)
        rel=norm_raw[len(prefix):].lstrip('/')
        base_path=prefix
    else:
        if forbidden(norm_raw):raise ValueError(err_pseudo)
        rel=norm_raw.lstrip('/')
        base_path='/'
    o_dir=getattr(os,'O_DIRECTORY',0)
    base_fd=os.open(base_path,os.O_RDONLY|o_dir|os.O_CLOEXEC)
    cur_fd=-1;dir_stack=[];cur_parts=[]
    try:
        cur_fd=os.dup(base_fd)
        stack=[s for s in rel.split('/') if s and s!='.']
        hops=0
        if not stack:
            return ('dir',base_path,-1)
        while stack:
            seg=stack.pop(0)
            if seg=='..':
                if allowed_prefix and not dir_stack:raise ValueError(err_pseudo)
                if dir_stack:
                    os.close(cur_fd);cur_fd=dir_stack.pop();cur_parts.pop()
                continue
            cur_path=(base_path.rstrip('/')+'/'+'/'.join(cur_parts)) if cur_parts else base_path
            nxt_path=(cur_path.rstrip('/')+'/'+seg) if cur_path!='/' else '/'+seg
            if not allowed_prefix and forbidden(nxt_path):raise ValueError(err_pseudo)
            st=os.lstat(seg,dir_fd=cur_fd)
            if stat.S_ISLNK(st.st_mode):
                hops+=1
                if hops>40:raise ValueError(err_loops)
                target=os.readlink(seg,dir_fd=cur_fd)
                joined=target if os.path.isabs(target) else os.path.join(cur_path,target)
                norm_t=os.path.normpath(joined)
                if allowed_prefix:
                    if norm_t!=base_path and not norm_t.startswith(base_path+'/'):raise ValueError(err_pseudo)
                    rel_t=norm_t[len(base_path):].lstrip('/')
                else:
                    if forbidden(norm_t):raise ValueError(err_pseudo)
                    rel_t=norm_t.lstrip('/')
                os.close(cur_fd)
                for dfd in dir_stack:os.close(dfd)
                dir_stack.clear();cur_parts.clear()
                cur_fd=os.dup(base_fd)
                stack=[s for s in rel_t.split('/') if s and s!='.']+stack
                if not stack:return ('dir',base_path,-1)
            elif not stack:
                if stat.S_ISDIR(st.st_mode):
                    return ('dir',nxt_path,-1)
                if not stat.S_ISREG(st.st_mode):raise ValueError(err_reg)
                fd=os.open(seg,os.O_RDONLY|os.O_NONBLOCK|os.O_NOFOLLOW|os.O_CLOEXEC,dir_fd=cur_fd)
                try:
                    fst=os.fstat(fd)
                    if not stat.S_ISREG(fst.st_mode):raise ValueError(err_reg)
                except BaseException:
                    os.close(fd);raise
                return ('file',nxt_path,fd)
            else:
                nxt_fd=os.open(seg,os.O_RDONLY|o_dir|os.O_NOFOLLOW|os.O_CLOEXEC,dir_fd=cur_fd)
                dir_stack.append(cur_fd);cur_parts.append(seg);cur_fd=nxt_fd
        return ('dir',base_path,-1)
    finally:
        if cur_fd>=0:
            try:os.close(cur_fd)
            except OSError:pass
        for dfd in dir_stack:
            try:os.close(dfd)
            except OSError:pass
        os.close(base_fd)
def _trim_utf8(b,truncated):
    n=len(b)
    if not truncated or n<=0:return n
    cont=0
    while cont<3 and n-1-cont>=0 and (b[n-1-cont]&0xC0)==0x80:
        cont+=1
    lead_idx=n-1-cont
    if lead_idx<0:return n
    lead=b[lead_idx]
    if (lead&0x80)==0:exp=1
    elif 0xC2<=lead<=0xDF:exp=2
    elif 0xE0<=lead<=0xEF:exp=3
    elif 0xF0<=lead<=0xF4:exp=4
    else:exp=0
    return lead_idx if 2<=exp<=4 and cont+1<exp else n
en=os.environ.get('LUMA_LANG','zh').lower().startswith('en')
raw=sys.argv[1]
max_bytes=max(1,int(sys.argv[2]))
focus_line=max(0,int(sys.argv[3])) if len(sys.argv)>3 else 0
focus_end_line=max(0,int(sys.argv[4])) if len(sys.argv)>4 else 0
allowed=sys.argv[5] if len(sys.argv)>5 and sys.argv[5] else None
fd=-1
try:
    kind,p,fd=_open_safe_target(raw,allowed)
    if kind=='dir':
        print(json.dumps({'kind':'dir'}))
        sys.exit(0)
    size=os.fstat(fd).st_size
    mime=mimetypes.guess_type(p)[0] or ''
    with os.fdopen(fd,'rb') as f:
        fd=-1
        prefix=bytearray()
        remaining=max_bytes+1
        has_nul=False
        while remaining>0:
            chunk=f.read(min(65536,remaining))
            if not chunk:break
            prefix.extend(chunk)
            remaining-=len(chunk)
            if not has_nul and b'\x00' in chunk:
                has_nul=True
            if has_nul and len(prefix)>=4096:break
        header=bytes(prefix[:4096])
        def emit_binary():
            print(json.dumps({'kind':'binary','size':size,'mime':mime,'headerB64':base64.b64encode(header).decode('ascii')}))
            sys.exit(0)
        if has_nul:emit_binary()
        if not prefix:
            print(json.dumps({'kind':'text','size':0,'startLine':1,'truncated':False,'mime':mime,'headerB64':'','dataB64':''}))
            sys.exit(0)
        prefix_truncated=len(prefix)>max_bytes
        raw_len=max_bytes if prefix_truncated else len(prefix)
        valid_len=_trim_utf8(prefix[:raw_len],prefix_truncated)
        prefix_slice=bytes(prefix[:valid_len])
        try:prefix_slice.decode('utf-8')
        except UnicodeDecodeError:emit_binary()
        ctx_before=64
        norm_focus=focus_line if focus_line>1 else 0
        norm_end=focus_end_line if focus_end_line>=norm_focus and norm_focus>0 else norm_focus
        if not prefix_truncated or norm_focus==0:
            out_size=max(size,len(prefix)) if prefix_truncated else len(prefix)
            print(json.dumps({'kind':'text','size':out_size,'startLine':1,'truncated':prefix_truncated,'mime':mime,'headerB64':base64.b64encode(header).decode('ascii'),'dataB64':base64.b64encode(prefix_slice).decode('ascii')}))
            sys.exit(0)
        complete_lines=prefix_slice.count(b'\n')
        covered=norm_focus<=complete_lines and (norm_end<=complete_lines or norm_focus<=ctx_before+1)
        if covered:
            print(json.dumps({'kind':'text','size':max(size,len(prefix)),'startLine':1,'truncated':True,'mime':mime,'headerB64':base64.b64encode(header).decode('ascii'),'dataB64':base64.b64encode(prefix_slice).decode('ascii')}))
            sys.exit(0)
        context_start=max(1,norm_focus-ctx_before)
        before_budget=max_bytes//4
        before_lines=collections.deque()
        before_bytes=0
        pending=bytearray()
        pending_too_large=False
        window=bytearray()
        window_start=norm_focus
        in_window=False
        reached_focus=False
        hit_limit=False
        cur_line=1
        def process_chunk(chunk):
            global before_bytes,pending_too_large,window_start,in_window,reached_focus,hit_limit,cur_line
            pos=0
            clen=len(chunk)
            if in_window:
                need=max_bytes-len(window)
                if need<=0:
                    hit_limit=True
                    return
                if clen>need:
                    part=chunk[:need]
                    if b'\x00' in part:emit_binary()
                    window.extend(part)
                    hit_limit=True
                else:
                    if b'\x00' in chunk:emit_binary()
                    window.extend(chunk)
                return
            if cur_line<context_start:
                nl_count=chunk.count(b'\n')
                if cur_line+nl_count<context_start:
                    if b'\x00' in chunk:emit_binary()
                    cur_line+=nl_count
                    return
                while cur_line<context_start:
                    idx=chunk.find(b'\n',pos)
                    if idx<0:break
                    if b'\x00' in chunk[pos:idx+1]:emit_binary()
                    cur_line+=1
                    pos=idx+1
            while pos<clen:
                if cur_line>=norm_focus:
                    in_window=True
                    reached_focus=True
                    window_start=before_lines[0][0] if before_lines else norm_focus
                    for _,lb in before_lines:window.extend(lb)
                    before_lines.clear();before_bytes=0
                    tail=chunk[pos:]
                    need=max_bytes-len(window)
                    if need<=0:
                        hit_limit=True
                        return
                    if len(tail)>need:
                        part=tail[:need]
                        if b'\x00' in part:emit_binary()
                        window.extend(part)
                        hit_limit=True
                    else:
                        if b'\x00' in tail:emit_binary()
                        window.extend(tail)
                    return
                idx=chunk.find(b'\n',pos)
                seg=chunk[pos:idx+1] if idx>=0 else chunk[pos:]
                if b'\x00' in seg:emit_binary()
                if before_budget>0:
                    if not pending_too_large:
                        if len(pending)+len(seg)<=before_budget:
                            pending.extend(seg)
                        else:
                            pending_too_large=True
                            pending.clear()
                            before_lines.clear()
                            before_bytes=0
                if idx>=0:
                    if before_budget>0 and not pending_too_large:
                        lb=bytes(pending)
                        before_lines.append((cur_line,lb))
                        before_bytes+=len(lb)
                        while len(before_lines)>ctx_before or before_bytes>before_budget:
                            _,rem=before_lines.popleft()
                            before_bytes-=len(rem)
                    pending.clear()
                    pending_too_large=False
                    cur_line+=1
                    pos=idx+1
                else:
                    pos=clen
        process_chunk(bytes(prefix))
        while not hit_limit:
            chunk=f.read(65536)
            if not chunk:break
            process_chunk(chunk)
        if not reached_focus:
            out_bytes=prefix_slice
            out_start=1
        else:
            valid=_trim_utf8(window,hit_limit)
            out_bytes=bytes(window[:valid])
            try:out_bytes.decode('utf-8')
            except UnicodeDecodeError:emit_binary()
            out_start=window_start
        print(json.dumps({'kind':'text','size':max(size,len(prefix)),'startLine':out_start,'truncated':True,'mime':mime,'headerB64':base64.b64encode(header).decode('ascii'),'dataB64':base64.b64encode(out_bytes).decode('ascii')}))
except FileNotFoundError:raise SystemExit(('File not found: ' if en else '找不到文件：')+raw)
except PermissionError:raise SystemExit(('Permission denied reading file: ' if en else '没有文件读取权限：')+raw)
except (OSError,ValueError) as error:raise SystemExit(str(error))
finally:
    if fd>=0:
        try:os.close(fd)
        except OSError:pass
""".trimIndent()
        internal fun parseGuestBoundedTextPreview(
            payload: JSONObject,
            fallbackName: String,
            fallbackMime: String,
        ): io.github.modao7067.luma.gui.session.BoundedTextPreview {
            return when (payload.optString("kind")) {
                "dir" -> io.github.modao7067.luma.gui.session.BoundedTextPreview.Directory
                "binary" -> {
                    val totalBytes = if (payload.has("size") && !payload.isNull("size")) {
                        payload.getLong("size").coerceAtLeast(0L)
                    } else {
                        null
                    }
                    val headerBytes = payload.optString("headerB64")
                        .takeIf { it.isNotEmpty() }
                        ?.let { java.util.Base64.getDecoder().decode(it) }
                        ?: ByteArray(0)
                    val baseMime = fallbackMime
                        .takeIf { it.isNotBlank() && it != "application/octet-stream" }
                        ?: payload.optString("mime").ifBlank { fallbackMime }
                    val sniffedMime = MediaSourcePolicy.sniff(headerBytes, baseMime)
                    io.github.modao7067.luma.gui.session.BoundedTextPreview.Loaded(
                        name = fallbackName,
                        mimeType = sniffedMime,
                        result = io.github.modao7067.luma.gui.session.PreviewFileReadResult.Binary(totalBytes),
                    )
                }
                "text" -> {
                    val totalBytes = if (payload.has("size") && !payload.isNull("size")) {
                        payload.getLong("size").coerceAtLeast(0L)
                    } else {
                        null
                    }
                    val startLine = payload.optInt("startLine", 1).coerceAtLeast(1)
                    val truncated = payload.optBoolean("truncated", false)
                    val headerBytes = payload.optString("headerB64")
                        .takeIf { it.isNotEmpty() }
                        ?.let { java.util.Base64.getDecoder().decode(it) }
                        ?: ByteArray(0)
                    val dataBytes = payload.optString("dataB64")
                        .takeIf { it.isNotEmpty() }
                        ?.let { java.util.Base64.getDecoder().decode(it) }
                        ?: ByteArray(0)
                    val baseMime = fallbackMime
                        .takeIf { it.isNotBlank() && it != "application/octet-stream" }
                        ?: payload.optString("mime").ifBlank { fallbackMime }
                    val sniffedMime = MediaSourcePolicy.sniff(headerBytes, baseMime)
                    io.github.modao7067.luma.gui.session.BoundedTextPreview.Loaded(
                        name = fallbackName,
                        mimeType = sniffedMime,
                        result = io.github.modao7067.luma.gui.session.PreviewFileReadResult.Text(
                            text = String(dataBytes, Charsets.UTF_8),
                            startLineNumber = startLine,
                            truncated = truncated,
                            totalBytes = totalBytes,
                        ),
                    )
                }
                else -> throw IOException(tr("无法解析文件预览结果", "Unable to parse file preview response"))
            }
        }
        private val serviceLocks = ConcurrentHashMap<String, Mutex>()
        private val nativeAssetsLock = Any()
        private val serviceLaunchStageLock = Any()
        private val prunedRevisions = ConcurrentHashMap.newKeySet<String>()
        private val fastProbeHttp by lazy {
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .connectTimeout(1_500, TimeUnit.MILLISECONDS)
                .readTimeout(1_500, TimeUnit.MILLISECONDS)
                .callTimeout(1_500, TimeUnit.MILLISECONDS)
                .build()
        }
        internal fun serviceLockFor(environment: String, service: String): Mutex =
            serviceLocks.computeIfAbsent("$environment:$service") { Mutex() }
        internal fun readSavedLoopbackUrl(stateFile: File, expectedPrefix: String): String? {
            if (!stateFile.isFile) return null
            val url = runCatching { JSONObject(stateFile.readText()).optString("url") }.getOrNull()
                ?.takeIf { it.startsWith(expectedPrefix) } ?: return null
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.host != "127.0.0.1" || uri.port !in 1..65535) return null
            return url
        }
        internal fun stageNativeBinaryIfNeeded(source: File, target: File, applyMode: (File) -> Unit): Boolean {
            val expectedLength = source.length()
            val expectedMtimeSec = source.lastModified() / 1000L
            if (target.isFile && target.canExecute() && target.length() == expectedLength && target.lastModified() / 1000L == expectedMtimeSec &&
                runCatching { target.readBytes().contentEquals(source.readBytes()) }.getOrDefault(false)) {
                return false
            }
            val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                source.inputStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
                applyMode(tmp)
                tmp.setLastModified(source.lastModified())
                if (!tmp.renameTo(target)) {
                    target.delete()
                    check(tmp.renameTo(target)) { tr("无法部署原生服务启动器", "Failed to stage native service launcher") }
                }
                applyMode(target)
                return true
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
        internal suspend fun probeNativeCliHealthFast(url: String, token: String, lang: String = LumaI18n.langCode()): JSONObject? = coroutineScope {
            val request = Request.Builder().url("$url/health")
                .header("Authorization", "Bearer $token")
                .header("X-Luma-Lang", lang)
                .build()
            val call = fastProbeHttp.newCall(request)
            val finished = AtomicBoolean(false)
            val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { if (!finished.get()) call.cancel() }
            }
            try {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    call.execute().use { response ->
                        if (!response.isSuccessful) return@withContext null
                        val source = response.body.source()
                        if (source.request(1024L * 1024L + 1)) return@withContext null
                        JSONObject(source.readUtf8())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            } finally {
                finished.set(true)
                watcher.cancel()
            }
        }
        internal fun verifyAuthenticatedUpgradeDirect(url: String, token: String, timeoutMs: Int = 3_000) {
            val uri = URI(url)
            if (uri.port !in 1..65535) throw IOException(tr("Codex 服务认证失败，请重连；不会重新发送上一条输入", "Codex service authentication failed; reconnect (last input will not be resent)"))
            Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", uri.port), timeoutMs)
                socket.soTimeout = timeoutMs
                val request = "GET / HTTP/1.1\r\nHost: 127.0.0.1:${uri.port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer $token\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()
                val status = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine().orEmpty()
                if (!status.contains(" 101 ")) throw IOException(tr("Codex 服务认证失败，请重连；不会重新发送上一条输入", "Codex service authentication failed; reconnect (last input will not be resent)"))
            }
        }
        internal suspend fun awaitProcessOutput(
            process: java.lang.Process,
            reader: Thread,
            output: ByteArrayOutputStream,
            timeoutMs: Long,
            onTimeout: () -> Nothing,
        ): String {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) {
                        process.destroyForcibly()
                        runCatching { reader.join(300) }
                        onTimeout()
                    }
                    val stepMs = minOf(100L, maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)))
                    val finished = try {
                        process.waitFor(stepMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        process.destroyForcibly()
                        runCatching { reader.join(300) }
                        Thread.currentThread().interrupt()
                        throw CancellationException("Process interrupted")
                    }
                    if (finished) break
                }
            } catch (e: CancellationException) {
                process.destroyForcibly()
                runCatching { reader.join(300) }
                throw e
            }
            runCatching { reader.join(2_000) }
            return output.toString("UTF-8")
        }
        internal data class ManagedProtectedTarget(val guestPath: String, val allowedPrefix: String?)
        private data class ManagedMediaDir(val subPath: String, val directChildOnly: Boolean, val forbidJson: Boolean)
        private val managedMediaDirs = listOf(
            ManagedMediaDir("attachments", directChildOnly = true, forbidJson = true),
            ManagedMediaDir("cli-sessions/media-cache", directChildOnly = true, forbidJson = true),
            ManagedMediaDir("browser", directChildOnly = true, forbidJson = true),
            ManagedMediaDir("skills", directChildOnly = false, forbidJson = false),
        )
        internal fun pruneOldBridgeRevisions(directory: File, cacheDir: File, currentRevision: String) {
            val activeRevisions = mutableSetOf(currentRevision)
            directory.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { file ->
                runCatching {
                    val text = file.readText()
                    Regex("cli-bridge-v[0-9]+").findAll(text).forEach { activeRevisions.add(it.value) }
                }
            }
            File(cacheDir, "services").listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { file ->
                runCatching {
                    val json = JSONObject(file.readText())
                    if (json.optString("phase") != "exited") {
                        Regex("cli-bridge-v[0-9]+").findAll(json.toString()).forEach { activeRevisions.add(it.value) }
                    }
                }
            }
            directory.listFiles()?.filter {
                it.isDirectory && it.name.startsWith("cli-bridge-v") && it.name !in activeRevisions
            }?.forEach { it.deleteRecursively() }
        }
        internal fun resolveManagedRuntimeFile(filesDir: File, environment: String, source: String): File? {
            if (environment != "root" && environment != "noroot") return null
            if (source.isBlank() || '\u0000' in source) return null
            val rawPath = when {
                source.startsWith("file:") || source.startsWith("sandbox:") ->
                    runCatching { URI(source.replace(" ", "%20")).path }.getOrNull()
                else -> source
            } ?: return null
            if (!rawPath.startsWith("/")) return null
            val normalized = File(rawPath).toPath().normalize().toString()
            val agentRoot = File(filesDir, io.github.modao7067.luma.gui.GuiProduct.agentRuntimePath(environment))
            for (entry in managedMediaDirs) {
                val baseDir = File(agentRoot, entry.subPath)
                val prefixes = buildList {
                    add(baseDir.absolutePath)
                    if (environment == "root") add("/proc/1/root" + baseDir.absolutePath)
                    if (environment == "noroot") add("/opt/luma/agent/${entry.subPath}")
                }
                val matchedPrefix = prefixes.firstOrNull { normalized.startsWith("$it/") } ?: continue
                val rel = normalized.removePrefix("$matchedPrefix/")
                if (rel.isEmpty() || (entry.directChildOnly && '/' in rel)) continue
                val target = File(baseDir, rel)
                if (!target.isFile || !target.canRead()) continue
                val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull() ?: continue
                val canonicalTarget = runCatching { target.canonicalFile }.getOrNull() ?: continue
                val basePath = canonicalBase.path
                val targetPath = canonicalTarget.path
                if (entry.directChildOnly) {
                    if (canonicalTarget.parentFile != canonicalBase) continue
                } else if (targetPath != basePath && !targetPath.startsWith(basePath + File.separator)) {
                    continue
                }
                if (entry.forbidJson && canonicalTarget.name.endsWith(".json", ignoreCase = true)) continue
                return canonicalTarget
            }
            return null
        }
        internal fun resolveManagedRootProtectedTarget(
            filesDir: File,
            environment: String,
            source: String,
            usesRootExecution: Boolean = environment == "root",
        ): ManagedProtectedTarget? {
            if (!usesRootExecution) return null
            if (environment != "root" && environment != "noroot") return null
            if (source.isBlank() || '\u0000' in source) return null
            val rawPath = when {
                source.startsWith("file:") || source.startsWith("sandbox:") ->
                    runCatching { URI(source.replace(" ", "%20")).path }.getOrNull()
                else -> source
            } ?: return null
            if (!rawPath.startsWith("/")) return null
            val normalized = File(rawPath).toPath().normalize().toString()
            val candidateRoots = buildSet {
                add(filesDir.absolutePath.trimEnd('/'))
                runCatching { filesDir.canonicalPath.trimEnd('/') }.getOrNull()?.let(::add)
            }
            if (environment == "root") {
                for (rootPath in candidateRoots) {
                    val agentRootPath = "$rootPath/runtime/agent/root"
                    for (entry in managedMediaDirs) {
                        val basePath = "$agentRootPath/${entry.subPath}"
                        val prefixes = listOf(basePath, "/proc/1/root$basePath")
                        val matchedPrefix = prefixes.firstOrNull { normalized.startsWith("$it/") } ?: continue
                        val rel = normalized.removePrefix("$matchedPrefix/")
                        if (rel.isEmpty()) continue
                        val segments = rel.split('/')
                        if (segments.any { it.isEmpty() || it == "." || it == ".." }) continue
                        if (entry.directChildOnly && segments.size != 1) continue
                        if (entry.forbidJson && segments.last().endsWith(".json", ignoreCase = true)) continue
                        val allowedPrefix = "/proc/1/root$basePath"
                        return ManagedProtectedTarget("$allowedPrefix/$rel", allowedPrefix)
                    }
                }
                return null
            }
            for (entry in managedMediaDirs) {
                val prefixes = buildList {
                    add("/opt/luma/agent/${entry.subPath}")
                    for (rootPath in candidateRoots) {
                        add("$rootPath/runtime/agent/${entry.subPath}")
                    }
                }
                val matchedPrefix = prefixes.firstOrNull { normalized.startsWith("$it/") } ?: continue
                val rel = normalized.removePrefix("$matchedPrefix/")
                if (rel.isEmpty()) continue
                val segments = rel.split('/')
                if (segments.any { it.isEmpty() || it == "." || it == ".." }) continue
                if (entry.directChildOnly && segments.size != 1) continue
                if (entry.forbidJson && segments.last().endsWith(".json", ignoreCase = true)) continue
                return ManagedProtectedTarget("/opt/luma/agent/${entry.subPath}/$rel", null)
            }
            return null
        }
        internal const val HOST_SHARED_STORAGE_PREFIX = "/proc/1/root/storage/emulated/0"
        @android.annotation.SuppressLint("SdCardPath")
        internal fun resolveSharedStorageTarget(
            environment: String,
            normalizedPath: String,
            usesRootExecution: Boolean = environment == "root",
        ): ManagedProtectedTarget? {
            if (environment != "root" && environment != "noroot") return null
            val rel = MediaSourcePolicy.sharedStorageRelativePath(normalizedPath) ?: return null
            val targetPath = when {
                environment == "root" ->
                    if (rel.isEmpty()) HOST_SHARED_STORAGE_PREFIX else "$HOST_SHARED_STORAGE_PREFIX/$rel"
                usesRootExecution ->
                    if (rel.isEmpty()) "/storage/emulated/0" else "/storage/emulated/0/$rel"
                else ->
                    if (rel.isEmpty()) "/sdcard" else "/sdcard/$rel"
            }
            val allowedPrefix = if (environment == "root") HOST_SHARED_STORAGE_PREFIX else null
            return ManagedProtectedTarget(targetPath, allowedPrefix)
        }
        internal fun resolveManagedRootProtectedPath(
            filesDir: File,
            environment: String,
            source: String,
            usesRootExecution: Boolean = environment == "root",
        ): String? = resolveManagedRootProtectedTarget(filesDir, environment, source, usesRootExecution)?.guestPath
        private fun randomToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun writePrivate(file: File, text: String) {
            file.writeText(text); Os.chmod(file.absolutePath, 0x180)
        }
    }
}
