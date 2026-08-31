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
}
