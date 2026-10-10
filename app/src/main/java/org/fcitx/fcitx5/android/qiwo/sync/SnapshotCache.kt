/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.sync

import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** Each device owns its sync/<id>/ snapshot; other devices only hold caches. */
internal object SnapshotCache {
    fun foreign(path: String, actor: String): Boolean {
        val parts = path.split('/')
        return parts.size >= 3 && parts[0] == "sync" && parts[1] != actor
    }

    fun published(local: Map<String, SyncFileEntry>, remote: Map<String, SyncFileEntry>, actor: String): Map<String, SyncFileEntry> =
        local.filterKeys { !foreign(it, actor) } + remote.filterKeys { foreign(it, actor) }

    suspend fun prune(request: SyncRequest, webDav: WebDavClient, remote: SyncManifest) {
        val root = request.rimeUserDir.canonicalFile
        val sync = File(root, "sync")
        if (!sync.exists()) return
        check(sync.canonicalFile == sync.absoluteFile) { "快照缓存目录不能是符号链接" }
        val batch = UUID.randomUUID().toString()
        val emptyCandidates = mutableSetOf<File>()
        sync.walkTopDown().onEnter { directory ->
            check(directory.canonicalFile == directory.absoluteFile) { "快照缓存含符号链接" }
            true
        }.filter { it.isFile }.forEach { file ->
            check(file.canonicalFile == file.absoluteFile) { "快照缓存含符号链接" }
            val path = file.relativeTo(root).invariantSeparatorsPath
            if (!foreign(path, request.deviceId) || path.split('/').any { it.startsWith('.') } || remote.files.containsKey(path)) return@forEach
            // Missing manifest entries alone are insufficient: preserve untracked remote files.
            if (webDav.getBytesAsync(path) != null) return@forEach
            val before = SyncEngine.sha256(file)
            val backup = File(root, ".qiwo-sync/cleanup-backups/cache-$batch/$path")
            var parent: File? = backup.parentFile
            while (parent != null && parent != root) {
                check(parent.canonicalFile == parent.absoluteFile) { "备份路径不能是符号链接" }
                parent = parent.parentFile
            }
            check(backup.parentFile!!.mkdirs() || backup.parentFile!!.isDirectory)
            FileOutputStream(backup).use { output -> file.inputStream().use { it.copyTo(output) }; output.fd.sync() }
            check(SyncEngine.sha256(backup) == before && SyncEngine.sha256(file) == before) { "快照在备份期间发生变化" }
            SyncChanges.apply(root, path, null, request.deviceId)
            var directory = file.parentFile
            while (directory != null && directory != sync) {
                emptyCandidates.add(directory)
                directory = directory.parentFile
            }
        }
        emptyCandidates.sortedByDescending { it.path.length }.forEach { directory ->
            check(directory.canonicalFile == directory.absoluteFile) { "缓存目录不能是符号链接" }
            // File.delete uses rmdir for directories: it never removes children.
            if (directory.isDirectory && directory.list()?.isEmpty() == true) directory.delete()
        }
    }
}
