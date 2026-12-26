package io.github.modao7067.luma.gui.diag

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.SystemClock
import io.github.modao7067.luma.diag.DiagConfig
import io.github.modao7067.luma.diag.LumaDiagCore
import io.github.modao7067.luma.gui.BuildConfig
import io.github.modao7067.luma.gui.GuiProduct
import io.github.modao7067.luma.gui.runtime.NativeCliRuntimePolicy
import org.json.JSONObject
import java.io.File

internal object DiagAndroid {
    @Volatile private var startedAtElapsedRealtime = 0L

    fun elapsedSinceProcessStartMs(): Long {
        val start = startedAtElapsedRealtime
        if (start <= 0L) return 0L
        return (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
    }

    fun initialize(app: Application): String {
        startedAtElapsedRealtime = SystemClock.elapsedRealtime()
        val processName = runCatching { Application.getProcessName() }.getOrDefault(app.packageName)
        val proc = when {
            processName == app.packageName -> "main"
            processName.endsWith(":root") -> "root"
            else -> "main"
        }
        val build = buildId(app)
        val version = versionJson(app, build)
        val device = deviceJson(app)
        val environment = JSONObject().apply {
            put("mode", if (GuiProduct.environment == "root") "root" else "noroot")
            put("installed", "unknown")
            put("rootReachable", "unknown")
        }
        val logDir = runCatching { app.getExternalFilesDir(null)?.let { File(it, "log") } }.getOrNull()
        val stagingDir = File(app.filesDir, "diag-staging")
        val stateDir = File(app.filesDir, "diag-state")
        val pkg = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        val versionName = pkg?.versionName ?: "unknown"
        val versionCode = if (pkg == null) 0 else if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode.toInt() else pkg.versionCode
        runCatching {
            val coreConfig = DiagConfig.Builder()
                .logDir(logDir)
                .stagingDir(stagingDir)
                .stateDir(stateDir)
                .proc(proc)
                .buildId(build)
                .versionName(versionName)
                .versionCode(versionCode)
                .versionInfo("packagedBridgeRevision", NativeCliRuntimePolicy.revision)
                .versionInfo("defaultEnvironment", GuiProduct.environment)
                .build()
            LumaDiagCore.initialize(coreConfig)
        }
        LumaDiag.initialize(
            externalRoot = {
                runCatching { app.getExternalFilesDir(null)?.let { File(it, "log") } }.getOrNull()
            },
            stagingRoot = stagingDir,
            stateDir = stateDir,
            proc = proc,
            buildId = build,
            device = device,
            version = version,
            environment = environment,
        )
        return proc
    }

    fun recordProcessStart(proc: String) {
        LumaDiag.emit(
            "app",
            "process.start",
            mapOf(
                "site" to "LumaApplication.onCreate",
                "mode" to if (GuiProduct.environment == "root") "root" else "noroot",
                "revision" to NativeCliRuntimePolicy.revision,
                "source" to "startup",
            ),
            urgent = true,
        )
    }

    fun buildId(app: Context): String {
        val configured = runCatching { BuildConfig.DIAG_BUILD_ID }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() && it.length <= 160 && Regex("^[A-Za-z0-9_.+-]+$").matches(it) }
        if (configured != null) return configured
        val pkg = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        val versionName = (pkg?.versionName ?: "unknown").replace(Regex("[^A-Za-z0-9_.-]"), "_").take(64)
        val versionCode = when {
            pkg == null -> "unknown"
            Build.VERSION.SDK_INT >= 28 -> pkg.longVersionCode.toString()
            else -> pkg.versionCode.toString()
        }
        val debuggable = (app.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return "$versionName-$versionCode-nogit-${if (debuggable) "debug" else "release"}"
    }

    private fun versionJson(app: Context, build: String): JSONObject = JSONObject().apply {
        val pkg = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        put("build", build)
        put("appVersionName", pkg?.versionName ?: "unknown")
        put("appVersionCode", if (pkg == null) "unknown" else if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode)
        put("diagSchema", 1)
        put("cliBridgeRevision", NativeCliRuntimePolicy.revision)
        put("packagedBridgeRevision", NativeCliRuntimePolicy.revision)
        put("handshakeBridgeRevision", "unknown")
        put("knownCliVersions", "unknown")
    }

    private fun deviceJson(app: Context): JSONObject = JSONObject().apply {
        put("api", Build.VERSION.SDK_INT)
        put("release", Build.VERSION.RELEASE ?: "unknown")
        put("model", Build.MODEL?.takeIf { it.isNotBlank() } ?: "unknown")
        put("abi", Build.SUPPORTED_ABIS?.joinToString(",")?.takeIf { it.isNotBlank() } ?: "unknown")
        val memoryClass = runCatching {
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.memoryClass
        }.getOrNull()
        put("memoryClass", memoryClass ?: "unknown")
    }
}
