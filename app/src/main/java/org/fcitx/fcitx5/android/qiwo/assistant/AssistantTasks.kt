/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant

import kotlinx.coroutines.*
import org.fcitx.fcitx5.android.qiwo.sync.QiwoSync
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Tasks outlive the assistant page; cancellation waits for native/file writes to finish. */
object AssistantTasks {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var active: Job? = null
    private var state: JSONObject? = null
    private val terminal = setOf("succeeded", "failed", "cancelled", "interrupted")
    private val file: File get() = File(QiwoSync.rimeUserDir, ".qiwo-sync/assistant-native-task.json")

    @Synchronized fun isRunning(): Boolean = active?.isActive == true

    @Synchronized fun snapshot(): JSONObject? {
        if (state == null && file.isFile) {
            val previous = try { JSONObject(file.readText()) } catch (_: org.json.JSONException) {
                file.delete()
                return null
            }
            if (previous.optString("phase") !in terminal) previous.put("phase", "interrupted")
            state = previous
        }
        return state?.let { JSONObject(it.toString()) }
    }
    @Synchronized private fun write(value: JSONObject) {
        state = value
        file.parentFile!!.mkdirs()
        val temporary = File(file.parentFile, file.name+".part")
        temporary.writeText(value.toString())
        check(temporary.renameTo(file)) { "无法保存助手任务状态" }
    }
    @Synchronized fun phase(value: String) {
        val task = state ?: return
        if (active?.isActive != true || value in terminal || value == "idle") return
        write(JSONObject(task.toString()).put("phase", value))
    }
    @Synchronized fun cancel(id: String): Boolean {
        val task = state ?: return false
        if (task.optString("id") != id || task.optString("phase") in terminal) return false
        task.put("cancelRequested", true);write(task)
        active?.cancel(CancellationException("User cancelled assistant task"))
        return true
    }
    suspend fun <T> track(kind: String, succeeded: (T) -> Boolean = { true }, operation: suspend () -> T): T {
        val currentJob = currentCoroutineContext()[Job]
        val owns = synchronized(this) {
            if (active?.isActive == true) false else {
                val id=MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().toByteArray()).joinToString("") { "%02x".format(it) }
                write(JSONObject().put("id",id).put("kind",kind).put("phase","checking").put("cancelRequested",false))
                active=currentJob
                true
            }
        }
        try {
            val result=operation()
            if(owns) synchronized(this) { write(JSONObject(state!!.toString()).put("phase",if(succeeded(result)) "succeeded" else "failed")) }
            return result
        } catch(error: Throwable) {
            if(owns) synchronized(this) { write(JSONObject(state!!.toString()).put("phase",if(error is CancellationException) "cancelled" else "failed")
                .put("message",error.message ?: "任务未完成")) }
            throw error
        } finally { if(owns) synchronized(this) { active=null } }
    }

    @Synchronized fun start(kind: String, operation: suspend () -> String): JSONObject {
        if (active?.isActive == true || QiwoSync.isBusy()) return JSONObject().put("ok", false).put("text", "另一项同步或维护任务正在执行")
        val id = MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().toByteArray()).joinToString("") { "%02x".format(it) }
        write(JSONObject().put("id", id).put("kind", kind).put("phase", "checking").put("cancelRequested", false))
        val job = scope.launch(start=CoroutineStart.LAZY) {
            try {
                val message = operation()
                synchronized(this@AssistantTasks) { write(JSONObject(state!!.toString()).put("phase", "succeeded").put("message", message)) }
            } catch (_: CancellationException) {
                synchronized(this@AssistantTasks) { write(JSONObject(state!!.toString()).put("phase", "cancelled").put("message", "任务已取消，已下载内容及待处理记录保留")) }
            } catch (error: Exception) {
                synchronized(this@AssistantTasks) { write(JSONObject(state!!.toString()).put("phase", "failed").put("message", error.message ?: "任务失败")) }
            }
        }
        active=job;job.start()
        return JSONObject().put("ok", true).put("text", "任务已开始").put("nativeTaskId", id)
    }
}
