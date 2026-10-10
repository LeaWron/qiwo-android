/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * SyncEngine 的端到端测试，配一个内存 WebDAV 桩。
 *
 * 这里此前零覆盖——三方合并、冲突备份、清单读写全靠人工验证，正是
 * qiwo-sync-core 那两个同步 bug 得以长期存活的同一个缺口。
 * 不配用户名，以避开 JVM 单测里未 mock 的 android.util.Base64。
 */
class SyncEngineTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private lateinit var userDir: File

    private val store = ConcurrentHashMap<String, ByteArray>()
    private val inFlightPuts = AtomicInteger()
    private val peakPuts = AtomicInteger()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        // 线程池而非默认的单线程 executor：否则桩会把客户端的并发又串行化，
        // 等于并发路径根本没被测到。
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/dav", ::handle)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}/dav"
        userDir = Files.createTempDirectory("qiwo-sync-engine-test").toFile()
    }

    @After
    fun tearDown() {
        server.stop(0)
        userDir.deleteRecursively()
    }

    private fun handle(exchange: HttpExchange) {
        val key = exchange.requestURI.path.removePrefix("/dav").trimStart('/')
        val status: Int = when (exchange.requestMethod) {
            "PROPFIND", "MKCOL" -> 201
            "PUT" -> {
                peakPuts.accumulateAndGet(inFlightPuts.incrementAndGet(), ::maxOf)
                // 短暂停留让重叠可观测
                Thread.sleep(40)
                store[key] = exchange.requestBody.readBytes()
                inFlightPuts.decrementAndGet()
                201
            }

            "GET" -> if (store.containsKey(key)) 200 else 404
            else -> 405
        }

        val body = if (exchange.requestMethod == "GET") store[key] ?: ByteArray(0) else ByteArray(0)
        exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) exchange.responseBody.use { it.write(body) }
        exchange.close()
    }

    private fun write(relative: String, contents: String) {
        val f = File(userDir, relative)
        f.parentFile?.mkdirs()
        f.writeText(contents)
    }

    private fun run(mode: SyncMode): SyncSummary = runBlocking {
        SyncEngine().execute(
            SyncRequest(
                deviceId = "test-device",
                rimeUserDir = userDir,
                remoteUrl = baseUrl,
                username = null,
                password = null,
                mode = mode
            )
        )
    }

    @Test
    fun firstSyncUploadsOnlyThePersonalLayer() {
        write("default.custom.yaml", "patch:\n  a: 1\n")
        write("sync/test-device/dict.userdb.txt", "local dict\n")
        // 分发层不应上传
        write("rime_frost.dict.yaml", "big dictionary\n")

        val summary = run(SyncMode.Sync)

        Assert.assertEquals(summary.errors.toString(), 2, summary.uploaded)
        Assert.assertEquals(0, summary.downloaded)
        Assert.assertTrue(store.containsKey("default.custom.yaml"))
        Assert.assertFalse(
            "分发层的词典不该出现在远端",
            store.containsKey("rime_frost.dict.yaml")
        )
    }

    /**
     * 传输必须真的重叠。原来是每个文件一次往返地串行走，而 sync/ 下是每台
     * 设备一套词典快照，移动网络上光 RTT 就压过传输本身。
     */
    @Test
    fun transfersRunConcurrentlyWithinTheConfiguredBound() {
        repeat(8) { i -> write("sync/test-device/dict-$i.userdb.txt", "snapshot $i\n") }

        val summary = run(SyncMode.Sync)
        Assert.assertEquals(summary.errors.toString(), 8, summary.uploaded)

        val peak = peakPuts.get()
        Assert.assertTrue("传输被串行化了（在途 PUT 峰值 = $peak）", peak > 1)
        Assert.assertTrue("超出并发上限（在途 PUT 峰值 = $peak，上限 4）", peak <= 4)
    }

    @Test
    fun remoteOnlyFileIsDownloaded() {
        store["weasel.custom.yaml"] = "patch:\n  from: remote\n".toByteArray()
        store[SyncConstants.REMOTE_MANIFEST] = remoteManifest(
            "weasel.custom.yaml" to "patch:\n  from: remote\n"
        )

        val summary = run(SyncMode.Sync)

        Assert.assertEquals(summary.errors.toString(), 1, summary.downloaded)
        Assert.assertEquals(
            "patch:\n  from: remote\n",
            File(userDir, "weasel.custom.yaml").readText()
        )
    }

    @Test
    fun bothSidesChangedBacksUpLocalAndKeepsRemote() {
        write("default.custom.yaml", "base\n")
        run(SyncMode.Sync)

        write("default.custom.yaml", "local edit\n")
        store["default.custom.yaml"] = "remote edit\n".toByteArray()
        store[SyncConstants.REMOTE_MANIFEST] =
            remoteManifest("default.custom.yaml" to "remote edit\n")

        val summary = run(SyncMode.Sync)

        Assert.assertEquals(summary.errors.toString(), 1, summary.conflictsBackedUp)
        Assert.assertEquals(
            "远端胜出",
            "remote edit\n",
            File(userDir, "default.custom.yaml").readText()
        )

        val backups = File(userDir, SyncConstants.BACKUP_DIR).walkTopDown()
            .filter { it.isFile }.toList()
        Assert.assertEquals("恰好一份备份: $backups", 1, backups.size)
        Assert.assertEquals("被覆盖的本地版本才是备份内容", "local edit\n", backups[0].readText())
    }

    /** 清单损坏不能被当成空清单——那会让本地被远端全量覆盖。 */
    @Test
    fun aCorruptLocalManifestIsReportedInsteadOfSilentlyOverwriting() {
        write("default.custom.yaml", "local\n")
        write(SyncConstants.LOCAL_MANIFEST, "{ not json")

        try {
            run(SyncMode.Sync)
            Assert.fail("损坏的基线不能被忽略")
        } catch (e: CorruptManifestException) {
            Assert.assertTrue("错误信息应说明问题: ${e.message}", e.message.orEmpty().contains("损坏"))
        }
    }

    @Test
    fun pullRemovesCleanedForeignCacheAndKeepsOwnLearnedWords() {
        store[SyncConstants.REMOTE_MANIFEST] = remoteManifest()
        write("sync/old-device/dict.userdb.txt", "stale cache")
        write("sync/test-device/dict.userdb.txt", "own snapshot")
        write("dict.userdb/data", "learned words")
        val summary = run(SyncMode.Pull)
        Assert.assertFalse(summary.hasErrors)
        Assert.assertFalse(File(userDir, "sync/old-device").exists())
        Assert.assertEquals("learned words", File(userDir, "dict.userdb/data").readText())
        Assert.assertTrue(File(userDir, "sync/test-device/dict.userdb.txt").exists())
        Assert.assertTrue(File(userDir, ".qiwo-sync/cleanup-backups").walkTopDown().any { it.isFile && it.readText() == "stale cache" })
    }

    @Test
    fun emptyCacheSubdirectoriesAreRemovedButUnselectedContentIsKept() {
        store[SyncConstants.REMOTE_MANIFEST] = remoteManifest()
        write("sync/old-device/nested/dict.userdb.txt", "stale cache")
        write("sync/old-device/.keep", "unselected")
        val summary = run(SyncMode.Pull)
        Assert.assertFalse(summary.hasErrors)
        Assert.assertFalse(File(userDir, "sync/old-device/nested").exists())
        Assert.assertEquals("unselected", File(userDir, "sync/old-device/.keep").readText())
        Assert.assertTrue(File(userDir, "sync").isDirectory)
    }

    @Test
    fun foreignCachesNeverPublishButOwnDeviceMayReturnWithSameId() {
        store["sync/active/dict.userdb.txt"] = "remote authority".toByteArray()
        store[SyncConstants.REMOTE_MANIFEST] = remoteManifest("sync/active/dict.userdb.txt" to "remote authority")
        write("sync/active/dict.userdb.txt", "changed cache")
        write("sync/old-device/dict.userdb.txt", "stale cache")
        write("sync/test-device/dict.userdb.txt", "returning owner")
        val summary = run(SyncMode.Sync)
        Assert.assertFalse(summary.hasErrors)
        Assert.assertFalse(store.containsKey("sync/old-device/dict.userdb.txt"))
        Assert.assertEquals("remote authority", String(store.getValue("sync/active/dict.userdb.txt")))
        Assert.assertEquals("returning owner", String(store.getValue("sync/test-device/dict.userdb.txt")))
        Assert.assertFalse(File(userDir, ".qiwo-sync/managed-v2.json").exists())
    }

    @Test
    fun invalidRemoteManifestCannotAuthorizeCacheDeletion() {
        store[SyncConstants.REMOTE_MANIFEST] = "{}".toByteArray()
        write("sync/old-device/dict.userdb.txt", "preserve")
        Assert.assertThrows(CorruptManifestException::class.java) { run(SyncMode.Pull) }
        Assert.assertEquals("preserve", File(userDir, "sync/old-device/dict.userdb.txt").readText())
    }

    /** 构造一份哈希与内容真实匹配的远端清单。 */
    private fun remoteManifest(vararg files: Pair<String, String>): ByteArray {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val entries = files.joinToString(",") { (path, contents) ->
            val sha = digest.digest(contents.toByteArray())
                .joinToString("") { "%02x".format(it) }
            """"$path":{"relativePath":"$path","size":${contents.length},""" +
                """"sha256":"$sha","lastWriteUtc":"2026-08-31T00:00:00Z"}"""
        }
        return ("""{"version":1,"deviceId":"other-device","frontend":"Weasel",""" +
            """"updatedAtUtc":"2026-08-31T00:00:00Z","files":{$entries}}""")
            .toByteArray()
    }
}
