/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * 极简 WebDAV 客户端（HttpURLConnection，零外部依赖）。
 * PUT/GET/MKCOL + Basic Auth，覆盖 qiwo 同步协议所需的最小集。
 */
class WebDavClient(
    baseUrl: String,
    private val username: String?,
    private val password: String?
) {
    private val base: String = baseUrl.trimEnd('/')

    /** 确保远端根目录存在（递归创建 base 中 host 之后的路径不在此处理，由服务端保证）。 */
    suspend fun ensureRootAsync(): Boolean = withContext(Dispatchers.IO) {
        try {
            val code = mkcol("")
            code in 200..299 || code == 405 // 405 = 已存在
        } catch (e: Exception) {
            Timber.w(e, "webdav ensureRoot failed")
            false
        }
    }

    suspend fun putFileAsync(remotePath: String, localFile: File): Boolean =
        withContext(Dispatchers.IO) {
            try {
                ensureParentDirs(remotePath)
                val conn = openConnection(url(remotePath), "PUT")
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                FileInputStream(localFile).use { input ->
                    conn.outputStream.use { output -> input.copyTo(output) }
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } catch (e: Exception) {
                Timber.w(e, "webdav put $remotePath failed")
                false
            }
        }

    suspend fun getFileAsync(remotePath: String, localFile: File): Boolean =
        withContext(Dispatchers.IO) {
            try {
                localFile.parentFile?.mkdirs()
                val conn = openConnection(url(remotePath), "GET")
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    return@withContext false
                }
                conn.inputStream.use { input ->
                    FileOutputStream(localFile).use { output -> input.copyTo(output) }
                }
                conn.disconnect()
                true
            } catch (e: Exception) {
                Timber.w(e, "webdav get $remotePath failed")
                false
            }
        }

    suspend fun getBytesAsync(remotePath: String): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val conn = openConnection(url(remotePath), "GET")
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return@withContext null
            }
            val result = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            result
        } catch (e: Exception) {
            Timber.w(e, "webdav getBytes $remotePath failed")
            null
        }
    }

    suspend fun putBytesAsync(remotePath: String, bytes: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            try {
                ensureParentDirs(remotePath)
                val conn = openConnection(url(remotePath), "PUT")
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } catch (e: Exception) {
                Timber.w(e, "webdav putBytes $remotePath failed")
                false
            }
        }

    /** 网络与认证连通性探测：对根路径发一次 PROPFIND。 */
    suspend fun probeAsync(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val conn = openConnection(url(""), "PROPFIND")
            conn.setRequestProperty("Depth", "0")
            val code = conn.responseCode
            conn.disconnect()
            when {
                code in 200..299 || code == 207 -> true to "OK ($code)"
                code == 401 || code == 403 -> false to "认证失败 ($code)"
                code == 404 -> true to "目录不存在，将在首次同步时创建 ($code)"
                else -> false to "HTTP $code"
            }
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        }
    }

    // ---- 内部 ----

    /** 逐级创建 remotePath 的父目录（MKCOL 要求父目录已存在）。 */
    private fun ensureParentDirs(remotePath: String) {
        val parts = remotePath.trim('/').split('/').dropLast(1)
        var path = ""
        for (part in parts) {
            path += "/$part"
            try {
                mkcol(path)
            } catch (_: Exception) {
            }
        }
    }

    private fun mkcol(path: String): Int {
        val conn = openConnection(url(path), "MKCOL")
        val code = conn.responseCode
        conn.disconnect()
        return code
    }

    private fun url(path: String) = URL("$base${encodePath(path)}")

    private fun openConnection(url: URL, method: String): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            if (method == "PROPFIND" || method == "MKCOL") {
                // HttpURLConnection 不认识 WebDAV 方法，通过反射兜底
                try {
                    requestMethod = method
                } catch (_: Exception) {
                    trySetMethodViaReflection(this, method)
                }
            } else {
                requestMethod = method
            }
            connectTimeout = 30_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "QiwoSync-Android/1.0")
            if (!username.isNullOrEmpty()) {
                val auth = Base64.encodeToString(
                    "$username:${password.orEmpty()}".toByteArray(StandardCharsets.UTF_8),
                    Base64.NO_WRAP
                )
                setRequestProperty("Authorization", "Basic $auth")
            }
        }

    private fun trySetMethodViaReflection(conn: HttpURLConnection, method: String) {
        try {
            val target = conn.javaClass.getDeclaredField("delegate").let { f ->
                f.isAccessible = true; f.get(conn) as? HttpURLConnection
            } ?: conn
            val methodField = HttpURLConnection::class.java.getDeclaredField("method")
            methodField.isAccessible = true
            methodField.set(target, method)
        } catch (e: Exception) {
            Timber.w(e, "cannot set http method $method")
        }
    }

    /** 每段做 URL 编码，保留路径分隔。 */
    private fun encodePath(path: String): String {
        if (path.isEmpty()) return "/"
        return "/" + path.trim('/').split('/').joinToString("/") { part ->
            URLEncoder.encode(part, "UTF-8").replace("+", "%20")
        }
    }
}
