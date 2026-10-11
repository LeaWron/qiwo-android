/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.qiwo.sync.*
import org.json.JSONObject

/** Calls the same Rust core used by the desktop assistant. No WebView-supplied paths or credentials. */
object SharedCore {
    private object Bundled { init { System.loadLibrary("qiwo_assistant_core") }
        fun invoke(command: String, payload: String) = callNative(command, payload)
    }
    private fun call(command: String, payload: String): String {
        val plugin = AssistantPlugin.resolve()
        return if (plugin.call == null) Bundled.invoke(command, payload) else plugin.invoke(command, payload)
    }
    @JvmStatic private external fun callNative(command: String, payload: String): String

    fun request(config: WebDavConfig, mode: SyncMode = SyncMode.Sync) = JSONObject()
        .put("frontend", "qiwo-android").put("rimeUserDir", QiwoSync.rimeUserDir.absolutePath)
        .put("remoteUrl", config.remoteUrl ?: JSONObject.NULL)
        .put("username", config.username.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        .put("password", config.password.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        .put("deviceId", config.deviceId).put("mode", mode.name.lowercase()).put("dryRun", false)

    suspend fun invoke(command: String, args: JSONObject = JSONObject(), config: WebDavConfig = QiwoSync.loadConfig()): Any =
        withContext(Dispatchers.IO + NonCancellable) {
            val result = JSONObject(call(command, JSONObject().put("request", request(config)).put("args", args).toString()))
            check(result.getBoolean("ok")) { result.optString("error", "共享助手操作失败") }
            result.get("value")
        }

    suspend fun sync(syncRequest: SyncRequest): SyncSummary = withContext(Dispatchers.IO + NonCancellable) {
        val config = WebDavConfig(serverUrl = syncRequest.remoteUrl.orEmpty(), remotePath = "", username = syncRequest.username.orEmpty(),
            password = syncRequest.password.orEmpty(), deviceId = syncRequest.deviceId)
        val payload = request(config, syncRequest.mode).put("rimeUserDir", syncRequest.rimeUserDir.absolutePath)
            .put("remoteUrl", syncRequest.remoteUrl ?: JSONObject.NULL).put("dryRun", syncRequest.dryRun)
        val result = JSONObject(call("run_sync", JSONObject().put("request", payload).toString()))
        check(result.getBoolean("ok")) { result.optString("error", "文件同步失败，待处理状态已保留") }
        val value = result.getJSONObject("value")
        val messages = value.optJSONArray("messages")
        val changes = value.optJSONArray("appliedChanges")
        SyncSummary(mode=syncRequest.mode, deviceId=value.getString("deviceId"), uploaded=value.getInt("uploaded"),
            downloaded=value.getInt("downloaded"), conflictsBackedUp=value.getInt("conflictsBackedUp"), skipped=value.getInt("skipped"),
            messages=if(messages==null) emptyList() else (0 until messages.length()).map { messages.getString(it) },
            appliedChanges=if(changes==null) emptyList() else (0 until changes.length()).map {
                val change=changes.getJSONObject(it)
                SyncChanges.Change(change.getString("id"), change.getString("path"), change.getString("purpose"), change.getString("operation"))
            })
    }
}
