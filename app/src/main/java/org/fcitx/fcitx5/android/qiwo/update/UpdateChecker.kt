/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Qiwo: 应用内更新检查（决策 D13）。查询 qiwo-releases 公开仓的 GitHub API，
 * 按 tag 前缀 android-v 过滤本端通道；发现新版可应用内下载 APK 并调起
 * 系统安装器（用户仍需在系统界面确认，不做静默安装——守住 D6 从简边界）。
 */
package org.fcitx.fcitx5.android.qiwo.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.utils.toast
import org.json.JSONArray
import org.json.JSONObject
import splitties.dimensions.dp
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalMargin
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.styles.AndroidStyles
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.verticalMargin
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

object UpdateChecker {

    private const val RELEASES_API =
        "https://api.github.com/repos/LeaWron/qiwo-releases/releases?per_page=30"
    private const val TAG_PREFIX = "android-v"

    sealed class Result {
        /**
         * [apkUrl]/[apkSize]/[apkSha256] 来自 release 的 .apk 资产；
         * 资产缺失时 [apkUrl] 为 null，界面退化为跳转 [url]（发布页）。
         */
        data class NewVersion(
            val version: String,
            val url: String,
            val apkUrl: String?,
            val apkSize: Long,
            val apkSha256: String?,
            val packageName: String? = null
        ) : Result()

        data class UpToDate(val current: String) : Result()
        data class Failed(val message: String) : Result()
    }

    suspend fun check(currentVersionName: String, tagPrefix: String = TAG_PREFIX, supportedAbis: Array<String> = Build.SUPPORTED_ABIS): Result = withContext(Dispatchers.IO) {
        val body = try {
            try {
                val index = JSONObject(fetch("https://raw.githubusercontent.com/LeaWron/qiwo-releases/main/updates/releases.json"))
                check(index.getInt("schema") == 1) { "Unsupported update index" }
                index.getJSONArray("releases").toString()
            } catch (_: Exception) { fetch(RELEASES_API) }
        } catch (e: Exception) {
            return@withContext Result.Failed(e.message ?: e.javaClass.simpleName)
        }
        selectRelease(body, currentVersionName,
            AppPrefs.getInstance().advanced.qiwoReceivePreviewUpdates.getValue(), supportedAbis, tagPrefix)
    }

