/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import java.io.File

/**
 * WebDAV 设置，格式与桌面端（weasel）的 `.qiwo-sync/webdav.ini` 一致。
 *
 * **存在应用内部存储里，不在 rime 用户目录。** 后者是
 * `getExternalFilesDir()`，也就是 /sdcard/Android/data/<pkg>/... —— 而
 * minSdk 是 23，Android 10 以下没有分区存储，任何拿到 READ_EXTERNAL_STORAGE
 * 的应用都能读到那里的文件（当年文件管理器、相册、清理工具普遍持有该权限），
 * 而这个文件里有 WebDAV 明文密码。所有版本上它还能被文件管理器和 USB(MTP)
 * 看到。内部存储只有本应用可读。
 *
 * 凭据本来就不会被上传：`.qiwo-sync/` 在 FileSelector 的排除目录里，而且包含
 * 规则是白名单。挪位置解决的是**本机上被其他应用读走**。
 */
data class WebDavConfig(
    val serverUrl: String = "",
    val remotePath: String = "qiwo-rime-sync",
    val username: String = "",
    val password: String = "",
    val deviceId: String = "",
    val autoSync: Boolean = false,
    val autoSyncMinutes: Int = DEFAULT_AUTO_SYNC_MINUTES
) {
    val isConfigured: Boolean get() = serverUrl.isNotBlank()

    /** 完整远端根地址。 */
    val remoteUrl: String?
        get() = if (!isConfigured) null
        else serverUrl.trimEnd('/') + "/" + remotePath.trim('/')

    fun save(configDir: File) {
        val file = File(configDir, SyncConstants.WEBDAV_INI)
        file.parentFile?.mkdirs()
        file.writeText(
            buildString {
                appendLine("[webdav]")
                appendLine("server_url=$serverUrl")
                appendLine("remote_path=$remotePath")
                appendLine("username=$username")
                appendLine("password=$password")
                appendLine("device_id=$deviceId")
                appendLine("auto_sync=${if (autoSync) "1" else "0"}")
                appendLine("auto_sync_minutes=${autoSyncMinutes.coerceAtLeast(MIN_AUTO_SYNC_MINUTES)}")
            }
        )
    }

    companion object {
        const val DEFAULT_AUTO_SYNC_MINUTES = 360
        const val MIN_AUTO_SYNC_MINUTES = 15

        /**
         * @param configDir 内部存储里的配置目录
         * @param legacyDir 旧位置（rime 用户目录，外部存储）。传入时做一次性
         *   迁移：读出来、写进 [configDir]、**删掉旧文件**。只停止写入是不够的，
         *   旧的明文密码会一直留在外部存储上。
         */
        fun load(configDir: File, legacyDir: File? = null): WebDavConfig {
            val file = File(configDir, SyncConstants.WEBDAV_INI)
            if (!file.exists() && legacyDir != null) {
                val legacy = File(legacyDir, SyncConstants.WEBDAV_INI)
                if (legacy.isFile) {
                    val migrated = parse(legacy)
                    migrated.save(configDir)
                    // 迁移的意义就在这一步：删掉外部存储上那份明文。
                    legacy.delete()
                    return migrated
                }
            }
            if (!file.exists()) return WebDavConfig()
            return parse(file)
        }

        private fun parse(file: File): WebDavConfig {
            val map = mutableMapOf<String, String>()
            runCatching {
                file.readLines().forEach { raw ->
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("[") || line.startsWith("#")) return@forEach
                    val idx = line.indexOf('=')
                    if (idx > 0) map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            return WebDavConfig(
                serverUrl = map["server_url"].orEmpty(),
                remotePath = map["remote_path"].takeUnless { it.isNullOrBlank() } ?: "qiwo-rime-sync",
                username = map["username"].orEmpty(),
                password = map["password"].orEmpty(),
                deviceId = map["device_id"].orEmpty(),
                autoSync = map["auto_sync"] == "1",
                autoSyncMinutes = map["auto_sync_minutes"]?.toIntOrNull()
                    ?.takeIf { it >= MIN_AUTO_SYNC_MINUTES } ?: DEFAULT_AUTO_SYNC_MINUTES
            )
        }
    }
}
