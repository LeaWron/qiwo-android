/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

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
        when (request.mode) {
            SyncMode.Push -> push(request)
            SyncMode.Pull -> pull(request)
            SyncMode.Sync -> sync(request)
        }
    }

    private suspend fun push(request: SyncRequest): SyncSummary {
        val webDav = WebDavClient(request.remoteUrl!!, request.username, request.password)
        if (!request.dryRun) webDav.ensureRootAsync()

        val localFiles = scanLocalFiles(request.rimeUserDir)
        var uploaded = 0
        val errors = mutableListOf<String>()

        for ((path, _) in localFiles.entries.sortedBy { it.key }) {
            if (!request.dryRun) {
                val ok = webDav.putFileAsync(path, File(request.rimeUserDir, path))
                if (!ok) {
                    errors.add("upload failed: $path")
                    continue
                }
            }
            uploaded++
        }

        val manifest = createManifest(request, localFiles)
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
        var downloaded = 0
        var skipped = 0
        val errors = mutableListOf<String>()

        for ((path, _) in remoteManifest.files.entries.sortedBy { it.key }) {
            if (!FileSelector.shouldSync(path)) {
                skipped++
                continue
            }
            if (!request.dryRun) {
                val ok = webDav.getFileAsync(path, File(request.rimeUserDir, path))
                if (!ok) {
                    errors.add("download failed: $path")
                    continue
                }
            }
            downloaded++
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
        val localFiles = scanLocalFiles(request.rimeUserDir)
        var uploaded = 0
        var downloaded = 0
        var skipped = 0
        var conflicts = 0
        val errors = mutableListOf<String>()
        val messages = mutableListOf<String>()

        val allPaths = (localFiles.keys + remoteManifest.files.keys).distinct().sorted()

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

            suspend fun up(): Boolean {
                if (request.dryRun) return true
                return webDav.putFileAsync(path, File(request.rimeUserDir, path))
                    .also { if (!it) errors.add("upload failed: $path") }
            }

            suspend fun down(): Boolean {
                if (request.dryRun) return true
                return webDav.getFileAsync(path, File(request.rimeUserDir, path))
                    .also { if (!it) errors.add("download failed: $path") }
            }

            when {
                localEntry != null && remoteEntry == null ->
                    if (up()) uploaded++

                localEntry == null && remoteEntry != null ->
                    if (down()) downloaded++

                localEntry != null && remoteEntry != null && localChanged && !remoteChanged ->
                    if (up()) uploaded++

                localEntry != null && remoteEntry != null && !localChanged && remoteChanged ->
                    if (down()) downloaded++

                localEntry != null && remoteEntry != null && localChanged && remoteChanged -> {
                    // 冲突：备份本地，保留远端
                    if (!request.dryRun) backupLocalFile(request.rimeUserDir, path)
                    if (down()) {
                        downloaded++
                        conflicts++
                        messages.add("Conflict backed up, remote kept: $path")
                    }
                }

                localEntry != null && remoteEntry != null ->
                    if (localEntry.lastWriteUtc >= remoteEntry.lastWriteUtc) {
                        if (up()) uploaded++
                    } else {
                        if (down()) downloaded++
                    }

                else -> skipped++
            }
        }

        if (!request.dryRun) {
            val finalManifest = createManifest(request, scanLocalFiles(request.rimeUserDir))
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
        return runCatching { ManifestSerializer.fromJsonBytes(bytes) }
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
