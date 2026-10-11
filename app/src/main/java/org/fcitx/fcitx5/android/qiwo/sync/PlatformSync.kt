/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.utils.appContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * platform/android 层同步：mobile 类设备共享的应用层配置（主题、布局、
 * 剪贴板等），zip 级 last-writer-wins。
 *
 * - 导出/导入自建（复刻 UserDataManager 树结构），并排除 external/data/rime
 *   子树（那是 shared 层的地盘）
 * - 设备级键值（DEVICE_LEVEL_PREF_KEYS）在导入前把本机当前值改补进 zip 的
 *   prefs XML，避免随同步漂移；也绕开进程内 SharedPreferences 缓存问题
 * - 应用导入后需重启应用（调用方负责 stopFcitx/退出流程）
 */
object PlatformSync {

    const val REMOTE_ZIP = "platform/android/user-data.zip"
    const val REMOTE_META = "platform/android/user-data.json"
    private const val LOCAL_STATE = "${SyncConstants.STATE_DIR}/platform-state.json"

    /** 不随 platform 层同步漂移的本机键（决策 D7：自动空格等）。 */
    val DEVICE_LEVEL_PREF_KEYS = listOf(
        "qiwo_auto_spacing",
        // 更新检查的开关与节流/去重状态都是本机事务：A 设备「已提示过 x.y.z」
        // 漂到 B 设备会吞掉 B 的升级提醒
        "qiwo_auto_check_update",
        "qiwo_receive_preview_updates",
        "qiwo_update_last_check",
        "qiwo_update_prompted_version"
    )

    data class RemoteMeta(val exportTime: Long, val deviceId: String)

    private val sharedPrefsDir = File(appContext.applicationInfo.dataDir, "shared_prefs")
    private val dataBasesDir = File(appContext.applicationInfo.dataDir, "databases")
    private val externalDir get() = appContext.getExternalFilesDir(null)!!
    private val rimeDirName = "data/rime"

    private fun defaultPrefsFileName() = "${appContext.packageName}_preferences.xml"

    // ---- 本地状态 ----

    private fun stateFile() = File(QiwoSync.rimeUserDir, LOCAL_STATE)

    private fun loadState(): Pair<Long, Long> {
        val f = stateFile()
        if (!f.exists()) return 0L to 0L
        return runCatching {
            val j = JSONObject(f.readText())
            j.optLong("lastExportTime", 0) to j.optLong("lastAppliedRemoteTime", 0)
        }.getOrElse { 0L to 0L }
    }

    private fun saveState(lastExportTime: Long? = null, lastAppliedRemoteTime: Long? = null) {
        val (oldExport, oldApplied) = loadState()
        val f = stateFile()
        f.parentFile?.mkdirs()
        f.writeText(
            JSONObject()
                .put("lastExportTime", lastExportTime ?: oldExport)
                .put("lastAppliedRemoteTime", lastAppliedRemoteTime ?: oldApplied)
                .toString(2)
        )
    }

    // ---- 远端元数据 ----

    /**
     * 读取远端 platform 层元数据。
     *
     * `null` 只表示「尚未发布过」——`getBytesAsync` 现在只对 404 返回 null，
     * 网络或服务端错误会抛出，不会被误读成「远端是空的」。
     */
    suspend fun remoteMeta(webDav: WebDavClient): RemoteMeta? {
        val bytes = webDav.getBytesAsync(REMOTE_META) ?: return null
        return runCatching {
            val j = JSONObject(String(bytes, Charsets.UTF_8))
            RemoteMeta(j.optLong("exportTime", 0), j.optString("deviceId", ""))
        }.getOrNull()
    }

    // ---- 推送 ----

    /** 导出（排除 rime 子树）并上传。返回是否成功。 */
    suspend fun push(webDav: WebDavClient, deviceId: String): Boolean =
        withContext(Dispatchers.IO) {
            val exportTime = System.currentTimeMillis()
            val tmp = File.createTempFile("qiwo-platform", ".zip", appContext.cacheDir)
            try {
                exportZip(tmp, exportTime)
                if (!webDav.putFileAsync(REMOTE_ZIP, tmp)) return@withContext false
                val meta = JSONObject()
                    .put("exportTime", exportTime)
                    .put("deviceId", deviceId)
                    .toString(2)
                if (!webDav.putBytesAsync(REMOTE_META, meta.toByteArray())) return@withContext false
                saveState(lastExportTime = exportTime, lastAppliedRemoteTime = exportTime)
                true
            } catch (e: Exception) {
                Timber.w(e, "platform push failed")
                false
            } finally {
                tmp.delete()
            }
        }