    internal fun selectRelease(body: String, currentVersionName: String, includePreviews: Boolean,
                               supportedAbis: Array<String>, tagPrefix: String = TAG_PREFIX): Result {
        val current = ReleaseVersion.parse(currentVersionName)
            ?: return Result.Failed("bad local version: $currentVersionName")
        return try {
            var best: Result.NewVersion? = null
            var bestVer: ReleaseVersion? = null
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val rel = arr.getJSONObject(i)
                if (rel.optBoolean("draft")) continue
                val tag = rel.optString("tag_name")
                if (!tag.startsWith(tagPrefix)) continue
                val name = tag.removePrefix(tagPrefix)
                val ver = ReleaseVersion.parse(name) ?: continue
                if (!includePreviews && (rel.optBoolean("prerelease") || ver.isPre)) continue
                if (bestVer != null && ver <= bestVer) continue
                // 取 .apk 资产做应用内下载；digest 形如 "sha256:<hex>"。
                // 发布物按 ABI 分包（…-arm64-v8a-release.apk 等），按设备支持的 ABI
                // 优先级挑；都不匹配才退化为任意 .apk（单包时代的发布）。
                var apkUrl: String? = null
                var apkSize = 0L
                var apkSha256: String? = null
                val assets = rel.optJSONArray("assets")
                if (assets != null) {
                    var bestRank = Int.MAX_VALUE
                    for (j in 0 until assets.length()) {
                        val asset = assets.getJSONObject(j)
                        val assetName = asset.optString("name")
                        if (!assetName.endsWith(".apk")) continue
                        val rank = supportedAbis
                            .indexOfFirst { abi -> assetName.contains("-$abi-") }
                            .let { if (it < 0) supportedAbis.size else it }
                        if (tagPrefix == "companion-android-v" && rank >= supportedAbis.size) continue
                        if (rank >= bestRank) continue
                        bestRank = rank
                        apkUrl = asset.optString("browser_download_url").ifEmpty { null }
                        apkSize = asset.optLong("size")
                        apkSha256 = asset.optString("digest")
                            .substringAfter("sha256:", "").ifEmpty { null }
                    }
                }
                if (tagPrefix == "companion-android-v" && (apkUrl == null || apkSize !in 1..64*1024*1024 ||
                    apkSha256?.matches(Regex("[0-9a-fA-F]{64}")) != true)) continue
                bestVer = ver
                best = Result.NewVersion(
                    version = name,
                    url = rel.optString("html_url"),
                    apkUrl = apkUrl,
                    apkSize = apkSize,
                    apkSha256 = apkSha256,
                    packageName = if (tagPrefix == "companion-android-v") org.fcitx.fcitx5.android.qiwo.assistant.AssistantPlugin.packageName else null
                )
            }
            when {
                best == null -> Result.UpToDate(currentVersionName)
                bestVer!! > current -> best
                else -> Result.UpToDate(currentVersionName)
            }
        } catch (e: Exception) {
            Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private const val AUTO_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L

    /**
     * 自动检查：仅在打开设置界面时由 MainActivity 调用（键盘进程零网络）。
     * 开关关闭、距上次检查不足 24h、无新版、或该版本已提示过 → 返回 null。
     * 失败也静默返回 null（自动场景不打扰；手动入口仍会报错误）。
     * 节流时间戳在发请求前先写，断网时不会每次打开设置都重试。
     */
    suspend fun autoCheckIfDue(): Result.NewVersion? {
        val prefs = AppPrefs.getInstance()
        if (!prefs.advanced.qiwoAutoCheckUpdate.getValue()) return null
        val now = System.currentTimeMillis()
        val last = prefs.internal.qiwoUpdateLastCheck.getValue().toLongOrNull() ?: 0L
        if (now - last < AUTO_CHECK_INTERVAL_MS) return null
        prefs.internal.qiwoUpdateLastCheck.setValue(now.toString())
        val r = check(BuildConfig.VERSION_NAME) as? Result.NewVersion ?: return null
        if (r.version == prefs.internal.qiwoUpdatePromptedVersion.getValue()) return null
        prefs.internal.qiwoUpdatePromptedVersion.setValue(r.version)
        return r
    }

    /**
     * 手动与自动路径共用的「发现新版」弹窗。主按钮应用内下载并调起系统
     * 安装器；「发布页」为浏览器兜底（下载失败或 release 缺 APK 资产时）。
     * [context] 须为 Activity context（弹窗与安装 intent 都依赖）。
     */
    fun showNewVersionDialog(
        context: Context,
        scope: LifecycleCoroutineScope,
        result: Result.NewVersion
    ) {
        val builder = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.qiwo_update_found, result.version))
            .setMessage(
                context.getString(R.string.qiwo_update_found_message, BuildConfig.VERSION_NAME)
            )
            .setNegativeButton(android.R.string.cancel, null)
        if (result.apkUrl != null) {
            builder
                .setPositiveButton(R.string.qiwo_update_install) { _, _ ->
                    downloadAndInstall(context, scope, result)
                }
                .setNeutralButton(R.string.qiwo_update_release_page) { _, _ ->
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.url)))
                }
        } else {
            builder.setPositiveButton(R.string.qiwo_update_go) { _, _ ->
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.url)))
            }
        }
        builder.show()
    }

    fun installFromAssistant(context: Context, scope: LifecycleCoroutineScope, result: Result.NewVersion) {
        downloadAndInstall(context, scope, result)
    }

    private val downloading = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun downloadAndInstall(
        context: Context,
        scope: LifecycleCoroutineScope,
        nv: Result.NewVersion
    ) {
        check(downloading.compareAndSet(false, true)) { "已有更新正在下载，请等待完成" }
        try {
            val androidStyles = AndroidStyles(context)
            lateinit var bar: ProgressBar
            lateinit var label: TextView
            val content = context.verticalLayout {
                bar = androidStyles.progressBar.horizontal {
                    max = 100
                    isIndeterminate = false
                }
                add(bar, lParams {
                    width = matchParent
                    verticalMargin = dp(20)
                    horizontalMargin = dp(26)
                })
                label = textView {
                    text = "0%"
                    gravity = android.view.Gravity.END
                }
                add(label, lParams {
                    width = matchParent
                    horizontalMargin = dp(26)
                })
            }
            var job: Job? = null
            val dialog = AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.qiwo_update_downloading, nv.version))
                .setView(content)
                .setNegativeButton(android.R.string.cancel, null)
                .setCancelable(false)
                .create()
            dialog.setOnDismissListener { job?.cancel() }
            dialog.show()
            job = scope.launch {
                try {
                    val apk = downloadApk(context, nv) { percent ->
                        scope.launch {
                            bar.progress = percent
                            label.text = "$percent%"
                        }
                    }
                    dialog.setOnDismissListener(null)
                    dialog.dismiss()
                    if (nv.packageName != null) {
                        org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.withExclusiveTask { installApk(context, apk) }
                    } else org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.withExclusiveTask {
                        org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.awaitInputIdle()
                        try {
                            withContext(Dispatchers.IO) {
                                File(context.cacheDir, "qiwo-install-pending").writeText("pending")
                                androidx.work.WorkManager.getInstance(context)
                                    .cancelUniqueWork(org.fcitx.fcitx5.android.qiwo.sync.SyncWorker.WORK_NAME).result.get()
                            }
                            installApk(context, apk)
                        } catch (error: Exception) {
                            resumeAfterInstaller(context)
                            throw error
                        }
                    }
                } catch (e: Exception) {
                    dialog.dismiss()
                    if (e !is kotlinx.coroutines.CancellationException) {
                        context.toast(
                            context.getString(
                                R.string.qiwo_update_download_failed,
                                e.message ?: e.javaClass.simpleName
                            )
                        )
                    }
                }
            }
            job.invokeOnCompletion { downloading.set(false) }
        } catch (error: Throwable) {
            downloading.set(false)
            throw error
        }
    }

    private suspend fun downloadApk(
        context: Context,
        nv: Result.NewVersion,
        onProgress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "update")
        dir.deleteRecursively()
        dir.mkdirs()
        val dest = File(dir, "qiwo-${nv.version}.apk")
        if (nv.packageName != null) {
            val uri=Uri.parse(nv.apkUrl ?: error("助手更新缺少下载链接"))
            check(uri.scheme=="https" && uri.host=="github.com" && uri.path?.startsWith("/LeaWron/qiwo-releases/releases/download/companion-android-v")==true) { "助手更新地址无效" }
        }
        val conn = URL(nv.apkUrl!!).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "qiwo-android")
            val code = conn.responseCode
            if (code != 200) error("HTTP $code")
            val total = if (nv.apkSize > 0) nv.apkSize else conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        if (nv.packageName != null && done > nv.apkSize) error("助手下载超过发布大小")
                        if (total > 0) {
                            val percent = ((done * 100) / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
            // 完整性校验：优先 sha256（GitHub asset digest），缺失退化为 size
            if (nv.apkSize > 0 && dest.length() != nv.apkSize) {
                error("size mismatch: ${dest.length()} != ${nv.apkSize}")
            }
            if (nv.apkSha256 != null) {
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                if (!hex.equals(nv.apkSha256, ignoreCase = true)) error("sha256 mismatch")
            }
            if (nv.packageName != null) verifyPluginApk(context, dest, nv)
            dest
        } catch (e: Exception) {
            dest.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyPluginApk(context: Context, file: File, release: Result.NewVersion) {
        val pm=context.packageManager
        val flags=android.content.pm.PackageManager.GET_SIGNATURES
        val archive=pm.getPackageArchiveInfo(file.absolutePath, flags) ?: error("助手 APK 无效")
        val host=pm.getPackageInfo(context.packageName, flags)
        check(archive.packageName==release.packageName && archive.versionName==release.version) { "助手 APK 身份或版本不一致" }
        check(archive.signatures?.toSet()==host.signatures?.toSet() && !host.signatures.isNullOrEmpty()) { "助手 APK 签名与输入法不一致" }
        val installed=try { pm.getPackageInfo(release.packageName,0) } catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
        check(installed==null || archive.versionCode>installed.versionCode) { "助手 APK 安装版本码未递增" }
        java.util.zip.ZipFile(file).use { zip ->
            val entry=zip.getEntry("assets/assistant/source.json") ?: error("助手 APK 缺少共享组件信息")
            check(entry.size in 1..64*1024) { "助手 APK 元数据大小无效" }
            val meta=JSONObject(zip.getInputStream(entry).bufferedReader().use { it.readText() })
            check(meta.getInt("hostApi")==org.fcitx.fcitx5.android.qiwo.assistant.AssistantPlugin.HOST_API && meta.getInt("api")==1) { "助手需要新版输入法" }
            check(meta.getString("version")==release.version.substringBefore('-')) { "助手 APK 共享版本不一致" }
            val abi=ApkAbi.processAbi()
            val library=zip.getEntry("lib/$abi/libqiwo_assistant_core.so") ?: error("助手 APK 架构不匹配")
            check(library.size in 1..32*1024*1024) { "助手核心大小无效" }
            val digest=MessageDigest.getInstance("SHA-256")
            zip.getInputStream(library).use { input -> val buf=ByteArray(64*1024);while(true) {
                val count=input.read(buf);if(count<0) break;digest.update(buf,0,count)
            } }
            check(digest.digest().joinToString("") { "%02x".format(it) }==meta.getJSONObject("libraries").getString(abi)) { "助手核心校验失败" }
        }
    }

    fun resumeAfterInstaller(context: Context) {
        val marker = File(context.cacheDir, "qiwo-install-pending")
        if (marker.exists()) {
            org.fcitx.fcitx5.android.qiwo.sync.SyncWorker.applySchedule(context)
            marker.delete()
        }
    }

    private fun installApk(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.update.fileprovider", file
        )
        context.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun fetch(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            // GitHub API 要求 User-Agent，缺了直接 403
            conn.setRequestProperty("User-Agent", "qiwo-android")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val code = conn.responseCode
            if (code != 200) error("HTTP $code")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
