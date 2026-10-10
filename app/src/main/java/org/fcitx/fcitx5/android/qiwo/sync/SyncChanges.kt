package org.fcitx.fcitx5.android.qiwo.sync

import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/** Same purposes and generation-scoped acknowledgements as the shared Rust core. */
object SyncChanges {
    data class Change(val id: String, val path: String, val purpose: String, val operation: String)
    data class Pending(val merge: List<Change>, val deploy: List<Change>, val review: List<Change>)
    private fun id() = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "")
    fun classify(path: String, actor: String): String {
        val parts = path.split('/'); val name = parts.last().lowercase()
        if (parts.any { it.startsWith('.') } || path.lowercase().startsWith("build/") || name in setOf("user.yaml", "installation.yaml")) return "internal"
        if (parts.size == 3 && parts[0] == "sync" && parts[1] != actor && name.endsWith(".userdb.txt")) return "learning-snapshot"
        val purpose = when {
            name.endsWith(".schema.yaml") -> "schema"
            name.endsWith(".dict.yaml") || name == "custom_phrase.txt" -> "dictionary"
            name.endsWith(".custom.yaml") || name in setOf("default.yaml", "weasel.yaml", "squirrel.yaml", "ibus_rime.yaml", "fcitx5.yaml") -> "configuration"
            else -> "unknown"
        }
        return if (parts.size >= 3 && parts[0] == "sync" && purpose != "unknown") "snapshot-archive" else purpose
    }
    private fun hash(file: File): String? = if (!file.isFile) null else MessageDigest.getInstance("SHA-256").let { digest ->
        file.inputStream().use { input -> val buffer = ByteArray(65536); while (true) { val count = input.read(buffer);if (count < 0) break;digest.update(buffer, 0, count) } }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun write(file: File, value: JSONObject) {
        file.parentFile!!.mkdirs()
        val temporary = File(file.parentFile, ".${id()}.qiwo-part")
        FileOutputStream(temporary).use { it.write(value.toString().toByteArray());it.fd.sync() }
        check(temporary.renameTo(file)) { "Cannot persist sync state" }
    }
    @Synchronized
    fun apply(root: File, path: String, staged: File?, actor: String): Change? {
        require(path.isNotBlank() && !File(path).isAbsolute && path.split('/').none { it == ".." || it == "." || it.isEmpty() }) { "Unsafe sync path" }
        val target = File(root, path)
        require(target.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Sync path escapes user directory" }
        val before = hash(target);val after = staged?.let(::hash)
        if (before == after) { staged?.delete();return null }
        val purpose = classify(path, actor);val id = id()
        val operation = if (before == null) "added" else if (after == null) "deleted" else "modified"
        val event = JSONObject().put("id", id).put("path", path).put("purpose", purpose).put("operation", operation)
            .put("beforeHash", before ?: JSONObject.NULL).put("afterHash", after ?: JSONObject.NULL).put("committed", false)
        val record = File(root, ".qiwo-sync/applied-changes/$id.json")
        if (purpose != "internal") write(record, event)
        if (purpose in setOf("configuration", "schema", "dictionary")) write(File(root, ".qiwo-sync/deploy-hint.json"), JSONObject().put("hasPendingDeploy", true))
        if (staged == null) check(target.delete()) else {
            target.parentFile!!.mkdirs();check(staged.renameTo(target)) { "Cannot apply downloaded file" }
        }
        if (purpose == "internal") return null
        write(record, event.put("committed", true))
        return Change(id, path, purpose, operation)
    }
    @Synchronized
    fun pending(root: File): Pending {
        val acknowledged = mutableSetOf<String>()
        File(root, ".qiwo-sync/apply-tasks").listFiles()?.filter { it.extension == "json" }?.forEach { file ->
            val task = JSONObject(file.readText());if (task.optString("outcome") == "succeeded") {
                val ids = task.getJSONArray("changes");for (i in 0 until ids.length()) acknowledged.add(ids.getString(i))
            }
        }
        val changes = File(root, ".qiwo-sync/applied-changes").listFiles()?.filter { it.extension == "json" }?.mapNotNull { file ->
            val event = JSONObject(file.readText());val id = event.getString("id");val path = event.getString("path")
            require(id.matches(Regex("[a-f0-9]{64}")) && path.isNotBlank() && !File(path).isAbsolute &&
                path.split('/').none { it == ".." || it == "." || it.isEmpty() } &&
                File(root, path).canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Invalid sync change record" }
            if (id in acknowledged || (!event.optBoolean("committed") && hash(File(root, path)) != event.optString("afterHash").takeUnless { it == "null" || it.isEmpty() })) null
            else Change(id, path, event.getString("purpose"), event.getString("operation"))
        }.orEmpty()
        return Pending(changes.filter { it.purpose == "learning-snapshot" }, changes.filter { it.purpose in setOf("configuration", "schema", "dictionary") },
            changes.filter { it.purpose in setOf("unknown", "snapshot-archive") })
    }
    @Synchronized
    fun begin(root: File, kind: String): String {
        require(kind in setOf("merge", "deploy"))
        val pending = pending(root);val changes = if (kind == "merge") pending.merge else pending.deploy;val token = id()
        write(File(root, ".qiwo-sync/apply-tasks/$token.json"), JSONObject().put("id", token).put("kind", kind)
            .put("changes", JSONArray(changes.map { it.id })).put("outcome", "running").put("startedAtUtc", java.time.Instant.now().toString()))
        return token
    }
    @Synchronized
    fun complete(root: File, token: String, outcome: String) {
        require(token.matches(Regex("[a-f0-9]{64}")) && outcome in setOf("succeeded", "failed", "cancelled"))
        val file = File(root, ".qiwo-sync/apply-tasks/$token.json");val task = JSONObject(file.readText())
        val captured = task.getJSONArray("changes")
        require((0 until captured.length()).all { captured.getString(it).matches(Regex("[a-f0-9]{64}")) }) { "Invalid apply receipt" }
        check(task.getString("outcome") == "running");write(file, task.put("outcome", outcome))
        if (outcome == "succeeded") {
            val ids = task.getJSONArray("changes");for (i in 0 until ids.length()) File(root, ".qiwo-sync/applied-changes/${ids.getString(i)}.json").delete()
        }
        updateHint(root)
    }
    @Synchronized
    fun updateHint(root: File) = write(File(root, ".qiwo-sync/deploy-hint.json"), JSONObject().put("hasPendingDeploy", pending(root).deploy.isNotEmpty()))
    @Synchronized
    fun claimDeploymentNotification(root: File): Int {
        val file = File(root, ".qiwo-sync/notified-deploy-changes.json")
        val seen = if (file.exists()) JSONObject(file.readText()).getJSONArray("changes") else JSONArray()
        val ids = (0 until seen.length()).map { seen.getString(it) }.toSet()
        val pending = pending(root).deploy
        val fresh = pending.filter { it.id !in ids }
        if (fresh.isNotEmpty()) write(file, JSONObject().put("changes", JSONArray(pending.map { it.id })))
        return fresh.map { it.path }.distinct().size
    }

    @Synchronized
    fun resultText(root: File): String {
        val file = File(root, ".qiwo-sync/file-sync-result.json")
        val fileText = if (!file.exists()) "尚未同步" else when (JSONObject(file.readText()).optString("outcome")) {
            "succeeded" -> "最近文件同步已完成"
            "failed" -> "最近文件同步未全部完成"
            "cancelled" -> "最近文件同步已取消"
            else -> "最近文件同步未结束，已应用内容已保留"
        }
        val tasks = File(root, ".qiwo-sync/apply-tasks").listFiles()?.filter { it.extension == "json" }
            ?.map { JSONObject(it.readText()) }?.sortedByDescending { it.optString("startedAtUtc") }.orEmpty()
        return listOf(fileText) .plus(listOf("merge", "deploy").mapNotNull { kind ->
            tasks.firstOrNull { it.optString("kind") == kind }?.let {
                val stage = if (kind == "merge") "词库合并" else "Rime 部署"
                when (it.optString("outcome")) {
                    "succeeded" -> "最近一次${stage}完成"
                    "failed" -> "最近一次${stage}失败，待处理记录已保留"
                    "cancelled" -> "最近一次${stage}已取消"
                    else -> "最近一次${stage}尚未完成"
                }
            }
        }).joinToString("；")
    }

    @Synchronized
    fun fileResult(root: File, outcome: String) = write(File(root, ".qiwo-sync/file-sync-result.json"), JSONObject().put("id", id()).put("outcome", outcome))
}
