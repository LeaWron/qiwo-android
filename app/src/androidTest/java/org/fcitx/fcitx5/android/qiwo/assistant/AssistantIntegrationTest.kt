/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant
import androidx.test.rule.ActivityTestRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.qiwo.sync.QiwoSync
import org.fcitx.fcitx5.android.qiwo.sync.SyncMode
import org.fcitx.fcitx5.android.qiwo.sync.SyncRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread

class AssistantIntegrationTest {
    @get:Rule val activity=object: ActivityTestRule<AssistantSmokeActivity>(AssistantSmokeActivity::class.java) {
        override fun getActivityIntent(): android.content.Intent = android.content.Intent(InstrumentationRegistry.getInstrumentation().targetContext, AssistantSmokeActivity::class.java).apply {
            putExtra("nativeOnly",InstrumentationRegistry.getArguments().getString("nativeOnly")=="true")
        }
    }
    private fun evaluate(script: String): String {
        val latch=CountDownLatch(1);var value=""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            requireNotNull(activity.activity.webView()).evaluateJavascript(script) { value=it;latch.countDown() }
        }
        assertTrue("WebView callback timed out", latch.await(5,TimeUnit.SECONDS))
        return value
    }
    @Test fun packagedNativeCoreHasExactSourceIdentity()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val expected=JSONObject(context.assets.open("assistant/source.json").bufferedReader().use { it.readText() })
        val actual=SharedCore.invoke("core_info") as JSONObject
        assertEquals(expected.getString("version"),actual.getString("version"))
        assertEquals(expected.getString("sourceCommit"),actual.getString("sourceCommit"))
        assertEquals(1,actual.getInt("api"))
    }
    @Test fun sharedUiConnectsToAndroidWithoutTauri() {
        runBlocking {
            withTimeout(30_000) {
                withContext(Dispatchers.Main) {
                    while (activity.activity.webView() == null) delay(100)
                }
            }
        }
        val deadline=System.currentTimeMillis()+30_000
        while(evaluate("document.getElementById('androidSettingsRow')?.hidden === false && !document.getElementById('save').disabled")!="true") {
            assertTrue("Shared assistant did not initialize: "+evaluate("document.body.innerText"),System.currentTimeMillis()<deadline)
            Thread.sleep(200)
        }
        assertEquals("\"齐我助手\"",evaluate("document.querySelector('h1').textContent"))
        assertEquals("false",evaluate("document.getElementById('androidSettingsRow').hidden"))
        assertEquals("false",evaluate("document.getElementById('inspectContent').disabled"))
        assertEquals("true",evaluate("typeof window.__TAURI__ === 'undefined'"))
    }
    @Test fun nativeFileSyncUsesAppExternalStorageAndLeavesRecoverableFailure()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.getExternalFilesDir(null),"assistant-fixture-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            File(root,"default.custom.yaml").writeText("patch: {}\n")
            val failure=runCatching { SharedCore.sync(SyncRequest("fixture-phone",root,"http://127.0.0.1:1",null,null,SyncMode.Push)) }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse("External storage task lock failed",failure!!.message.orEmpty().contains("另一项同步"))
            val result=JSONObject(File(root,".qiwo-sync/file-sync-result.json").readText())
            assertEquals("failed",result.getString("outcome"))
            assertTrue(File(root,"default.custom.yaml").isFile)
        } finally { root.deleteRecursively() }
    }

    @Test fun cleanupThroughAndroidHostDeletesForeignCacheAfterBackup()=runBlocking {
        // A missing remote DAV directory leaves only this isolated foreign cache
        // to clean. Exercise the actual JNI adapter and native maintenance lease.
        val server=ServerSocket(0)
        val worker=thread(name="assistant-cleanup-dav") {
            try {
                while(!server.isClosed) server.accept().use { socket ->
                    socket.soTimeout=5_000
                    val input=socket.getInputStream()
                    val header=StringBuilder()
                    while(!header.endsWith("\r\n\r\n")) {
                        val byte=input.read();if(byte<0) break
                        header.append(byte.toChar())
                    }
                    val length=header.lines().firstOrNull { it.startsWith("Content-Length:",ignoreCase=true) }
                        ?.substringAfter(':')?.trim()?.toInt() ?: 0
                    repeat(length) { input.read() }
                    socket.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            } catch(_: SocketException) { if(!server.isClosed) throw AssertionError("DAV fixture stopped unexpectedly") }
        }
        val original=QiwoSync.loadConfig()
        val fixture=original.copy(serverUrl="http://127.0.0.1:${server.localPort}",remotePath="",autoSync=false)
        val path="sync/cleanup-fixture-${UUID.randomUUID()}/words.userdb.txt"
        val file=File(QiwoSync.rimeUserDir,path)
        val bytes="test foreign snapshot\n".toByteArray()
        var id: String?=null
        try {
            file.parentFile!!.mkdirs();file.writeBytes(bytes)
            QiwoSync.saveConfig(fixture)
            withTimeout(90_000) {
                val preview=SharedCore.invoke("preview_sync_cleanup",JSONObject().put("selection",
                    JSONObject().put("kind","files").put("paths",org.json.JSONArray().put(path)))) as JSONObject
                id=preview.getString("id")
                val commands=AssistantCommands(activity.activity,activity.activity.lifecycleScope)
                val report=withContext(Dispatchers.IO) {
                    commands.invoke("execute_sync_cleanup",JSONObject().put("id",id).put("otherSyncPaused",true)) as JSONObject
                }
                assertTrue(report.toString(),report.getBoolean("complete"))
                assertFalse("Foreign cache was not removed",file.exists())
                assertArrayEquals(bytes,File(report.getString("backupPath"),"local/$path").readBytes())
                val inventory=SharedCore.invoke("inspect_sync_content") as JSONObject
                val files=inventory.getJSONArray("files")
                assertFalse((0 until files.length()).any { files.getJSONObject(it).getString("path")==path })
            }
        } finally {
            QiwoSync.saveConfig(original)
            file.parentFile!!.deleteRecursively()
            id?.let {
                File(QiwoSync.rimeUserDir,".qiwo-sync/cleanup-backups/$it").deleteRecursively()
                File(QiwoSync.rimeUserDir,".qiwo-sync/managed-requests/$it.json").delete()
            }
            server.close();worker.join(5_000)
        }
    }
}
