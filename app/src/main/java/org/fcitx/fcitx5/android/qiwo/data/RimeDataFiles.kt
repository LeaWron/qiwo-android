/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.data

import java.io.File
import java.io.FileOutputStream

/** File operations shared by startup cleanup and model changes; never follow cache symlinks. */
internal object RimeDataFiles {
    fun child(root: File, name: String): File {
        val parent = root.canonicalFile
        val file = File(parent, name)
        require(file.canonicalFile == file.absoluteFile) { "Refusing symbolic link: $name" }
        return file
    }

    fun clearBuild(root: File) = remove(File(root.canonicalFile, "build"))

    private fun remove(file: File) {
        if (file.canonicalFile != file.absoluteFile) {
            check(file.delete()) { "Cannot remove cache link" }
            return
        }
        if (!file.exists()) return
        if (file.isDirectory) {
            val children = checkNotNull(file.listFiles()) { "Cannot list cache" }
            children.forEach(::remove)
        }
        check(file.delete()) { "Cannot remove cache entry" }
    }

    fun write(file: File, text: String) {
        val temporary = child(file.parentFile!!, ".${file.name}.qiwo-part")
        try {
            FileOutputStream(temporary).use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            check(temporary.renameTo(file)) { "Cannot atomically replace ${file.name}" }
        } finally {
            temporary.delete()
        }
    }
}
