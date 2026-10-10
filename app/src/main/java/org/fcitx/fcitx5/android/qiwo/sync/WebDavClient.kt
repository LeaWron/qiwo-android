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
                // 不设 streaming mode 时 HttpURLConnection 会把整个请求体缓冲在
                // 内存里，只为算出 Content-Length。同步集合里的 sync/*.userdb.txt
                // 快照对重度用户能到几十 MB——在手机上整份进内存。
                // qiwo-sync-core 那边已经改成 Body::wrap_stream 流式上传，这里补齐。
                //
                // 代价是 PUT 遇到重定向会抛 HttpRetryException 而不是透明重试。
                // HttpURLConnection 本来就不为 PUT 自动跟随重定向（那会改变方法），
                // 所以没有实际损失，只是失败得更明确。
                conn.setFixedLengthStreamingMode(localFile.length())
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
                val declared = declaredLength(conn)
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
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                staging.delete()
                throw cancel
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
            val declared = declaredLength(conn)
            val bytes = conn.inputStream.use { it.readBytes() }
            // 与 getFileAsync 同一个理由：HttpURLConnection 遇到服务端提前断开
            // 并不保证抛异常。今天唯一的调用方是清单读取，半截 JSON 会解析失败、
            // 不至于被当成有效清单——但那是调用方碰巧安全，不是这一层给的保证。
            // Rust 端由 hyper 在传输层强制校验定长 body，这里补齐同一层的保证，
            // 以后加别的调用方才不会踩空。
            if (declared >= 0 && bytes.size.toLong() != declared) {
                throw IOException("GET $remotePath truncated: ${bytes.size}/$declared bytes")
            }
            bytes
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
                // 清单很小，这里不是为省内存，而是让两条 PUT 路径的行为一致：
                // 定长上传、不依赖内部缓冲，服务端拿到的 Content-Length 也确定。
                conn.setFixedLengthStreamingMode(bytes.size.toLong())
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

    /**
     * 响应声明的 body 长度；无法与落盘字节数比对时返回 -1。
     *
     * 只在响应体未被透明解压时才有可比性：Android 的实现自己解 gzip 时会同时
     * 抹掉 Content-Encoding 与 Content-Length，那种情况下本来就是 -1。但若将来
     * 有人在 openConnection 里手写 Accept-Encoding，Content-Length 会是压缩后的
     * 长度，跟解压后的字节数对不上——多判一次 Content-Encoding，免得那天所有
     * 传输都被判成截断。
     */
    private fun declaredLength(conn: HttpURLConnection): Long =
        if (conn.getHeaderField("Content-Encoding") == null) conn.contentLengthLong else -1L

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
