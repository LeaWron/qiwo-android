/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import android.os.Build
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File

/**
 * Qiwo 同步编排：
 * 1. 对齐 installation.yaml 的 installation_id 与 device-id（与桌面端一致）
 * 2. 等待输入空闲，安全导出本机词典快照到 sync/<device-id>/
 * 3. 执行 WebDAV 文件级同步（含 sync/ 快照交换）
 * 4. 仅有其他设备的学习快照变化时再次等待空闲并合并；配置变化保留为待部署
 */
object QiwoSync {

    private val syncGate = Mutex()
    fun isBusy(): Boolean = syncGate.isLocked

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
    ): SyncSummary = syncGate.withLock {
        org.fcitx.fcitx5.android.qiwo.assistant.AssistantTasks.track("sync", { !it.hasErrors }) { runLocked(mode, withUserDict) }
    }

    private suspend fun runLocked(mode: SyncMode, withUserDict: Boolean): SyncSummary {
        val config = loadConfig()
        if (!config.isConfigured) {
            return SyncSummary(
                mode = mode, deviceId = config.deviceId,
                errors = listOf("尚未配置 WebDAV 服务器")
            )
        }

        val connection = FcitxDaemon.connect(javaClass.name)
        var leaseHeld = false
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                leaseHeld = connection.runOnReady { acquireSyncLease() }
            }
            ensureInstallationId(config.deviceId)
            if (withUserDict && mode != SyncMode.Pull) {
                org.fcitx.fcitx5.android.qiwo.assistant.AssistantTasks.phase("waiting-export")
                try { nativeOperation(connection, "qiwo-export") }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (error: Exception) { return SyncSummary(mode = mode, deviceId = config.deviceId,
                    errors = listOf(error.message ?: "本机词库导出失败，未开始网络同步")) }
            }

            // 引擎现在会为「清单损坏」和「远端读取失败」抛异常，而不是把它们
            // 静默降级成空清单——那会让所有本地文件被判为「仅本地存在」而全量
            // 重传，并发布一份丢掉其他设备条目的清单。这里转成 errors 上报：
            // 用户在设置页能看到，SyncWorker 会 Result.retry()，且因为
            // hasErrors 为真，后续的 platform 层推送不会带着坏状态继续。
            org.fcitx.fcitx5.android.qiwo.assistant.AssistantTasks.phase("network")
            var summary = try {
                org.fcitx.fcitx5.android.qiwo.assistant.SharedCore.sync(
                    SyncRequest(
                        deviceId = config.deviceId,
                        rimeUserDir = rimeUserDir,
                        remoteUrl = config.remoteUrl,
                        username = config.username.takeIf { it.isNotBlank() },
                        password = config.password.takeIf { it.isNotBlank() },
                        mode = mode
                    )
                )
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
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

            if (withUserDict && mode != SyncMode.Push && SyncChanges.pending(rimeUserDir).merge.isNotEmpty()) {
                org.fcitx.fcitx5.android.qiwo.assistant.AssistantTasks.phase("waiting-merge")
                val token = SyncChanges.begin(rimeUserDir, "merge")
                try {
                    nativeOperation(connection, "qiwo-merge")
                    SyncChanges.complete(rimeUserDir, token, "succeeded")
                    summary = summary.copy(messages = summary.messages + "词库合并完成")
                } catch (cancel: NativeOperationCancelled) {
                    SyncChanges.complete(rimeUserDir, token, if (cancel.completed) "succeeded" else "cancelled")
                    throw cancel
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    SyncChanges.complete(rimeUserDir, token, "cancelled");throw cancel
                } catch (error: Exception) {
                    SyncChanges.complete(rimeUserDir, token, "failed")
                    summary = summary.copy(errors = summary.errors + "文件已同步，词库尚未合并：${error.message ?: "导入失败"}")
                }
            }
            val pending = SyncChanges.pending(rimeUserDir)
            if (pending.deploy.isNotEmpty()) summary = summary.copy(messages = summary.messages +
                "另有 ${pending.deploy.map { it.path }.distinct().size} 个配置、方案或词典文件更新，需手动部署后生效")
            if (pending.review.isNotEmpty()) summary = summary.copy(messages = summary.messages + "有未知文件或设备备份缓存需要检查用途")
            notifyPendingDeployment()
            return summary
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Timber.w(error, "safe sync task did not finish")
            return SyncSummary(mode = mode, deviceId = config.deviceId,
                errors = listOf(error.message ?: "同步任务未完成，待处理记录已保留"))
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    if (leaseHeld) kotlinx.coroutines.withTimeout(5_000L) {
                        connection.runOnReady { setAddonSubConfig("rime", "qiwo-end-sync") }
                    }
                }
                finally { FcitxDaemon.disconnect(javaClass.name) }
            }
        }
    }

    /**
     * 使 installation.yaml 的 installation_id 与 device-id 保持一致，并把旧
     * `sync/<old-id>/` 快照迁移到 `sync/<device-id>/`（桌面端同款行为）。
     * @return installation_id 是否发生了变更（需要 rime 重新部署才生效）
     */
    private class NativeOperationCancelled(val completed: Boolean) : kotlinx.coroutines.CancellationException("Native operation cancelled after safe completion")
    private suspend fun nativeOperation(connection: org.fcitx.fcitx5.android.daemon.FcitxConnection, operation: String) {
        suspend fun status(): String = connection.runOnReady {
            getAddonSubConfig("rime", "qiwo-sync-state").syncStatusValue("Phase") ?: error("输入法不支持安全同步，请升级齐我输入法")
        }
        suspend fun waitSafely(): Boolean {
            while (true) {
                val phase = status()
                org.fcitx.fcitx5.android.qiwo.assistant.AssistantTasks.phase(phase)
                when (phase) {
                    "succeeded" -> return true
                    "failed", "cancelled" -> return false
                    "idle" -> error("原生词库任务未开始")
                }
                kotlinx.coroutines.delay(100)
            }
        }
        var started = false
        try {
            val completed = kotlinx.coroutines.withTimeoutOrNull(300_000L) {
                val protocol = connection.runOnReady { getAddonSubConfig("rime", "qiwo-sync-state").syncStatusValue("Protocol") }
                check(protocol == "qiwo-sync-apply-v1") { "输入法不支持安全同步，请升级" }
                connection.runOnReady {
                    setAddonSubConfig("rime", operation)
                    check(getAddonSubConfig("rime", "qiwo-sync-state").syncStatusValue("Operation") == operation) {
                        "输入法正执行其他维护任务，请稍后重试"
                    }
                    started = true
                }
                waitSafely()
            }
            if (completed == null) {
                if (started) kotlinx.coroutines.withTimeoutOrNull(5_000L) { connection.runOnReady { setAddonSubConfig("rime", "qiwo-cancel") } }
                error("原生词库任务超时（5 分钟），待处理记录已保留")
            }
            check(completed) { "原生词库任务失败，待处理记录已保留" }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            if (!started) throw cancel
            val completed = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                    connection.runOnReady { setAddonSubConfig("rime", "qiwo-cancel") }
                    waitSafely()
                } ?: error("等待原生词库任务取消超时")
            }
            throw NativeOperationCancelled(completed)
        }
    }

    suspend fun mergePending(): String = syncGate.withLock {
        if (SyncChanges.pending(rimeUserDir).merge.isEmpty()) return@withLock "没有待合并的学习快照"
        val connection = FcitxDaemon.connect(javaClass.name)
        val token = SyncChanges.begin(rimeUserDir, "merge")
        try {
            nativeOperation(connection, "qiwo-merge");SyncChanges.complete(rimeUserDir, token, "succeeded");"词库合并完成"
        } catch (cancel: NativeOperationCancelled) {
            SyncChanges.complete(rimeUserDir, token, if (cancel.completed) "succeeded" else "cancelled");throw cancel
        } catch (error: Exception) {
            SyncChanges.complete(rimeUserDir, token, "failed");throw error
        } finally { FcitxDaemon.disconnect(javaClass.name) }
    }

    private fun notifyPendingDeployment() {
        val newFiles = SyncChanges.claimDeploymentNotification(rimeUserDir)
        if (newFiles == 0) return
        try {
            val channel = "qiwo-pending-deployment"
            val manager = appContext.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
                android.app.NotificationChannel(channel, "Rime 待部署", android.app.NotificationManager.IMPORTANCE_LOW))
            manager.notify(0x7150, androidx.core.app.NotificationCompat.Builder(appContext, channel)
                .setSmallIcon(org.fcitx.fcitx5.android.R.drawable.ic_baseline_sync_24)
                .setContentTitle("Rime 配置或词典已更新")
                .setContentText("有 $newFiles 个新变更需手动部署，请到齐我同步设置查看")
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW).setOnlyAlertOnce(true)
                .setAutoCancel(true).build())
        } catch (error: SecurityException) { Timber.i(error, "Pending deployment notification permission unavailable") }
    }

    fun syncResultText(): String = SyncChanges.resultText(rimeUserDir)

    suspend fun awaitInputIdle() {
        val connection=FcitxDaemon.connect(javaClass.name+".idle")
        try {
            kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                while (!connection.runOnReady {
                    getAddonSubConfig("rime", "qiwo-sync-state").syncStatusValue("Quiet")?.equals("True",ignoreCase=true)==true
                }) kotlinx.coroutines.delay(100)
                true
            } ?: error("等待输入空闲超时（30 秒），请稍后重试")
        } finally { FcitxDaemon.disconnect(javaClass.name+".idle") }
    }

    /** A maintenance lease prevents independent native deploys while shared-core files are managed. */
    private suspend fun org.fcitx.fcitx5.android.core.FcitxAPI.acquireSyncLease(): Boolean {
        val status = getAddonSubConfig("rime", "qiwo-sync-state")
        check(status.syncStatusValue("Protocol") == "qiwo-sync-apply-v1") { "输入法不支持安全同步，请升级齐我输入法" }
        check(status.syncStatusValue("Lease")?.equals("False", ignoreCase = true) == true) {
            "输入法正执行其他维护任务，请稍后重试"
        }
        var lastState = status
        val acquired = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
            var granted = false
            while (!granted) {
                setAddonSubConfig("rime", "qiwo-begin-sync")
                val next = getAddonSubConfig("rime", "qiwo-sync-state")
                lastState = next
                granted = next.syncStatusValue("Lease")?.equals("True", ignoreCase = true) == true
                if (!granted) kotlinx.coroutines.delay(200)
            }
            true
        } == true
        check(acquired) {
            "输入法正执行其他维护任务，请稍后重试 (phase=${lastState.syncStatusValue("Phase")}, op=${lastState.syncStatusValue("Operation")}, quiet=${lastState.syncStatusValue("Quiet")}, lease=${lastState.syncStatusValue("Lease")})"
        }
        return true
    }

    suspend fun <T> withMaintenanceLease(block: suspend () -> T): T = syncGate.withLock {
        val connection = FcitxDaemon.connect(javaClass.name + ".assistant")
        var leaseHeld = false
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                leaseHeld = connection.runOnReady { acquireSyncLease() }
            }
            block()
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    if (leaseHeld) kotlinx.coroutines.withTimeout(5_000L) {
                        connection.runOnReady { setAddonSubConfig("rime", "qiwo-end-sync") }
                    }
                }
                finally { FcitxDaemon.disconnect(javaClass.name + ".assistant") }
            }
        }
    }

    suspend fun saveConfigSafely(config: WebDavConfig) = syncGate.withLock {
        val previous = loadConfig()
        val next = config.copy(deviceId=safeDeviceId(config.deviceId.ifBlank { defaultDeviceId() }))
        require(next.autoSyncMinutes >= WebDavConfig.MIN_AUTO_SYNC_MINUTES)
        saveConfig(next)
        SyncWorker.applySchedule(appContext)
        if (previous.deviceId != next.deviceId) {
            val connection = FcitxDaemon.connect(javaClass.name + ".device")
            try {
                ensureInstallationId(next.deviceId)
                nativeOperation(connection, "qiwo-reload-device")
            } finally { FcitxDaemon.disconnect(javaClass.name + ".device") }
        }
    }

    suspend fun <T> withExclusiveTask(block: suspend () -> T): T = syncGate.withLock { block() }

    fun pendingChanges(): SyncChanges.Pending = SyncChanges.pending(rimeUserDir)

    suspend fun deployPending(force: Boolean = false): String = syncGate.withLock {
        val connection = FcitxDaemon.connect(javaClass.name)
        val token = SyncChanges.begin(rimeUserDir, "deploy")
        try {
            nativeOperation(connection, "qiwo-deploy")
            SyncChanges.complete(rimeUserDir, token, "succeeded")
            "部署完成"
        } catch (cancel: NativeOperationCancelled) {
            SyncChanges.complete(rimeUserDir, token, if (cancel.completed) "succeeded" else "cancelled")
            throw cancel
        } catch (error: Exception) {
            SyncChanges.complete(rimeUserDir, token, "failed")
            throw error
        } finally { FcitxDaemon.disconnect(javaClass.name) }
    }

    /** Grammar files can be mmapped by Rime: replace them only after the engine has stopped. */
    suspend fun changeGrammarModel(change: () -> Unit): String = syncGate.withLock {
        val name = javaClass.name + ".grammar"
        val connection = FcitxDaemon.connect(name)
        var leaseHeld = false
        try {
            awaitInputIdle()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                leaseHeld = connection.runOnReady { acquireSyncLease() }
                val token = SyncChanges.begin(rimeUserDir, "deploy")
                try {
                    FcitxDaemon.stopFcitx()
                    leaseHeld = false // The stopped native instance released its lease.
                    try { change() } finally { FcitxDaemon.startFcitx() }
                    nativeOperation(connection, "qiwo-deploy")
                    SyncChanges.complete(rimeUserDir, token, "succeeded")
                    "部署完成"
                } catch (error: Exception) {
                    SyncChanges.complete(rimeUserDir, token, "failed")
                    throw error
                }
            }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    if (leaseHeld) kotlinx.coroutines.withTimeout(5_000L) {
                        connection.runOnReady { setAddonSubConfig("rime", "qiwo-end-sync") }
                    }
                }
                finally { FcitxDaemon.disconnect(name) }
            }
        }
    }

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
        }.onFailure { Timber.w(it, "ensureInstallationId failed") }.getOrThrow()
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
