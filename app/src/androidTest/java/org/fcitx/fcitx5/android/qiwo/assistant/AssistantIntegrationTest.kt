/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant
import androidx.test.rule.ActivityTestRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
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

class AssistantIntegrationTest {
    @get:Rule val activity=ActivityTestRule(AssistantSmokeActivity::class.java)
    private fun evaluate(script: String): String {
        val latch=CountDownLatch(1);var value=""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            activity.activity.webView().evaluateJavascript(script) { value=it;latch.countDown() }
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
        val deadline=System.currentTimeMillis()+30_000
        while(evaluate("!!document.getElementById('save') && !document.getElementById('save').disabled")!="true") {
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
}
