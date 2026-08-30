/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import java.io.File

/**
 * WebDAV 设置，存于 rime 用户目录 `.qiwo-sync/webdav.ini`，
 * 格式与桌面端（weasel）一致；该目录被同步规则排除，凭据不会上传。
 */
data class WebDavConfig(
    val serverUrl: String = "",
    val remotePath: String = "qiwo-rime-sync",
    val username: String = "",
    val password: String = "",
    val deviceId: String = "",
    val autoSync: Boolean = false
) {
    val isConfigured: Boolean get() = serverUrl.isNotBlank()

    /** 完整远端根地址。 */
    val remoteUrl: String?
        get() = if (!isConfigured) null
        else serverUrl.trimEnd('/') + "/" + remotePath.trim('/')

    fun save(rimeUserDir: File) {
        val file = File(rimeUserDir, SyncConstants.WEBDAV_INI)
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
            }
        )
    }

    companion object {
        fun load(rimeUserDir: File): WebDavConfig {
            val file = File(rimeUserDir, SyncConstants.WEBDAV_INI)
            if (!file.exists()) return WebDavConfig()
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
                autoSync = map["auto_sync"] == "1"
            )
        }
    }
}
