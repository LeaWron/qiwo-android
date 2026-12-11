/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.data

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

class GrammarModelManagerTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = ByteArray(150000) { (it % 251).toByte() }
    private fun model(url: String = "http://127.0.0.1/model") = GrammarModelManager.Model(
        url, bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    )
    private fun root() = temp.newFolder()
    private fun keepPersonal(root: File) {
        root.resolve("person.userdb").mkdirs()
        root.resolve("person.userdb/data").writeText("learning")
        root.resolve("sync/device").mkdirs()
        root.resolve("sync/device/snapshot.txt").writeText("sync")
        root.resolve("custom_phrase.txt").writeText("phrases")
        root.resolve("build").mkdirs()
        root.resolve("build/old.schema.yaml").writeText("old cache")
    }
    private fun personalIsIntact(root: File) {
        assertEquals("learning", root.resolve("person.userdb/data").readText())
        assertEquals("sync", root.resolve("sync/device/snapshot.txt").readText())
        assertEquals("phrases", root.resolve("custom_phrase.txt").readText())
    }

    @Test fun manifestMetadataIsPinnedExactly() {
        assertEquals(383928364L, GrammarModelManager.WANXIANG.size)
        assertEquals("9dee9f9135e46dd953cfd4d233d566d839f2447738503d6047211b2313ef8bf6", GrammarModelManager.WANXIANG.sha256)
        assertEquals("https://github.com/amzxyz/rime-wanxiang-data/releases/download/LTS/wanxiang-lts-zh-hans.gram", GrammarModelManager.WANXIANG.url)
        assertTrue(GrammarModelManager.GRAMMAR_CONFIG.contains("collocation_penalty: -14"))
    }

    @Test fun httpDownloadStreamsVerifiesInstallsAndRedeploys() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model") { exchange ->
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val root = root(); keepPersonal(root)
            val events = mutableListOf<String>()
            val manager = GrammarModelManager(model("http://127.0.0.1:${server.address.port}/model")) { change ->
                events.add("pause"); change(); events.add("redeploy")
            }
            val progress = mutableListOf<GrammarModelManager.Progress>()
            manager.downloadAndInstall(root, onProgress = { progress.add(it) })
            assertArrayEquals(bytes, root.resolve(GrammarModelManager.FILE_NAME).readBytes())
            assertEquals(GrammarModelManager.GRAMMAR_CONFIG, root.resolve("qiwo_grammar.yaml").readText())
            assertEquals(GrammarModelManager.State.Enabled, manager.status(root).state)
            assertEquals(listOf("pause", "redeploy"), events)
            assertEquals(0, progress.first().percent)
            assertEquals(100, progress.last().percent)
            assertEquals(bytes.size.toLong(), progress.last().bytes)
            assertTrue(progress.zipWithNext().all { (a,b) -> a.bytes <= b.bytes })
            assertFalse(root.resolve("build").exists()); personalIsIntact(root)
            assertFalse(root.resolve(".${GrammarModelManager.FILE_NAME}.part").exists())
        } finally { server.stop(0) }
    }

    @Test fun corruptHttpBodyIsRejectedWithoutTouchingExistingModel() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val corrupt = bytes.clone().apply { this[0] = 99 }
        server.createContext("/model") { ex -> ex.sendResponseHeaders(200, corrupt.size.toLong());ex.responseBody.use { it.write(corrupt) } }
        server.start()
        try {
            val root = root(); keepPersonal(root)
            root.resolve(GrammarModelManager.FILE_NAME).writeText("existing")
            root.resolve("qiwo_grammar.yaml").writeText("existing grammar")
            val manager = GrammarModelManager(model("http://127.0.0.1:${server.address.port}/model"))
            assertThrows(IOException::class.java) { manager.downloadAndInstall(root) }
            assertEquals("existing", root.resolve(GrammarModelManager.FILE_NAME).readText())
            assertEquals("existing grammar", root.resolve("qiwo_grammar.yaml").readText())
            assertTrue(root.resolve("build/old.schema.yaml").exists())
            assertFalse(root.resolve(".${GrammarModelManager.FILE_NAME}.part").exists())
        } finally { server.stop(0) }
    }

    @Test fun localImportAndUninstallFallBackWithoutDeletingUserData() {
        val root = root(); keepPersonal(root)
        var redeploys = 0
        val manager = GrammarModelManager(model()) { it(); redeploys++ }
        assertEquals(GrammarModelManager.State.NotInstalled, manager.status(root).state)
        manager.importLocalFile(root, ByteArrayInputStream(bytes))
        assertEquals(GrammarModelManager.State.Enabled, manager.status(root).state)
        root.resolve("build").mkdirs();root.resolve("build/cached").writeText("cache")
        manager.uninstall(root)
        assertEquals(2, redeploys)
        assertEquals(GrammarModelManager.State.NotInstalled, manager.status(root).state)
        assertFalse(root.resolve("qiwo_grammar.yaml").exists())
        assertFalse(root.resolve("build").exists());personalIsIntact(root)
    }

    @Test fun cancelAndTruncationRemovePartAndDoNotDeploy() {
        val root = root()
        var cancel = false
        var changes = 0
        val manager = GrammarModelManager(model()) { changes++;it() }
        assertThrows(CancellationException::class.java) {
            manager.importLocalFile(root, ByteArrayInputStream(bytes), onProgress = { if (it.bytes > 0) cancel = true }, isCancelled = { cancel })
        }
        assertFalse(root.resolve(".${GrammarModelManager.FILE_NAME}.part").exists())
        assertThrows(IOException::class.java) { manager.importLocalFile(root, ByteArrayInputStream(bytes.take(12).toByteArray())) }
        assertFalse(root.resolve(".${GrammarModelManager.FILE_NAME}.part").exists())
        assertEquals(0, changes)
    }

    @Test fun optionalVerificationStillRejectsEmptyAndReportsUnexpectedSize() {
        val root = root(); val manager = GrammarModelManager(model())
        assertThrows(IOException::class.java) { manager.importLocalFile(root, ByteArrayInputStream(byteArrayOf()), false) }
        manager.importLocalFile(root, ByteArrayInputStream(byteArrayOf(1,2,3)), false)
        assertEquals(GrammarModelManager.State.SizeMismatch, manager.status(root).state)
        root.resolve(GrammarModelManager.FILE_NAME).writeBytes(bytes)
        root.resolve("qiwo_grammar.yaml").delete()
        assertEquals(GrammarModelManager.State.InstalledInactive, manager.status(root).state)
    }

    @Test fun mirrorIsOptInAndConcatenatesTheOriginalUrl() {
        val manager = GrammarModelManager()
        assertEquals(GrammarModelManager.WANXIANG.url, manager.downloadUrl())
        assertEquals("https://mirror.example/" + GrammarModelManager.WANXIANG.url, manager.downloadUrl(" https://mirror.example/ "))
        assertEquals("https://mirror.example/" + GrammarModelManager.WANXIANG.url, manager.downloadUrl(" https://mirror.example "))
        assertThrows(IllegalArgumentException::class.java) { GrammarModelManager(model("file:/tmp/model")).downloadUrl() }
    }

    @Test fun failedConfigReplacementRestoresThePreviousModel() {
        val root = root(); keepPersonal(root)
        root.resolve(GrammarModelManager.FILE_NAME).writeText("old model")
        root.resolve("qiwo_grammar.yaml").mkdirs()
        var deployed = false
        val manager = GrammarModelManager(model()) { change -> change();deployed = true }
        assertThrows(IllegalArgumentException::class.java) { manager.importLocalFile(root, ByteArrayInputStream(bytes)) }
        assertEquals("old model", root.resolve(GrammarModelManager.FILE_NAME).readText())
        assertTrue(root.resolve("qiwo_grammar.yaml").isDirectory)
        assertTrue(root.resolve("build/old.schema.yaml").isFile)
        assertFalse(deployed)
        assertFalse(root.resolve(".${GrammarModelManager.FILE_NAME}.part").exists())
    }

    @Test fun httpMirrorAndCancellationUseTheSameVerifiedStream() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val path = AtomicReference("")
        server.createContext("/") { ex ->
            path.set(ex.requestURI.path)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            try { ex.responseBody.use { it.write(bytes) } } catch (_: IOException) { }
        }
        server.start()
        try {
            val root = root();val manager = GrammarModelManager(model(GrammarModelManager.WANXIANG.url))
            val prefix = "http://127.0.0.1:${server.address.port}/"
            manager.downloadAndInstall(root, prefix)
            assertEquals("/" + GrammarModelManager.WANXIANG.url, path.get())
            var cancel = false
            assertThrows(CancellationException::class.java) {
                manager.downloadAndInstall(root, prefix, { if (it.bytes > 0) cancel = true }, { cancel })
            }
            assertFalse(root.resolve(".${GrammarModelManager.FILE_NAME}.part").exists())
            assertArrayEquals(bytes, root.resolve(GrammarModelManager.FILE_NAME).readBytes())
        } finally { server.stop(0) }
    }

    @Test fun concurrentManagerCannotClobberAnotherPartFile() {
        val root = root(); val second = GrammarModelManager(model())
        val manager = GrammarModelManager(model())
        var checked = false
        manager.importLocalFile(root, ByteArrayInputStream(bytes), onProgress = {
            if (!checked) {
                checked = true
                assertThrows(IllegalStateException::class.java) { second.uninstall(root) }
            }
        })
        assertArrayEquals(bytes, root.resolve(GrammarModelManager.FILE_NAME).readBytes())
    }
}
