package io.github.modao7067.luma.gui.runtime

import android.content.Context
import android.os.Build
import android.system.Os
import io.github.modao7067.luma.gui.GuiProduct
import java.io.File
import java.io.IOException
import java.util.UUID

internal object DotsRuntimeAssets {
    private val installLock = Any()

    fun ensureInstalledAsync(context: Context) {
        val app = context.applicationContext
        Thread({
            runCatching { ensureInstalled(app) }
                .onFailure { android.util.Log.w("LumaDots", "Failed to install Luma Dots assets", it) }
        }, "LumaDotsAssets").start()
    }

    fun ensureInstalled(context: Context) {
        val app = context.applicationContext
        synchronized(installLock) {
            val root = GuiProduct.agentRelative()
            val runtimeBase = GuiProduct.runtimePath(app.filesDir, root)
            val dotsDir = File(app.filesDir, "runtime/$root/dots")
            val sdkDir = File(dotsDir, "sdk")
            val examplesDir = File(dotsDir, "examples")
            val binTarget = File(app.filesDir, "runtime/bin/luma-dots")
            val skillTarget = File(app.filesDir, "runtime/$root/skills/luma-dots/SKILL.md")
            val stampFile = File(dotsDir, ".stamp")
            val stamp = buildStamp(app, runtimeBase)
            val expectedExamples = app.assets.list("dots/examples").orEmpty()
            val examplesReady = expectedExamples.all { name ->
                val f = File(examplesDir, name)
                f.isFile && f.canExecute()
            }
            if (stampFile.isFile &&
                runCatching { stampFile.readText() }.getOrNull() == stamp &&
                binTarget.isFile && binTarget.canExecute() &&
                skillTarget.isFile &&
                File(sdkDir, "lumadots.py").isFile &&
                File(sdkDir, "luma_dotplay.py").isFile &&
                examplesReady
            ) {
                return
            }
            installTextAsset(app, "dots/luma-dots", binTarget, runtimeBase, 0x1C0)
            installTextAsset(app, "dots/SKILL.md", skillTarget, runtimeBase, 0x180)
            for (name in app.assets.list("dots/sdk").orEmpty()) {
                if (name == "__pycache__" || name.endsWith(".pyc")) continue
                installBinaryAsset(app, "dots/sdk/$name", File(sdkDir, name), 0x180)
            }
            for (name in expectedExamples) {
                installBinaryAsset(app, "dots/examples/$name", File(examplesDir, name), 0x1C0)
            }
            writeAtomicText(stampFile, stamp, 0x180)
        }
    }

    private fun buildStamp(context: Context, runtimeBase: String): String {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val versionCode = if (info == null) {
            0L
        } else if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        val updated = info?.lastUpdateTime ?: 0L
        return "v1:$versionCode:$updated:$runtimeBase"
    }

    private fun installTextAsset(context: Context, asset: String, target: File, runtimeBase: String, mode: Int) {
        val text = context.assets.open(asset).bufferedReader().use { it.readText() }
            .replace("/opt/luma/agent", runtimeBase)
        writeAtomicText(target, text, mode)
    }

    private fun installBinaryAsset(context: Context, asset: String, target: File, mode: Int) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.absolutePath}")
        parent.mkdirs()
        Os.chmod(parent.absolutePath, 0x1C0)
        val temp = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            context.assets.open(asset).use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(temp.absolutePath, mode)
            if (!temp.renameTo(target)) throw IOException("Failed to install $asset")
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }

    private fun writeAtomicText(target: File, text: String, mode: Int) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.absolutePath}")
        parent.mkdirs()
        Os.chmod(parent.absolutePath, 0x1C0)
        val temp = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            temp.writeText(text)
            Os.chmod(temp.absolutePath, mode)
            if (!temp.renameTo(target)) throw IOException("Failed to install ${target.name}")
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }
}
