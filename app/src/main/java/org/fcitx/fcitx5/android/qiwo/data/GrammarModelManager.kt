/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Pure file/network logic. [applyChange] must pause Rime around the mutation and redeploy afterwards. */
class GrammarModelManager(
    private val model: Model = WANXIANG,
    private val applyChange: ((() -> Unit) -> Unit) = { it() }
) {
    class VerificationException(message: String) : IOException(message)
    data class Model(val url: String, val size: Long, val sha256: String)
    enum class State { NotInstalled, Enabled, InstalledInactive, SizeMismatch }
    data class Status(val state: State, val bytes: Long, val expectedBytes: Long)
    data class Progress(val bytes: Long, val total: Long) {
        val percent: Int get() = ((bytes * 100) / total).toInt().coerceIn(0, 100)
        val downloadedMb: Double get() = bytes / 1048576.0
        val totalMb: Double get() = total / 1048576.0
    }

    companion object {
        private val operating = AtomicBoolean(false)
        const val FILE_NAME = "wanxiang-lts-zh-hans.gram"
        const val GRAMMAR_FILE = "qiwo_grammar.yaml"
        // Authority: qiwo-releases/updates/grammar-models.json (schema 1).
        val WANXIANG = Model(
            "https://github.com/amzxyz/rime-wanxiang-data/releases/download/LTS/wanxiang-lts-zh-hans.gram",
            383928364L,
            "9dee9f9135e46dd953cfd4d233d566d839f2447738503d6047211b2313ef8bf6"
        )
        private var cached: Pair<Long, Model>? = null

        @Synchronized fun releaseModel(): Model {
            val now = System.currentTimeMillis()
            cached?.takeIf { now < it.first }?.let { return it.second }
            val connection = URL("https://raw.githubusercontent.com/LeaWron/qiwo-releases/main/updates/grammar-models.json")
                .openConnection() as HttpURLConnection
            connection.connectTimeout = 3000
            connection.readTimeout = 3000
            val release = try {
                val index = org.json.JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                require(index.getInt("schema") == 1)
                val models = index.getJSONArray("models")
                val entry = (0 until models.length()).map(models::getJSONObject).single {
                    it.getString("id") == "wanxiang-lts-zh-hans" && it.getString("filename") == FILE_NAME
                }
                Model(entry.getString("url"), entry.getLong("size"), entry.getString("sha256")).also {
                    require(URL(it.url).protocol == "https" && it.size > 0 && it.sha256.matches(Regex("[a-f0-9]{64}")))
                }
            } catch (_: Exception) { null } finally { connection.disconnect() }
            val model = release ?: WANXIANG
            cached = (now + if (release == null) 60_000L else 3_600_000L) to model
            return model
        }
        val GRAMMAR_CONFIG = """
            grammar:
              language: wanxiang-lts-zh-hans
              collocation_max_length: 6
              collocation_min_length: 2
              collocation_penalty: -14
              non_collocation_penalty: -6
              weak_collocation_penalty: -100
              rear_penalty: -18
        """.trimIndent() + "\n"
    }

    init {
        require(model.size > 0 && model.sha256.matches(Regex("[a-f0-9]{64}")))
    }

    fun status(rimeUserDir: File): Status {
        val file = RimeDataFiles.child(rimeUserDir, FILE_NAME)
        if (!file.isFile) return Status(State.NotInstalled, 0, model.size)
        if (file.length() != model.size) return Status(State.SizeMismatch, file.length(), model.size)
        val grammar = RimeDataFiles.child(rimeUserDir, GRAMMAR_FILE)
        val enabled = grammar.isFile && grammar.useLines { lines ->
            lines.any { it.trim().matches(Regex("language:\\s*[\"']?wanxiang-lts-zh-hans[\"']?\\s*(#.*)?")) }
        }
        return Status(if (enabled) State.Enabled else State.InstalledInactive, file.length(), model.size)
    }

    fun downloadUrl(mirrorPrefix: String = ""): String {
        val prefix = mirrorPrefix.trim()
        val url = if (prefix.isEmpty() || prefix.endsWith("/")) prefix + model.url else "$prefix/${model.url}"
        require(URL(url).protocol in setOf("http", "https")) { "Mirror must use HTTP or HTTPS" }
        return url
    }

    private fun <T> exclusive(block: () -> T): T {
        check(operating.compareAndSet(false, true)) { "Another grammar model operation is running" }
        try { return block() } finally { operating.set(false) }
    }

    fun downloadAndInstall(
        rimeUserDir: File,
        mirrorPrefix: String = "",
        onProgress: (Progress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ) = exclusive {
        val connection = URL(downloadUrl(mirrorPrefix)).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 15000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("Accept-Encoding", "identity")
        try {
            checkCancelled(isCancelled)
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
            connection.inputStream.use { installStream(rimeUserDir, it, true, onProgress, isCancelled) }
        } finally {
            connection.disconnect()
        }
    }

    fun importLocalFile(
        rimeUserDir: File,
        inputStream: InputStream,
        verifySha256: Boolean = true,
        onProgress: (Progress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ) = exclusive { installStream(rimeUserDir, inputStream, verifySha256, onProgress, isCancelled) }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("Model operation cancelled")
    }

    private fun installStream(
        root: File, input: InputStream, verify: Boolean,
        progress: (Progress) -> Unit, cancelled: () -> Boolean
    ) {
        check(root.mkdirs() || root.isDirectory)
        val part = RimeDataFiles.child(root, ".$FILE_NAME.part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            progress(Progress(0, model.size))
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(65536)
                while (true) {
                    checkCancelled(cancelled)
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    size += count
                    if (verify && size > model.size) throw VerificationException("Model size exceeds the manifest")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    progress(Progress(size, model.size))
                }
                output.fd.sync()
            }
            checkCancelled(cancelled)
            if (size == 0L) throw VerificationException("Empty model file")
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (verify && (size != model.size || hash != model.sha256)) throw VerificationException("Model size or SHA-256 mismatch")
            applyChange {
                checkCancelled(cancelled)
                installVerified(root, part)
            }
        } finally {
            part.delete()
        }
    }

    private fun installVerified(root: File, part: File) {
        val modelFile = RimeDataFiles.child(root, FILE_NAME)
        val grammar = RimeDataFiles.child(root, GRAMMAR_FILE)
        val grammarPart = RimeDataFiles.child(root, ".$GRAMMAR_FILE.part")
        try {
            RimeDataFiles.write(grammarPart, GRAMMAR_CONFIG)
            replace(root, listOf(modelFile to part, grammar to grammarPart))
        } finally {
            grammarPart.delete()
        }
    }

    /** Same-directory renames, with old files kept until the complete model/config switch succeeds. */
    private fun replace(root: File, replacements: List<Pair<File, File?>>) {
        val backups = mutableListOf<Pair<File, File?>>()
        try {
            replacements.forEach { (target, staged) ->
                require(!target.exists() || target.isFile) { "Target is not a file" }
                val backup = if (target.exists()) RimeDataFiles.child(root, ".${target.name}.${UUID.randomUUID()}.bak") else null
                if (backup != null) check(target.renameTo(backup)) { "Cannot back up ${target.name}" }
                backups.add(target to backup)
                if (staged != null) check(staged.renameTo(target)) { "Cannot install ${target.name}" }
            }
            RimeDataFiles.clearBuild(root)
        } catch (error: Exception) {
            backups.asReversed().forEach { (target, backup) ->
                if (target.exists()) check(target.delete()) { "Cannot roll back ${target.name}" }
                if (backup != null) check(backup.renameTo(target)) { "Cannot restore ${target.name}" }
            }
            throw error
        }
        backups.forEach { (_, backup) -> backup?.delete() }
    }

    fun uninstall(rimeUserDir: File) = exclusive {
        applyChange {
            replace(rimeUserDir, listOf(
                RimeDataFiles.child(rimeUserDir, FILE_NAME) to null,
                RimeDataFiles.child(rimeUserDir, GRAMMAR_FILE) to null
            ))
        }
    }
}
