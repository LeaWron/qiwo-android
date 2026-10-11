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
            val apkSha256: String?
        ) : Result()

        data class UpToDate(val current: String) : Result()
        data class Failed(val message: String) : Result()
    }

    /**
     * 版本序：先比数值元组，再比「正式 > 先行」。带任何后缀
     * （-rc12、git describe 的 -37-g1234abc）都算该基版的先行版。
     */
    private data class Ver(val nums: List<Int>, val isPre: Boolean) : Comparable<Ver> {
        override fun compareTo(other: Ver): Int {
            for (i in 0 until maxOf(nums.size, other.nums.size)) {
                val a = nums.getOrElse(i) { 0 }
                val b = other.nums.getOrElse(i) { 0 }
                if (a != b) return a.compareTo(b)
            }
            return (!isPre).compareTo(!other.isPre)
        }
    }

    private fun parseVersion(raw: String): Ver? {
        val m = Regex("""^(\d+)\.(\d+)\.(\d+)(.*)$""").find(raw.trim()) ?: return null
        val (a, b, c, suffix) = m.destructured
        return Ver(listOf(a.toInt(), b.toInt(), c.toInt()), suffix.isNotEmpty())
    }

    suspend fun check(currentVersionName: String): Result = withContext(Dispatchers.IO) {
        val current = parseVersion(currentVersionName)
            ?: return@withContext Result.Failed("bad local version: $currentVersionName")
        val body = try {
            try {
                val index = JSONObject(fetch("https://raw.githubusercontent.com/LeaWron/qiwo-releases/main/updates/releases.json"))
                check(index.getInt("schema") == 1) { "Unsupported update index" }
                index.getJSONArray("releases").toString()
            } catch (_: Exception) { fetch(RELEASES_API) }
        } catch (e: Exception) {
            return@withContext Result.Failed(e.message ?: e.javaClass.simpleName)
        }
        try {
            var best: Result.NewVersion? = null
            var bestVer: Ver? = null
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val rel = arr.getJSONObject(i)
                if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) continue
                val tag = rel.optString("tag_name")
                if (!tag.startsWith(TAG_PREFIX)) continue
                val name = tag.removePrefix(TAG_PREFIX)
                val ver = parseVersion(name) ?: continue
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
                        val rank = Build.SUPPORTED_ABIS
                            .indexOfFirst { abi -> assetName.contains("-$abi-") }
                            .let { if (it < 0) Build.SUPPORTED_ABIS.size else it }
                        if (rank >= bestRank) continue
                        bestRank = rank
                        apkUrl = asset.optString("browser_download_url").ifEmpty { null }
                        apkSize = asset.optLong("size")
                        apkSha256 = asset.optString("digest")
                            .substringAfter("sha256:", "").ifEmpty { null }
                    }
                }
                bestVer = ver
                best = Result.NewVersion(
                    version = name,
                    url = rel.optString("html_url"),
                    apkUrl = apkUrl,
                    apkSize = apkSize,
                    apkSha256 = apkSha256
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

    private fun downloadAndInstall(
        context: Context,
        scope: LifecycleCoroutineScope,
        nv: Result.NewVersion
    ) {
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
                org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.withExclusiveTask {
                    org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.awaitInputIdle()
                    withContext(Dispatchers.IO) {
                        File(context.cacheDir,"qiwo-install-pending").writeText("pending")
                        androidx.work.WorkManager.getInstance(context).cancelUniqueWork("qiwo-webdav-sync").result.get()
                    }
                    try { installApk(context, apk) }
                    catch(error: Exception) { resumeAfterInstaller(context);throw error }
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
            dest
        } catch (e: Exception) {
            dest.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun resumeAfterInstaller(context: Context) {
        if (File(context.cacheDir,"qiwo-install-pending").delete()) {
            org.fcitx.fcitx5.android.qiwo.sync.SyncWorker.applySchedule(context)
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
