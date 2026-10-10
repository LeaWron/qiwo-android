/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

/**
 * 同步文件选择规则，与 qiwo-sync-core 的 `file_selector.rs` 严格一致。
 * **两处必须同时改**，否则一端上传的文件另一端不认。
 *
 * 只同步「个人层」。方案、词典、opencc、lua 随安装包进共享数据目录
 * （Android 的 usr/share/rime-data），每台设备都一样，同步它们等于往用户
 * 自托管的 WebDAV 推 ~44MB 可再分发数据，也违背「主词库=分发不同步」。
 * 用户真正写的东西在 *.custom.yaml、custom_phrase.txt 和 sync/ 快照里。
 */
object FileSelector {

    private val includedExact = setOf("custom_phrase.txt")
    private val includedExtensions = listOf(".custom.yaml")
    private val includedDirectories = listOf("sync/")
    private val excludedDirectories = listOf(".git/", "${SyncConstants.STATE_DIR}/", "build/")
    // .bin 已覆盖 .table.bin / .reverse.bin；.qiwo-part 是下载中断留下的暂存文件
    private val excludedExtensions = listOf(".bin", SyncConstants.STAGING_SUFFIX)
    private val excludedSuffixes = listOf(".userdb")
    // Rime 导出也会把这两项复制到 sync/<id>/，仍应保留为设备本地状态。
    private val excludedFiles = setOf("user.yaml", "installation.yaml", "qiwo-corrector-debug.txt")

    fun shouldSync(relativePath: String): Boolean {
        val path = relativePath.replace('\\', '/').trimStart('/')
        val lower = path.lowercase()
        if (lower.substringAfterLast('/') in excludedFiles) return false

        if (excludedDirectories.any { lower.startsWith(it) }) return false
        // 排除路径中含 .userdb 的目录段
        if (lower.split('/').any { it.endsWith(".userdb") }) return false
        if (excludedSuffixes.any { lower.endsWith(it) }) return false
        if (excludedExtensions.any { lower.endsWith(it) }) return false

        val fileName = path.substringAfterLast('/')
        if (includedExact.any { it.equals(fileName, ignoreCase = true) }) return true
        if (includedExtensions.any { lower.endsWith(it) }) return true
        if (includedDirectories.any { lower.startsWith(it) }) return true

        return false
    }
}
