/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files

/**
 * 覆盖 WebDavClient 的两处加固，两者都对应 qiwo-sync-core 已有的行为：
 * 下载原子落盘，以及「404 才是没有，其余失败要抛」。
 *
 * 不配置用户名，避免触到 android.util.Base64（JVM 单测里未 mock 会抛）。
 */
class WebDavClientTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}/dav"
        tempDir = Files.createTempDirectory("qiwo-webdav-test").toFile()
    }

    @After
    fun tearDown() {
        server.stop(0)
        tempDir.deleteRecursively()
    }

    private fun client() = WebDavClient(baseUrl, null, null)

    @Test
    fun downloadReplacesTheTargetAndLeavesNoStagingFile() {
        val body = "patch:\n  a: 1\n".toByteArray()
        server.createContext("/dav/default.custom.yaml") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        val target = File(tempDir, "default.custom.yaml")
        target.writeText("stale\n")

        val ok = runBlocking { client().getFileAsync("default.custom.yaml", target) }

        Assert.assertTrue("download should succeed", ok)
        Assert.assertEquals("patch:\n  a: 1\n", target.readText())
        Assert.assertEquals(
            "暂存文件必须被清理",
            emptyList<String>(),
            tempDir.list()!!.filter { it.endsWith(SyncConstants.STAGING_SUFFIX) }
        )
    }

    /** 关键性质：中断的下载绝不能让 Rime 目录里出现半截文件。 */
    @Test
    fun interruptedDownloadLeavesTheExistingFileIntact() {
        server.createContext("/dav/default.custom.yaml") { exchange ->
            // 声明 4096 字节却只写 8 个就关闭，客户端读取时会抛
            exchange.sendResponseHeaders(200, 4096)
            exchange.responseBody.write("truncate".toByteArray())
            exchange.close()
        }

        val target = File(tempDir, "default.custom.yaml")
        target.writeText("original\n")

        val ok = runBlocking { client().getFileAsync("default.custom.yaml", target) }

        Assert.assertFalse("truncated download should report failure", ok)
        Assert.assertEquals(
            "原文件必须原封不动",
            "original\n",
            target.readText()
        )
        Assert.assertEquals(
            "暂存文件必须被清理",
            emptyList<String>(),
            tempDir.list()!!.filter { it.endsWith(SyncConstants.STAGING_SUFFIX) }
        )
    }

    @Test
    fun missingRemoteFileReadsAsNull() {
        // 未注册的路径 -> HttpServer 返回 404
        val bytes = runBlocking { client().getBytesAsync("nope.json") }
        Assert.assertNull(bytes)
    }

    /**
     * 服务端错误绝不能读作「远端是空的」——那会让 sync 把所有本地文件判为
     * 仅本地存在，全量重传并发布一份丢掉其他设备条目的清单。
     */
    @Test
    fun serverErrorThrowsInsteadOfLookingLikeAnEmptyRemote() {
        server.createContext("/dav/.qiwo-sync-manifest.json") { exchange ->
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }

        try {
            runBlocking { client().getBytesAsync(SyncConstants.REMOTE_MANIFEST) }
            Assert.fail("HTTP 500 应当抛异常，而不是返回 null")
        } catch (e: IOException) {
            Assert.assertTrue(
                "错误信息应包含状态码: ${e.message}",
                e.message.orEmpty().contains("500")
            )
        }
    }

    /**
     * getFileAsync 有的保证，getBytesAsync 也必须有。
     *
     * HttpURLConnection 遇到服务端提前断开并不保证抛异常（同一份 Temurin 17，
     * Linux 上静默返回 EOF、Windows 上抛），所以截断只能靠比对 Content-Length
     * 发现。今天唯一的调用方是清单读取，半截 JSON 会解析失败、不至于被当成有效
     * 清单——但那是调用方碰巧安全，不是这一层给的保证。
     */
    @Test
    fun truncatedBytesReadThrows() {
        server.createContext("/dav/.qiwo-sync-manifest.json") { exchange ->
            // 声明 4096 字节却只写 8 个就关闭
            exchange.sendResponseHeaders(200, 4096)
            exchange.responseBody.write("truncate".toByteArray())
            exchange.close()
        }

        try {
            val bytes = runBlocking { client().getBytesAsync(SyncConstants.REMOTE_MANIFEST) }
            Assert.fail("截断的响应应当抛异常，而不是返回 ${bytes?.size} 字节")
        } catch (e: IOException) {
            // 预期路径：catch 到 IOException 即通过。
            //
            // 不断言异常消息——抛的是谁的异常本身就是平台相关的：Linux 上 JDK
            // 静默返回 EOF、走到本类的长度比对（消息含 truncated），Windows 上
            // JDK 在 readBytes() 里就先抛了（Premature EOF 之类）。要保证的是
            // 「绝不返回半截字节」，不是某一句措辞。第一版断言钉了 truncated，
            // 结果在 Windows 上红、Linux 上绿。
            Assert.assertTrue("异常类型应为 IOException", e is IOException)
        }
    }

    /**
     * 上传走定长流式（setFixedLengthStreamingMode），不再让 HttpURLConnection
     * 把整个请求体缓冲进内存——sync 目录下的 userdb.txt 快照对重度用户能到几十 MB。
     *
     * 流式上传的代价是长度必须提前算准：declared 与实际写出的字节数一旦不一致，
     * 服务端要么收到半截文件、要么连接挂住。这里用一份比任何内部缓冲区都大的
     * 文件做往返，确认声明的 Content-Length、服务端实收字节数与文件内容三者一致。
     */
    @Test
    fun uploadStreamsExactlyTheDeclaredLength() {
        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        val source = File(tempDir, "custom_phrase.txt")
        source.writeBytes(payload)

        var declaredLength: String? = null
        var received: ByteArray? = null
        server.createContext("/dav/custom_phrase.txt") { exchange ->
            declaredLength = exchange.requestHeaders.getFirst("Content-Length")
            received = exchange.requestBody.readBytes()
            exchange.sendResponseHeaders(201, -1)
            exchange.close()
        }

        val ok = runBlocking { client().putFileAsync("custom_phrase.txt", source) }

        Assert.assertTrue("upload should succeed", ok)
        Assert.assertEquals(
            "Content-Length 必须是文件的真实长度",
            payload.size.toString(),
            declaredLength
        )
        Assert.assertArrayEquals("服务端收到的字节必须与文件一致", payload, received)
    }

    /**
     * 「不把整个文件读进内存」从服务端观察不到——缓冲上传同样会发出正确的
     * Content-Length，上面那条往返测试因此测不出这个性质。而它正是这次改动的
     * 全部意义：不设 streaming mode 时 HttpURLConnection 为了算 Content-Length
     * 会把请求体整份缓冲。
     *
     * 所以这里直接断言源码。qiwo-win / qiwo-mac / qiwo-ibus 对同类无法运行时观察
     * 的性质用的也是这个办法。
     */
    @Test
    fun uploadsDeclareLengthUpFrontInsteadOfBuffering() {
        val source = File("src/main/java/org/fcitx/fcitx5/android/qiwo/sync/WebDavClient.kt")
        Assert.assertTrue(
            "找不到 WebDavClient.kt（工作目录是 ${File(".").absolutePath}）",
            source.isFile
        )
        val text = source.readText()
        Assert.assertEquals(
            "两条 PUT 路径都必须先声明长度再写，否则请求体会被整份缓冲进内存",
            2,
            Regex("setFixedLengthStreamingMode").findAll(text).count()
        )
    }
}
