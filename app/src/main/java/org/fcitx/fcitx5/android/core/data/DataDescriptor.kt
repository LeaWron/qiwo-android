/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.core.data

import kotlinx.serialization.Serializable

typealias SHA256 = String

/**
 * A list of files with sha256
 */
@Serializable
data class DataDescriptor(
    /**
     * Implementation dependent, will be used to quick check if two descriptors are the same
     */
    val sha256: SHA256,
    /**
     * path -> sha256
     * sha256 will be empty if the path is a directory
     */
    val files: Map<String, SHA256>,
    /**
     * Symbolic links from target -> source
     */
    val symlinks: Map<String, String> = mapOf()
)

/**
 * Qiwo: 把路径键里的反斜杠归一化为 '/'。
 * 旧版 DataDescriptorPlugin 在 Windows 上生成的目录键是反斜杠（文件键是正斜杠），
 * 与 CI(Linux) 构建的 APK 混装时 diff 会把整棵 usr/share 当作已删除目录清掉。
 * 无论描述符来自 APK 资产还是设备上次保存的，读入即归一化，两边才可比。
 */
fun DataDescriptor.normalizedPaths(): DataDescriptor {
    if (files.keys.none { '\\' in it } && symlinks.none { '\\' in it.key || '\\' in it.value }) {
        return this
    }
    return DataDescriptor(
        sha256,
        files.mapKeys { it.key.replace('\\', '/') },
        symlinks.entries.associate { it.key.replace('\\', '/') to it.value.replace('\\', '/') }
    )
}