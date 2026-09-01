/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Qiwo: 应用内更新检查（决策 D13）。查询 qiwo-releases 公开仓的 GitHub API，
 * 按 tag 前缀 android-v 过滤本端通道，发现新版只提示跳转浏览器下载，
 * 不做静默安装（守住 D6 分发从简边界）。
 */
package org.fcitx.fcitx5.android.qiwo.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

object UpdateChecker {

    private const val RELEASES_API =
        "https://api.github.com/repos/LeaWron/qiwo-releases/releases?per_page=30"
    private const val TAG_PREFIX = "android-v"

    sealed class Result {
        data class NewVersion(val version: String, val url: String) : Result()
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
            fetch(RELEASES_API)
        } catch (e: Exception) {
            return@withContext Result.Failed(e.message ?: e.javaClass.simpleName)
        }
        try {
            var bestVer: Ver? = null
            var bestName = ""
            var bestUrl = ""
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val rel = arr.getJSONObject(i)
                if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) continue
                val tag = rel.optString("tag_name")
                if (!tag.startsWith(TAG_PREFIX)) continue
                val name = tag.removePrefix(TAG_PREFIX)
                val ver = parseVersion(name) ?: continue
                if (bestVer == null || ver > bestVer) {
                    bestVer = ver
                    bestName = name
                    bestUrl = rel.optString("html_url")
                }
            }
            when {
                bestVer == null -> Result.UpToDate(currentVersionName)
                bestVer > current -> Result.NewVersion(bestName, bestUrl)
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

    /** 手动与自动路径共用的「发现新版」弹窗。 */
    fun showNewVersionDialog(context: Context, result: Result.NewVersion) {
        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.qiwo_update_found, result.version))
            .setMessage(
                context.getString(R.string.qiwo_update_found_message, BuildConfig.VERSION_NAME)
            )
            .setPositiveButton(R.string.qiwo_update_go) { _, _ ->
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.url)))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
