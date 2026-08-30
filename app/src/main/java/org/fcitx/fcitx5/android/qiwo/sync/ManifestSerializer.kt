/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import org.json.JSONObject
import java.time.Instant

/** Manifest JSON 序列化，与 qiwo-sync-core 的 serde 输出字段严格一致。 */
object ManifestSerializer {

    fun toJsonBytes(manifest: SyncManifest): ByteArray {
        val json = JSONObject().apply {
            put("version", manifest.version)
            put("deviceId", manifest.deviceId)
            put("frontend", manifest.frontend)
            put("updatedAtUtc", manifest.updatedAtUtc.toString())
            val filesObj = JSONObject()
            for ((path, entry) in manifest.files) {
                filesObj.put(path, JSONObject().apply {
                    put("relativePath", entry.relativePath)
                    put("size", entry.size)
                    put("sha256", entry.sha256)
                    put("lastWriteUtc", entry.lastWriteUtc.toString())
                })
            }
            put("files", filesObj)
        }
        return json.toString(2).toByteArray(Charsets.UTF_8)
    }

    fun fromJsonBytes(bytes: ByteArray): SyncManifest {
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        val filesObj = json.optJSONObject("files") ?: JSONObject()
        val files = mutableMapOf<String, SyncFileEntry>()
        for (key in filesObj.keys()) {
            val entryObj = filesObj.getJSONObject(key)
            files[key] = SyncFileEntry(
                relativePath = entryObj.optString("relativePath", key),
                size = entryObj.optLong("size", 0),
                sha256 = entryObj.optString("sha256", ""),
                lastWriteUtc = parseInstant(entryObj.optString("lastWriteUtc"))
            )
        }
        return SyncManifest(
            version = json.optInt("version", 1),
            deviceId = json.optString("deviceId", ""),
            frontend = json.optString("frontend", ""),
            updatedAtUtc = parseInstant(json.optString("updatedAtUtc")),
            files = files
        )
    }

    private fun parseInstant(str: String): Instant = try {
        Instant.parse(str)
    } catch (_: Exception) {
        Instant.EPOCH
    }
}
