/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import android.os.Process
import java.io.FileInputStream
class AssistantPluginIntegrationTest {
    @Test fun installedSignedPluginLoadsItsOwnJniAndUi()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertNotEquals("Installed assistant plugin must be visible to the host", "0.0.0", AssistantPlugin.installedVersion(context))
        val component=AssistantPlugin.resolve(context)
        assertNotEquals("bundled",component.identity)
        assertNotNull(component.call)
        assertEquals(1,component.metadata.getInt("hostApi"))
        val actual=SharedCore.invoke("core_info") as JSONObject
        assertEquals(component.metadata.getString("version"),actual.getString("version"))
        assertEquals(component.metadata.getString("sourceCommit"),actual.getString("sourceCommit"))
        val html=component.assets.open("assistant/index.html").bufferedReader().use { it.readText() }
        assertTrue(html.contains("更新助手"))
        val host=context.packageManager.getPackageInfo(context.packageName,0)
        assertEquals(org.fcitx.fcitx5.android.BuildConfig.VERSION_NAME, host.versionName)
    }
    @Test fun replacingOnlyPluginLoadsNewCoreWithoutRestartingHost()=runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val fixture=InstrumentationRegistry.getArguments().getString("pluginUpgradeApk")
        val original=InstrumentationRegistry.getArguments().getString("pluginOriginalApk")
        assumeTrue(fixture!=null && original!=null)
        val context=instrumentation.targetContext
        val before=AssistantPlugin.resolve(context)
        val host=context.packageManager.getPackageInfo(context.packageName,0)
        val pid=Process.myPid()
        val config=org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.loadConfig()
        fun install(path: String) {
            require(path.matches(Regex("/data/local/tmp/[a-zA-Z0-9._-]+\\.apk")))
            val result=instrumentation.uiAutomation.executeShellCommand("pm install -r $path").use { fd ->
                FileInputStream(fd.fileDescriptor).bufferedReader().use { it.readText() }
            }
            assertTrue("Fixture installation failed: $result",result.contains("Success"))
        }
        try {
            install(fixture!!)
            val after=AssistantPlugin.resolve(context)
            assertNotEquals(before.identity,after.identity)
            assertNotEquals(before.metadata.getString("sourceCommit"),after.metadata.getString("sourceCommit"))
            val actual=SharedCore.invoke("core_info") as JSONObject
            assertEquals(after.metadata.getString("sourceCommit"),actual.getString("sourceCommit"))
            assertEquals(pid,Process.myPid())
            assertEquals(host.versionName,context.packageManager.getPackageInfo(context.packageName,0).versionName)
            assertEquals(host.versionCode,context.packageManager.getPackageInfo(context.packageName,0).versionCode)
            assertEquals(config,org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.loadConfig())
        } finally { install(original!!) }
        assertEquals(before.metadata.getString("sourceCommit"),(SharedCore.invoke("core_info") as JSONObject).getString("sourceCommit"))
    }
}
