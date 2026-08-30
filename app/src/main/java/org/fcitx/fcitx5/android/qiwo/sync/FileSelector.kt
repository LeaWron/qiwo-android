/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

/** 同步文件选择规则，与 qiwo-sync-core 的 FileSelector 严格一致。 */
object FileSelector {

    private val includedExact = setOf("custom_phrase.txt", "symbols.yaml")
    private val includedExtensions = listOf(".custom.yaml", ".schema.yaml", ".dict.yaml")
    private val includedDirectories = listOf("opencc/", "lua/", "sync/")
    private val excludedDirectories = listOf(".git/", "${SyncConstants.STATE_DIR}/", "build/")
    private val excludedExtensions = listOf(".bin")
    private val excludedSuffixes = listOf(".table.bin", ".reverse.bin", ".userdb")

    fun shouldSync(relativePath: String): Boolean {
        val path = relativePath.replace('\\', '/').trimStart('/')
        val lower = path.lowercase()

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
