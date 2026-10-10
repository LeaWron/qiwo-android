/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import java.io.File
import java.time.Instant

/**
 * Qiwo WebDAV 同步（与桌面端 qiwo-sync-core 协议对齐）。
 *
 * 协议要点：
 * - 本地状态目录 `.qiwo-sync/`（manifest.json、backups/）
 * - 远端清单 `.qiwo-sync-manifest.json`
 * - manifest JSON 字段：version/deviceId/frontend/updatedAtUtc/files{relativePath,size,sha256,lastWriteUtc}
 */
enum class SyncMode { Push, Pull, Sync }

data class SyncRequest(
    val deviceId: String,
    val rimeUserDir: File,
    val remoteUrl: String?,
    val username: String?,
    val password: String?,
    val mode: SyncMode,
    val dryRun: Boolean = false
)

data class SyncSummary(
    val mode: SyncMode,
    val deviceId: String,
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val conflictsBackedUp: Int = 0,
    val skipped: Int = 0,
    val errors: List<String> = emptyList(),
    val messages: List<String> = emptyList(),
    val appliedChanges: List<SyncChanges.Change> = emptyList()
) {
    val hasErrors: Boolean get() = errors.isNotEmpty()
}

data class SyncFileEntry(
    val relativePath: String,
    val size: Long,
    val sha256: String,
    val lastWriteUtc: Instant
)

data class SyncManifest(
    val version: Int = 1,
    val deviceId: String,
    val frontend: String = FRONTEND,
    val updatedAtUtc: Instant = Instant.now(),
    val files: Map<String, SyncFileEntry> = emptyMap()
) {
    companion object {
        const val FRONTEND = "qiwo-android"
        val Empty = SyncManifest(deviceId = "", frontend = "", files = emptyMap())
    }
}

object SyncConstants {
    const val STATE_DIR = ".qiwo-sync"
    const val LOCAL_MANIFEST = "$STATE_DIR/manifest.json"
    const val BACKUP_DIR = "$STATE_DIR/backups"
    const val REMOTE_MANIFEST = ".qiwo-sync-manifest.json"
    const val WEBDAV_INI = "$STATE_DIR/webdav.ini"

    /** 下载暂存文件后缀，落盘完成后 rename 到位；FileSelector 排除它。 */
    const val STAGING_SUFFIX = ".qiwo-part"
}

/** 本地或远端清单损坏——与「不存在」区分开，绝不能静默当成空清单。 */
class CorruptManifestException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