    /** 远端是否有比本机已应用状态更新的应用配置。 */
    suspend fun hasNewerRemote(webDav: WebDavClient): RemoteMeta? {
        val meta = remoteMeta(webDav) ?: return null
        val (_, lastApplied) = loadState()
        return if (meta.exportTime > lastApplied) meta else null
    }

    /**
     * 下载并导入远端应用配置（含 rime 子树排除与设备键改补）。
     * 成功后调用方应停止 fcitx 并重启应用。
     */
    suspend fun downloadAndApply(webDav: WebDavClient): Boolean = withContext(Dispatchers.IO) {
        val meta = remoteMeta(webDav) ?: return@withContext false
        val tmp = File.createTempFile("qiwo-platform-in", ".zip", appContext.cacheDir)
        try {
            if (!webDav.getFileAsync(REMOTE_ZIP, tmp)) return@withContext false
            importZip(tmp)
            saveState(lastAppliedRemoteTime = meta.exportTime)
            true
        } catch (e: Exception) {
            Timber.w(e, "platform apply failed")
            false
        } finally {
            tmp.delete()
        }
    }

    // ---- zip 导出/导入 ----

    private fun shouldSkip(prefix: String, relPath: String): Boolean {
        if (prefix != "external") return false
        val p = relPath.replace('\\', '/')
        return p == rimeDirName || p.startsWith("$rimeDirName/")
    }

    private fun exportZip(dest: File, exportTime: Long) {
        ZipOutputStream(FileOutputStream(dest).buffered()).use { zip ->
            writeTree(sharedPrefsDir, "shared_prefs", zip)
            writeTree(dataBasesDir, "databases", zip)
            writeTree(externalDir, "external", zip)
            zip.putNextEntry(ZipEntry("qiwo-metadata.json"))
            zip.write(
                JSONObject()
                    .put("packageName", appContext.packageName)
                    .put("exportTime", exportTime)
                    .toString(2).toByteArray()
            )
            zip.closeEntry()
        }
    }

    private fun writeTree(srcDir: File, prefix: String, zip: ZipOutputStream) {
        if (!srcDir.exists()) return
        zip.putNextEntry(ZipEntry("$prefix/"))
        srcDir.walkTopDown().forEach { f ->
            val rel = f.relativeTo(srcDir).path
            if (rel.isEmpty() || shouldSkip(prefix, rel)) return@forEach
            if (f.isDirectory) {
                zip.putNextEntry(ZipEntry("$prefix/${rel.replace('\\', '/')}/"))
            } else if (f.isFile) {
                zip.putNextEntry(ZipEntry("$prefix/${rel.replace('\\', '/')}"))
                f.inputStream().use { it.copyTo(zip) }
            }
        }
    }

    private fun importZip(src: File) {
        val tempDir = File(appContext.cacheDir, "qiwo-platform-import").apply {
            deleteRecursively(); mkdirs()
        }
        try {
            ZipInputStream(src.inputStream().buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.replace('\\', '/')
                    // zip 路径防穿越 + 双保险排除 rime 子树
                    if (!name.contains("..") && !name.startsWith("external/$rimeDirName")) {
                        val out = File(tempDir, name)
                        if (entry.isDirectory) out.mkdirs()
                        else {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { zip.copyTo(it) }
                        }
                    }
                    entry = zip.nextEntry
                }
            }
            // 设备级键：把本机当前 XML 中的值改补进导入的 prefs XML
            patchDeviceLevelKeys(File(tempDir, "shared_prefs/${defaultPrefsFileName()}"))
            // 覆盖式拷贝（不清目录）
            File(tempDir, "shared_prefs").takeIf { it.isDirectory }
                ?.copyRecursively(sharedPrefsDir, overwrite = true)
            File(tempDir, "databases").takeIf { it.isDirectory }
                ?.copyRecursively(dataBasesDir, overwrite = true)
            File(tempDir, "external").takeIf { it.isDirectory }
                ?.copyRecursively(externalDir, overwrite = true)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** 在导入的 prefs XML 里，用本机当前值替换设备级键（本机没有则从导入中移除）。 */
    private fun patchDeviceLevelKeys(importedXml: File) {
        if (!importedXml.exists()) return
        val currentXml = File(sharedPrefsDir, defaultPrefsFileName())
        val currentLines = if (currentXml.exists()) currentXml.readLines() else emptyList()
        var text = importedXml.readText()
        for (key in DEVICE_LEVEL_PREF_KEYS) {
            val entryRegex = Regex("""^\s*<[^>]*name="$key"[^>]*/>\s*$""", RegexOption.MULTILINE)
            val localLine = currentLines.firstOrNull { it.contains("name=\"$key\"") }
            text = entryRegex.replace(text, "")
            if (localLine != null) {
                text = text.replace("</map>", "$localLine\n</map>")
            }
        }
        importedXml.writeText(text)
    }
}
