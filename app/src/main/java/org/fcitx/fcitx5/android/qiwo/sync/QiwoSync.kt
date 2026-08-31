/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import android.os.Build
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File

/**
 * Qiwo 同步编排：
 * 1. 对齐 installation.yaml 的 installation_id 与 device-id（与桌面端一致）
 * 2. 触发 rime `sync_user_data`（导出本机词典快照到 sync/<device-id>/）
 * 3. 执行 WebDAV 文件级同步（含 sync/ 快照交换）
 * 4. 再次触发 rime `sync_user_data`（合并各设备快照进本机词典）
 */
object QiwoSync {

    val rimeUserDir: File
        get() = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "data/rime")

    fun defaultDeviceId(): String =
        safeDeviceId("android-${Build.MODEL.ifBlank { "device" }}")

    /**
     * 把配置的设备标识规范成在所有落点都安全的形式。
     *
     * 它不只是个标签：会成为 `sync/` 下的目录名、WebDAV 路径的一段，以及
     * `installation.yaml` 里 `installation_id: "..."` 双引号标量的内容。
     * 此前这里完全没有净化，设置页那个自由文本框里打个引号就会写出
     * `installation_id: "my"device"` —— 非法 YAML，Rime 部署直接失败且没有
     * 任何线索；换行更糟，会往文件里注入额外的行。
     *
     * 与 qiwo-sync-core 的 `installation::safe_device_id` **逐条对应**，
     * 由 `device_id_cases.jsonl` 固定。两边必须一起改，否则同一个设备名在
     * 桌面和 Android 上会算出不同的 `sync/<id>/` 目录。
     */
    fun safeDeviceId(deviceId: String): String {
        val out = StringBuilder(deviceId.length)
        for (ch in deviceId) {
            val mapped = ch.lowercaseChar().let {
                if (it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-') it
                else '-'
            }
            // 折叠连续的替换字符
            if (mapped == '-' && out.isNotEmpty() && out.last() == '-') continue
            out.append(mapped)
        }
        val trimmed = out.toString().trim('-')
        return trimmed.ifEmpty { "unknown" }
    }

    /**
     * 凭据的存放位置——内部存储，**不是** [rimeUserDir]。
     *
     * rimeUserDir 在外部存储是有意的（用户要能自己改 Rime 配置文件），但
     * webdav.ini 里有明文密码：minSdk 23，Android 10 以下任何拿到
     * READ_EXTERNAL_STORAGE 的应用都能读走它。内部存储只有本应用可读。
     */
    private val configDir: File
        get() = appContext.filesDir

    fun loadConfig(): WebDavConfig =
        WebDavConfig.load(configDir, legacyDir = rimeUserDir).let {
            if (it.deviceId.isBlank()) it.copy(deviceId = defaultDeviceId()) else it
        }

    fun saveConfig(config: WebDavConfig) = config.save(configDir)

    suspend fun probe(config: WebDavConfig): Pair<Boolean, String> {
        val url = config.remoteUrl ?: return false to "未配置服务器地址"
        return WebDavClient(url, config.username, config.password).probeAsync()
    }

    /**
     * 执行同步。[withUserDict] 为 true 时联动 rime 词典快照导出/合并。
     */
    suspend fun run(
        mode: SyncMode,
        withUserDict: Boolean = true
    ): SyncSummary {
        val config = loadConfig()
        if (!config.isConfigured) {
            return SyncSummary(
                mode = mode, deviceId = config.deviceId,
                errors = listOf("尚未配置 WebDAV 服务器")
            )
        }

        val idChanged = ensureInstallationId(config.deviceId)

        val connection = FcitxDaemon.connect(javaClass.name)
        try {
            if (withUserDict) {
                runCatching {
                    if (idChanged) {
                        // 运行中的 rime 按启动时的旧 installation_id 缓存了同步目录，
                        // 改写 installation.yaml 后需先 deploy 重新加载
                        connection.runOnReady { setAddonSubConfig("rime", "deploy") }
                    }
                    // 导出本机词典快照到 sync/<installation_id>/
                    connection.runOnReady { setAddonSubConfig("rime", "sync") }
                }.onFailure { Timber.w(it, "rime pre-sync failed") }
            }

            // 引擎现在会为「清单损坏」和「远端读取失败」抛异常，而不是把它们
            // 静默降级成空清单——那会让所有本地文件被判为「仅本地存在」而全量
            // 重传，并发布一份丢掉其他设备条目的清单。这里转成 errors 上报：
            // 用户在设置页能看到，SyncWorker 会 Result.retry()，且因为
            // hasErrors 为真，后续的 platform 层推送不会带着坏状态继续。
            var summary = try {
                SyncEngine().execute(
                    SyncRequest(
                        deviceId = config.deviceId,
                        rimeUserDir = rimeUserDir,
                        remoteUrl = config.remoteUrl,
                        username = config.username.takeIf { it.isNotBlank() },
                        password = config.password.takeIf { it.isNotBlank() },
                        mode = mode
                    )
                )
            } catch (e: Exception) {
                Timber.w(e, "sync aborted")
                SyncSummary(
                    mode = mode,
                    deviceId = config.deviceId,
                    errors = listOf(e.message ?: e.javaClass.simpleName)
                )
            }

            // platform/android 层：应用配置 zip（LWW）。拉取模式不动它；
            // 远端更新时不覆盖，仅提示到设置页手动应用
            if (mode != SyncMode.Pull && !summary.hasErrors) {
                val webDav = WebDavClient(
                    config.remoteUrl!!,
                    config.username.takeIf { it.isNotBlank() },
                    config.password.takeIf { it.isNotBlank() }
                )
                // 「远端更新」和「查不出来」必须分开：原来两者都是 null，出错时
                // 会落进 else 去 push，把别的设备刚推上去的更新配置覆盖掉——
                // LWW 保护在最需要它的时候（网络/服务端异常）恰好失效。
                // 查不出来就不推，宁可这一轮不同步。
                val newer = runCatching { PlatformSync.hasNewerRemote(webDav) }
                summary = when {
                    newer.isFailure -> {
                        Timber.w(newer.exceptionOrNull(), "platform meta check failed")
                        summary.copy(
                            messages = summary.messages +
                                "platform config check failed, upload skipped"
                        )
                    }

                    newer.getOrNull() != null -> summary.copy(
                        messages = summary.messages +
                            appContext.getString(
                                org.fcitx.fcitx5.android.R.string.qiwo_sync_platform_newer_hint
                            )
                    )

                    else -> {
                        val ok = runCatching { PlatformSync.push(webDav, config.deviceId) }
                            .getOrDefault(false)
                        if (ok) summary
                        else summary.copy(
                            messages = summary.messages + "platform config upload skipped"
                        )
                    }
                }
            }

            if (withUserDict && mode != SyncMode.Push && !summary.hasErrors) {
                // 合并拉下来的各设备快照；随后重新部署使配置类变更生效
                runCatching {
                    connection.runOnReady { setAddonSubConfig("rime", "sync") }
                    connection.runOnReady { setAddonSubConfig("rime", "deploy") }
                }.onFailure { Timber.w(it, "rime post-sync failed") }
            }
            return summary
        } finally {
            FcitxDaemon.disconnect(javaClass.name)
        }
    }

    /**
     * 使 installation.yaml 的 installation_id 与 device-id 保持一致，并把旧
     * `sync/<old-id>/` 快照迁移到 `sync/<device-id>/`（桌面端同款行为）。
     * @return installation_id 是否发生了变更（需要 rime 重新部署才生效）
     */
    private fun ensureInstallationId(deviceId: String): Boolean {
        if (deviceId.isBlank()) return false
        // 净化后再写入：原样拼接会让引号/换行破坏 installation.yaml
        val safeId = safeDeviceId(deviceId)
        return runCatching {
            val file = File(rimeUserDir, "installation.yaml")
            val lines = if (file.exists()) file.readLines().toMutableList() else mutableListOf()
            val idLine = "installation_id: \"$safeId\""
            val idx = lines.indexOfFirst { it.trimStart().startsWith("installation_id:") }
            val oldId = if (idx >= 0) {
                lines[idx].substringAfter(':').trim().trim('"', '\'')
            } else null
            if (oldId == safeId) return false
            if (idx >= 0) lines[idx] = idLine else lines.add(idLine)
            file.parentFile?.mkdirs()
            file.writeText(lines.joinToString("\n", postfix = "\n"))
            if (!oldId.isNullOrBlank()) migrateSyncDir(safeDeviceId(oldId), safeId)
            true
        }.onFailure { Timber.w(it, "ensureInstallationId failed") }.getOrDefault(false)
    }

    private fun migrateSyncDir(oldId: String, newId: String) {
        if (oldId == newId) return
        val oldDir = File(rimeUserDir, "sync/$oldId")
        if (!oldDir.isDirectory) return
        val newDir = File(rimeUserDir, "sync/$newId")
        newDir.mkdirs()
        oldDir.listFiles()?.forEach { f ->
            val dst = File(newDir, f.name)
            if (!dst.exists()) f.renameTo(dst)
        }
        if (oldDir.listFiles().isNullOrEmpty()) oldDir.delete()
        Timber.i("migrated rime sync dir: $oldId -> $newId")
    }
}
