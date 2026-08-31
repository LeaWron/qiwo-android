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
import java.io.IOException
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

    /**
     * 下载到本地文件。
     *
     * 先写同级的 `.<name>.qiwo-part` 暂存文件，落盘后再 rename 到位——连接中断
     * 时不会在 Rime 目录里留下半截的 default.custom.yaml 或词典快照。
     * 与 qiwo-sync-core 的 WebDavClient::download_file 一致。
     */
    suspend fun getFileAsync(remotePath: String, localFile: File): Boolean =
        withContext(Dispatchers.IO) {
            val staging = File(localFile.parentFile, ".${localFile.name}${SyncConstants.STAGING_SUFFIX}")
            try {
                localFile.parentFile?.mkdirs()
                val conn = openConnection(url(remotePath), "GET")
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    return@withContext false
                }
                // 只在响应体未被透明解压时才有可比性：Android 的实现在自己解 gzip
                // 时会同时抹掉 Content-Encoding 与 Content-Length（于是 declared
                // 为 -1），但若将来有人在 openConnection 里手写 Accept-Encoding，
                // declared 会是压缩后的长度，跟落盘字节数对不上。多这一个条件，
                // 免得那天全部下载都被判成截断。
                val declared = if (conn.getHeaderField("Content-Encoding") == null) {
                    conn.contentLengthLong
                } else {
                    -1L
                }
                val written = conn.inputStream.use { input ->
                    FileOutputStream(staging).use { output ->
                        val n = input.copyTo(output)
                        output.fd.sync()
                        n
                    }
                }
                conn.disconnect()
                // HttpURLConnection 在服务端提前断开时**不保证**抛异常——同一份
                // Temurin 17 在 Linux 上静默返回 EOF、在 Windows 上抛，
                // 所以不能靠 catch 兜住截断的响应。不显式比对就会把半截文件
                // rename 到位，盖掉本来完好的 default.custom.yaml 或词典快照。
                // qiwo-sync-core 那边是 hyper 对定长 body 强制校验（提前关闭时
                // resp.chunk() 直接返回 IncompleteMessage），这里手工补齐同样的保证。
                if (declared >= 0 && written != declared) {
                    staging.delete()
                    Timber.w("webdav get $remotePath truncated: $written/$declared bytes")
                    return@withContext false
                }
                if (!staging.renameTo(localFile)) {
                    // Android 上目标已存在时 renameTo 可能失败，先删再重试。
                    localFile.delete()
                    if (!staging.renameTo(localFile)) {
                        staging.delete()
                        return@withContext false
                    }
                }
                true
            } catch (e: Exception) {
                Timber.w(e, "webdav get $remotePath failed")
                staging.delete()
                false
            }
        }

    /**
     * 取远端字节。**只有 404 返回 null**，其余失败一律抛异常。
     *
     * 此前任何异常和任何非 2xx 都返回 null，调用方（清单读取）把它当成
     * 「远端还没同步过」——服务器一次 401/500 或移动网络抖一下，就会让所有
     * 本地文件被判为「仅本地存在」，全量重传并发布一份只含本机文件的清单，
     * 别的设备传上去而本机没拉过的文件从此在清单里消失。
     */
    suspend fun getBytesAsync(remotePath: String): ByteArray? = withContext(Dispatchers.IO) {
        val conn = openConnection(url(remotePath), "GET")
        try {
            val code = conn.responseCode
            if (code == 404) return@withContext null
            if (code !in 200..299) {
                throw IOException("GET $remotePath failed: HTTP $code")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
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
