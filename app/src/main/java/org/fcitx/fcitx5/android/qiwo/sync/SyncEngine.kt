/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 同时在途的传输数上限，与 qiwo-sync-core 的 TRANSFER_CONCURRENCY 取值一致。
 * 取 4 是因为不少 WebDAV 主机（尤其 Nextcloud）在更高并发下会限流或 503，
 * 而这里要赚的是隐藏往返延迟，四路已经够。
 */
private const val TRANSFER_CONCURRENCY = 4

/**
 * WebDAV push/pull/sync 引擎，语义与 qiwo-sync-core 的 SyncEngine 对齐：
 * 基于上次 manifest 的三方比较做冲突检测，冲突时备份本地、保留远端。
 */
class SyncEngine {

    suspend fun execute(request: SyncRequest): SyncSummary = withContext(Dispatchers.IO) {
        if (request.remoteUrl.isNullOrEmpty()) {
            return@withContext SyncSummary(
                mode = request.mode, deviceId = request.deviceId,
                errors = listOf("RemoteUrl is required for WebDAV sync.")
            )
        }
        val before = if (request.dryRun) emptySet() else SyncChanges.pending(request.rimeUserDir).let { (it.merge + it.deploy + it.review).map { c -> c.id }.toSet() }
        if (!request.dryRun) { request.rimeUserDir.mkdirs();SyncChanges.fileResult(request.rimeUserDir, "running") }
        try {
            val summary = when (request.mode) {
                SyncMode.Push -> push(request)
                SyncMode.Pull -> pull(request)
                SyncMode.Sync -> sync(request)
            }
            if (request.dryRun) summary else {
                SyncChanges.fileResult(request.rimeUserDir, if (summary.hasErrors) "failed" else "succeeded")
                SyncChanges.updateHint(request.rimeUserDir)
                val pending = SyncChanges.pending(request.rimeUserDir)
                summary.copy(appliedChanges = (pending.merge + pending.deploy + pending.review).filter { it.id !in before })
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            if (!request.dryRun) SyncChanges.fileResult(request.rimeUserDir, "cancelled")
            throw cancel
        } catch (error: Exception) {
            if (!request.dryRun) SyncChanges.fileResult(request.rimeUserDir, "failed")
            throw error
        }
    }

    /** Run before native export/import too, so deleted foreign caches are not imported. */
    suspend fun prepare(request: SyncRequest) = withContext(Dispatchers.IO) {
        if (request.dryRun) return@withContext
        val webDav = WebDavClient(requireNotNull(request.remoteUrl), request.username, request.password)
        val remote = readRemoteManifest(webDav)
        // An absent manifest means a new remote, not proof that cached files were deleted.
        if (remote !== SyncManifest.Empty) SnapshotCache.prune(request, webDav, remote)
    }

    private suspend fun push(request: SyncRequest): SyncSummary {
        val webDav = WebDavClient(request.remoteUrl!!, request.username, request.password)
        if (!request.dryRun) webDav.ensureRootAsync()

        val remoteManifest = readRemoteManifest(webDav)
        if (!request.dryRun && remoteManifest !== SyncManifest.Empty) SnapshotCache.prune(request, webDav, remoteManifest)
        val localFiles = scanLocalFiles(request.rimeUserDir)
        var uploaded = 0
        val errors = mutableListOf<String>()

        val plan = localFiles.keys.filter { !SnapshotCache.foreign(it, request.deviceId) }.sorted().map { TransferAction.Upload(it) }
        val outcomes = executePlan(request, webDav, plan)
        for (action in plan) {
            if (outcomes[action.path] == true) uploaded++
            else errors.add("upload failed: ${action.path}")
        }

        val manifest = createManifest(request, SnapshotCache.published(localFiles, remoteManifest.files, request.deviceId))
        if (!request.dryRun && errors.isEmpty()) {
            writeLocalManifest(request.rimeUserDir, manifest)
            webDav.putBytesAsync(
                SyncConstants.REMOTE_MANIFEST, ManifestSerializer.toJsonBytes(manifest)
            )
        }
        return SyncSummary(
            mode = SyncMode.Push, deviceId = request.deviceId,
            uploaded = uploaded, errors = errors,
            messages = listOf("Pushed $uploaded file(s).")
        )
    }

    private suspend fun pull(request: SyncRequest): SyncSummary {
        val webDav = WebDavClient(request.remoteUrl!!, request.username, request.password)
        val remoteManifest = readRemoteManifest(webDav)
        if (!request.dryRun && remoteManifest !== SyncManifest.Empty) SnapshotCache.prune(request, webDav, remoteManifest)
        var downloaded = 0
        var skipped = 0
        val errors = mutableListOf<String>()

        val plan = remoteManifest.files.keys.sorted()
            .filter { FileSelector.shouldSync(it) }
            .map { TransferAction.Download(it) }
        skipped += remoteManifest.files.size - plan.size
        val outcomes = executePlan(request, webDav, plan)
        for (action in plan) {
            if (outcomes[action.path] == true) downloaded++
            else errors.add("download failed: ${action.path}")
        }

        if (!request.dryRun) {
            writeLocalManifest(
                request.rimeUserDir,
                createManifest(request, scanLocalFiles(request.rimeUserDir))
            )
        }
        return SyncSummary(
            mode = SyncMode.Pull, deviceId = request.deviceId,
            downloaded = downloaded, skipped = skipped, errors = errors,
            messages = listOf("Pulled $downloaded file(s).")
        )
    }

    private suspend fun sync(request: SyncRequest): SyncSummary {
        val webDav = WebDavClient(request.remoteUrl!!, request.username, request.password)
        if (!request.dryRun) webDav.ensureRootAsync()

        val previousManifest = readLocalManifest(request.rimeUserDir)
        val remoteManifest = readRemoteManifest(webDav)
        if (!request.dryRun && remoteManifest !== SyncManifest.Empty) SnapshotCache.prune(request, webDav, remoteManifest)
        val localFiles = scanLocalFiles(request.rimeUserDir)
        var uploaded = 0
        var downloaded = 0
        var skipped = 0
        var conflicts = 0
        val errors = mutableListOf<String>()
        val messages = mutableListOf<String>()

        val allPaths = (localFiles.keys + remoteManifest.files.keys).distinct().sorted()
        val plan = mutableListOf<TransferAction>()

        for (path in allPaths) {
            if (!FileSelector.shouldSync(path)) {
                skipped++
                continue
            }
            val localEntry = localFiles[path]
            val remoteEntry = remoteManifest.files[path]
            val previousEntry = previousManifest.files[path]

            if (localEntry != null && remoteEntry != null && localEntry.sha256 == remoteEntry.sha256) {
                skipped++
                continue
            }
            val localChanged = localEntry != null &&
                (previousEntry == null || localEntry.sha256 != previousEntry.sha256)
            val remoteChanged = remoteEntry != null &&
                (previousEntry == null || remoteEntry.sha256 != previousEntry.sha256)

            val action = when {
                SnapshotCache.foreign(path, request.deviceId) -> when {
                    remoteEntry == null -> null
                    localEntry == null -> TransferAction.Download(path)
                    else -> TransferAction.ResolveConflict(path)
                }

                localEntry != null && remoteEntry == null ->
                    TransferAction.Upload(path)

                localEntry == null && remoteEntry != null ->
                    TransferAction.Download(path)

                localEntry != null && remoteEntry != null && localChanged && !remoteChanged ->
                    TransferAction.Upload(path)

                localEntry != null && remoteEntry != null && !localChanged && remoteChanged ->
                    TransferAction.Download(path)

                // 双方都改：备份本地，保留远端
                localEntry != null && remoteEntry != null && localChanged && remoteChanged ->
                    TransferAction.ResolveConflict(path)

                localEntry != null && remoteEntry != null ->
                    if (localEntry.lastWriteUtc >= remoteEntry.lastWriteUtc) {
                        TransferAction.Upload(path)
                    } else {
                        TransferAction.Download(path)
                    }

                else -> null
            }

            if (action == null) skipped++ else plan.add(action)
        }

        // 决策与执行分两趟：决策是纯的、有序的，传输随后并发执行。原来每个
        // 文件一次往返地串行走，而 sync/ 下是每台设备一套词典快照，移动网络
        // 上光 RTT 就压过传输本身。计数仍按「成功才计」，与原行为一致。
        val outcomes = executePlan(request, webDav, plan)
        for (action in plan) {
            if (outcomes[action.path] != true) {
                errors.add(
                    when (action) {
                        is TransferAction.Upload -> "upload failed: ${action.path}"
                        else -> "download failed: ${action.path}"
                    }
                )
                continue
            }
            when (action) {
                is TransferAction.Upload -> uploaded++
                is TransferAction.Download -> downloaded++
                is TransferAction.ResolveConflict -> {
                    downloaded++
                    conflicts++
                    messages.add("Conflict backed up, remote kept: ${action.path}")
                }
            }
        }

        if (!request.dryRun && errors.isEmpty()) {
            val finalManifest = createManifest(request, SnapshotCache.published(scanLocalFiles(request.rimeUserDir), remoteManifest.files, request.deviceId))
            writeLocalManifest(request.rimeUserDir, finalManifest)
            webDav.putBytesAsync(
                SyncConstants.REMOTE_MANIFEST, ManifestSerializer.toJsonBytes(finalManifest)
            )
        }
        messages.add("Uploaded $uploaded, downloaded $downloaded, conflicts $conflicts.")
        return SyncSummary(
            mode = SyncMode.Sync, deviceId = request.deviceId,
            uploaded = uploaded, downloaded = downloaded,
            conflictsBackedUp = conflicts, skipped = skipped,
            errors = errors, messages = messages
        )
    }

    // ---- 传输计划 ----

    /** 一条路径的处置。由决策阶段产出，由 [executePlan] 执行。 */
    private sealed interface TransferAction {
        val path: String

        data class Upload(override val path: String) : TransferAction
        data class Download(override val path: String) : TransferAction

        /** 双方都改：先备份本地副本，再取远端的。 */
        data class ResolveConflict(override val path: String) : TransferAction
    }

    /**
     * 以有界并发执行计划，返回 path -> 是否成功。
     *
     * 上限与 qiwo-sync-core 的 TRANSFER_CONCURRENCY 一致：不少 WebDAV 主机
     * （尤其 Nextcloud）在更高并发下会限流或 503，而隐藏 RTT 四路已经够。
     * 与 Rust 侧不同的是这里不「首错即止」，沿用原有的「收集错误、继续」语义。
     */
    private suspend fun executePlan(
        request: SyncRequest,
        webDav: WebDavClient,
        plan: List<TransferAction>
    ): Map<String, Boolean> {
        if (request.dryRun) return plan.associate { it.path to true }

        return coroutineScope {
            val gate = Semaphore(TRANSFER_CONCURRENCY)
            plan.map { action ->
                async {
                    action.path to gate.withPermit {
                        val target = File(request.rimeUserDir, action.path)
                        when (action) {
                            is TransferAction.Upload ->
                                webDav.putFileAsync(action.path, target)

                            is TransferAction.Download, is TransferAction.ResolveConflict -> {
                                if (action is TransferAction.ResolveConflict) backupLocalFile(request.rimeUserDir, action.path)
                                val staged = File(request.rimeUserDir, ".qiwo-sync/downloads/${java.util.UUID.randomUUID()}")
                                if (webDav.getFileAsync(action.path, staged)) {
                                    SyncChanges.apply(request.rimeUserDir, action.path, staged, request.deviceId)
                                    true
                                } else false
                            }
                        }
                    }
                }
            }.awaitAll().toMap()
        }
    }

    // ---- 辅助 ----

    private fun scanLocalFiles(rimeDir: File): Map<String, SyncFileEntry> {
        val result = mutableMapOf<String, SyncFileEntry>()
        if (!rimeDir.exists()) return result
        rimeDir.walkTopDown()
            .onEnter { dir ->
                val rel = dir.relativeTo(rimeDir).path.replace('\\', '/')
                rel.isEmpty() || FileSelectorDirGuard.mayContainSyncedFiles(rel)
            }
            .filter { it.isFile }
            .forEach { file ->
                val rel = file.relativeTo(rimeDir).path.replace('\\', '/')
                if (FileSelector.shouldSync(rel)) {
                    result[rel] = SyncFileEntry(
                        relativePath = rel,
                        size = file.length(),
                        sha256 = sha256(file),
                        lastWriteUtc = Instant.ofEpochMilli(file.lastModified())
                    )
                }
            }
        return result
    }

    private fun createManifest(
        request: SyncRequest,
        files: Map<String, SyncFileEntry>
    ) = SyncManifest(
        deviceId = request.deviceId,
        frontend = SyncManifest.FRONTEND,
        updatedAtUtc = Instant.now(),
        files = files
    )

    private fun writeLocalManifest(rimeDir: File, manifest: SyncManifest) {
        val file = File(rimeDir, SyncConstants.LOCAL_MANIFEST)
        file.parentFile?.mkdirs()
        runCatching { file.writeBytes(ManifestSerializer.toJsonBytes(manifest)) }
    }

    /**
     * 读取上次同步的基线。
     *
     * 文件不存在 = 本机首次同步，空基线是正确起点。
     * 文件损坏 ≠ 空基线：那会让两端内容不同的文件全部判为「双方都改」，
     * 走冲突分支被远端覆盖。必须报错，让用户决定是否重建基线。
     * 与 qiwo-sync-core 的 read_local_manifest 一致。
     */
    private fun readLocalManifest(rimeDir: File): SyncManifest {
        val file = File(rimeDir, SyncConstants.LOCAL_MANIFEST)
        if (!file.exists()) return SyncManifest.Empty
        return runCatching { ManifestSerializer.fromJsonBytes(file.readBytes()) }
            .getOrElse {
                throw CorruptManifestException(
                    "本地同步清单已损坏：${file.absolutePath}——删除它可重建本机基线", it
                )
            }
    }

    /** 远端没有清单 = 该远端从未被同步过；清单损坏则报错，理由同上。 */
    private suspend fun readRemoteManifest(webDav: WebDavClient): SyncManifest {
        val bytes = webDav.getBytesAsync(SyncConstants.REMOTE_MANIFEST) ?: return SyncManifest.Empty
        return runCatching {
            val raw = org.json.JSONObject(String(bytes, Charsets.UTF_8))
            require(raw.has("files") && raw.get("files") is org.json.JSONObject)
            ManifestSerializer.fromJsonBytes(bytes).also { manifest ->
                require(manifest.version == 1 && manifest.files.keys.all { path ->
                    path.isNotEmpty() && path.split('/').all { it.isNotEmpty() && it != "." && it != ".." && !it.contains('\\') && !it.contains(':') && it.none(Char::isISOControl) }
                } && manifest.files.all { (path, entry) -> entry.relativePath == path })
            }
        }
            .getOrElse {
                throw CorruptManifestException(
                    "远端同步清单已损坏：${SyncConstants.REMOTE_MANIFEST}——在服务器上删除它可重新发布", it
                )
            }
    }

    private fun backupLocalFile(rimeDir: File, relativePath: String) {
        val src = File(rimeDir, relativePath)
        if (!src.exists()) return
        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
            .withZone(ZoneOffset.UTC).format(Instant.now())
        val dst = File(rimeDir, "${SyncConstants.BACKUP_DIR}/$relativePath.$timestamp.bak")
        runCatching {
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
        }
    }

    companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = fis.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** 目录级剪枝：避免深入必然被排除的大目录（build/、.userdb、.qiwo-sync/、.git/）。 */
private object FileSelectorDirGuard {
    fun mayContainSyncedFiles(relDir: String): Boolean {
        val lower = relDir.lowercase().trimEnd('/') + "/"
        if (lower.startsWith("build/")) return false
        if (lower.startsWith(".git/")) return false
        if (lower.startsWith("${SyncConstants.STATE_DIR}/")) return false
        if (lower.trimEnd('/').endsWith(".userdb")) return false
        return true
    }
}
