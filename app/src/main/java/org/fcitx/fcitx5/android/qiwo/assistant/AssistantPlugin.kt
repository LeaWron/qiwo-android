/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant

import android.content.Context
import android.content.res.AssetManager
import android.content.pm.PackageManager
import dalvik.system.DexClassLoader
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.qiwo.update.ReleaseVersion
import org.fcitx.fcitx5.android.utils.appContext
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Installed, same-signer APKs only. Data, credentials and task ownership remain with the IME. */
object AssistantPlugin {
    val packageName = "com.qiwo.inputmethod.plugin.assistant" + if (BuildConfig.DEBUG) ".debug" else ""
    const val HOST_API = 1
    data class Component(val assets: AssetManager, val metadata: JSONObject, val version: String,
                         val identity: String, val call: Method?) {
        fun invoke(command: String, payload: String): String = call!!.invoke(null, command, payload) as String
    }
    private var cached: Component? = null
    // A native library cannot belong to two class loaders. Reuse an unchanged core across UI-only upgrades.
    private val cores = mutableMapOf<String, Method>()

    @Synchronized fun resolve(context: Context = appContext): Component {
        val pm = context.packageManager
        val info = try { pm.getPackageInfo(packageName, 0) } catch (_: PackageManager.NameNotFoundException) {
            return bundled(context)
        }
        check(pm.checkSignatures(context.packageName, packageName) == PackageManager.SIGNATURE_MATCH) {
            "助手插件签名与输入法不一致，请安装官方版本"
        }
        val application = info.applicationInfo ?: error("助手插件信息不完整")
        check(application.enabled) { "助手插件已停用，请先在系统设置中启用" }
        val identity = application.sourceDir + ":" + info.lastUpdateTime
        cached?.takeIf { it.identity == identity }?.let { return it }
        val assets = try { context.createPackageContext(packageName, 0).assets }
        catch (_: PackageManager.NameNotFoundException) { return bundled(context) }
        val metadata = JSONObject(assets.open("assistant/source.json").bufferedReader().use { it.readText() })
        check(metadata.getInt("api") == HOST_API && metadata.getInt("hostApi") == HOST_API) {
            "助手插件需要新版输入法，请先更新输入法"
        }
        val version = info.versionName ?: error("助手插件没有版本号")
        val coreVersion = metadata.getString("version")
        check(ReleaseVersion.parse(version) != null && version.substringBefore('-') == coreVersion) { "助手插件版本信息不一致" }
        check(metadata.getString("sourceCommit").matches(Regex("[0-9a-f]{40}"))) { "助手插件源码标识无效" }
        val baseline = ReleaseVersion.parse(bundled(context).metadata.getString("version"))!!
        if (ReleaseVersion.parse(coreVersion)!! < baseline) return bundled(context) // A newer IME remains usable while the plugin catches up.
        val libraries = metadata.getJSONObject("libraries")
        // Match the host process ABI, rather than the device's first supported ABI (32-bit hosts on 64-bit phones).
        val abi = org.fcitx.fcitx5.android.qiwo.update.ApkAbi.processAbi()
        val digest = libraries.optString(abi)
        check(digest.matches(Regex("[0-9a-f]{64}"))) { "助手插件不支持当前输入法架构（$abi），请安装对应 APK" }
        val root = File(context.codeCacheDir, "qiwo-assistant")
        val directory = File(root, digest)
        val method = try {
            cores[digest] ?: run {
                check(directory.mkdirs() || directory.isDirectory)
                val binary = File(directory, "libqiwo_assistant_core.so")
                if (!binary.isFile || sha256(binary) != digest) {
                    val temporary = File(directory, "core.part")
                    try {
                        ZipFile(application.sourceDir).use { apk ->
                            val entry = apk.getEntry("lib/$abi/libqiwo_assistant_core.so") ?: error("助手插件缺少管理核心")
                            check(entry.size in 1..32*1024*1024) { "助手插件核心大小无效" }
                            apk.getInputStream(entry).use { input -> temporary.outputStream().use { input.copyTo(it) } }
                        }
                        check(sha256(temporary) == digest) { "助手插件核心校验失败" }
                        check(temporary.setReadOnly()) { "无法保护助手插件核心" }
                        check(temporary.renameTo(binary)) { "无法保存助手插件核心" }
                    } finally { temporary.delete() }
                }
                // Bootstrap parent isolates the plugin's JNI bridge from the host class of the same name.
                // The installed APK is OS-owned/read-only; no downloaded or WebView-supplied code path is accepted.
                val loader = DexClassLoader(application.sourceDir, context.codeCacheDir.absolutePath,
                    directory.absolutePath, SharedCore::class.java.classLoader!!.parent)
                val bridge = Class.forName("org.fcitx.fcitx5.android.qiwo.assistant.SharedCore", true, loader)
                bridge.getMethod("callNative", String::class.java, String::class.java).also { cores[digest] = it }
            }
        } catch (error: LinkageError) {
            directory.deleteRecursively()
            throw IllegalStateException("无法加载助手插件核心", error)
        } catch (error: Exception) {
            directory.deleteRecursively()
            throw error
        }
        // JNI ownership survives a metadata mismatch. Revalidate the existing bridge on retry.
        try {
            val payload = JSONObject().put("request", JSONObject().put("frontend", "qiwo-android")
                .put("rimeUserDir", context.filesDir.absolutePath).put("deviceId", "identity")
                .put("mode", "sync").put("dryRun", false)).toString()
            val response = JSONObject(method.invoke(null, "core_info", payload) as String)
            check(response.getBoolean("ok")) { "无法启动助手插件核心" }
            val actual = response.getJSONObject("value")
            check(actual.getInt("api") == HOST_API && actual.getString("version") == coreVersion &&
                actual.getString("sourceCommit") == metadata.getString("sourceCommit")) { "助手插件界面与核心不一致" }
        } catch (error: Exception) {
            directory.deleteRecursively()
            throw error
        }
        root.listFiles()?.filter { it != directory && it.name.matches(Regex("[0-9a-f]{64}")) }
            ?.forEach { it.deleteRecursively() }
        return Component(assets, metadata, version, identity, method).also { cached = it }
    }
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(64*1024);while(true) {
            val count=input.read(buffer);if(count<0) break;digest.update(buffer,0,count)
        } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    fun bundled(context: Context = appContext): Component = Component(context.assets,
        JSONObject(context.assets.open("assistant/source.json").bufferedReader().use { it.readText() }),
        "", "bundled", null)
    fun installedVersion(context: Context = appContext): String = try {
        context.packageManager.getPackageInfo(packageName,0).versionName ?: "0.0.0"
    } catch (_: PackageManager.NameNotFoundException) { "0.0.0" }
}
