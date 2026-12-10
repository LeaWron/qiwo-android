/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Qiwo: 用户目录旧数据副本遮蔽共享目录的防护（对应桌面 qiwo-sync-core init-frost 的
 * shadowed-backup）。librime 用户目录优先于共享目录：早期迁移把整套白霜数据导入
 * 了用户目录后，随 APK 分发的数据更新在该设备上永远不生效（方案、符号、lua 全被
 * 旧副本盖住）。每次启动在 fcitx 起来之前，把「共享目录里分发的、用户目录同一相对
 * 路径也存在」的文件挪进 <user>/qiwo-shadowed-backup/<时间戳>/（保留层级，只挪
 * 不删，写 MOVED.txt），个人层（*.custom.yaml、custom_phrase.txt、installation/
 * user.yaml、sync/、build/、*.userdb）一律不碰。
 */
package org.fcitx.fcitx5.android.qiwo.data

import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object RimeShadowGuard {

    const val BACKUP_DIR = "qiwo-shadowed-backup"

    private val PERSONAL_FILES = setOf(
        "custom_phrase.txt", "installation.yaml", "user.yaml", "default.custom.yaml",
        "wanxiang-lts-zh-hans.gram"
    )
    private val PERSONAL_DIRS = setOf("sync", "build", ".qiwo-sync", BACKUP_DIR, "trash")

    private fun isPersonal(rel: String): Boolean {
        val first = rel.substringBefore('/')
        if (first in PERSONAL_DIRS) return true
        val name = rel.substringAfterLast('/')
        return name in PERSONAL_FILES || name.endsWith(".custom.yaml") || name.contains(".userdb")
    }

    /**
     * @return 挪走的文件数；0 表示无遮蔽（或目录不存在/共享目录即用户目录）。
     */
    fun run(sharedDir: File, userDir: File): Int {
        if (!sharedDir.isDirectory || !userDir.isDirectory) return 0
        if (runCatching { sharedDir.canonicalPath == userDir.canonicalPath }.getOrDefault(false)) return 0
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val backupRoot = File(userDir, "$BACKUP_DIR/$stamp")
        val moved = mutableListOf<String>()
        sharedDir.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(sharedDir).path.replace(File.separatorChar, '/')
            if (isPersonal(rel)) return@forEach
            val shadow = File(userDir, rel)
            if (!shadow.isFile) return@forEach
            // An installed optional model plus its explicit grammar selection is user
            // configuration, not a stale bundled copy. Keep it across APK upgrades.
            if (rel == "qiwo_grammar.yaml" &&
                File(userDir, "wanxiang-lts-zh-hans.gram").isFile &&
                shadow.useLines { lines ->
                    lines.any { it.trim().matches(Regex("language:\\s*[\"']?wanxiang-lts-zh-hans[\"']?\\s*(#.*)?")) }
                }) return@forEach
            val dest = File(backupRoot, rel)
            dest.parentFile?.mkdirs()
            val ok = shadow.renameTo(dest) || runCatching {
                shadow.copyTo(dest, overwrite = true); shadow.delete()
            }.getOrDefault(false)
            if (!ok) {
                Timber.w("RimeShadowGuard: failed to move $rel")
                return@forEach
            }
            moved += rel
            // 挪空的目录移除（不动用户目录本身）
            var p = shadow.parentFile
            while (p != null && p != userDir && p.isDirectory && p.list()?.isEmpty() == true) {
                p.delete()
                p = p.parentFile
            }
        }
        if (moved.isNotEmpty()) {
            File(backupRoot, "MOVED.txt").writeText(
                "Qiwo: these files in the rime user directory shadowed the bundled shared data\n" +
                    "(user dir takes precedence in librime, so bundled updates never took effect).\n" +
                    "Moved here on $stamp; safe to delete. To restore, move them back.\n\n" +
                    moved.joinToString("\n") + "\n"
            )
            Timber.i("RimeShadowGuard: moved ${moved.size} shadowing files to $backupRoot")
        }
        return moved.size
    }
}
