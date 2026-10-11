/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.update
import org.junit.Test
import org.junit.Assert.*
import org.json.JSONArray
import org.json.JSONObject
class AssistantPluginUpdateTest {
    private fun release(version: String, abi: String, digest: String = "sha256:"+"a".repeat(64)) = JSONObject()
        .put("tag_name","companion-android-v$version").put("prerelease",version.contains('-'))
        .put("assets",JSONArray().put(JSONObject().put("name","qiwo-assistant-$version-$abi-release.apk")
            .put("browser_download_url","https://github.com/LeaWron/qiwo-releases/releases/download/companion-android-v$version/assistant.apk")
            .put("size",123).put("digest",digest)))
    @Test fun pluginUsesOwnChannelAndNeverSelectsInputMethodApk() {
        val body=JSONArray().put(release("0.1.18","x86_64")).put(JSONObject().put("tag_name","android-v9.0.0")).toString()
        val result=UpdateChecker.selectRelease(body,"0.1.17",false,arrayOf("x86_64"),"companion-android-v")
        assertTrue(result is UpdateChecker.Result.NewVersion)
        assertEquals("0.1.18",(result as UpdateChecker.Result.NewVersion).version)
    }
    @Test fun wrongAbiOrMissingHashNeverOffersPluginInstallation() {
        for (asset in listOf(release("0.1.18","arm64-v8a"),release("0.1.18","x86_64",""))) {
            assertTrue(UpdateChecker.selectRelease(JSONArray().put(asset).toString(),"0.1.17",false,arrayOf("x86_64"),"companion-android-v") is UpdateChecker.Result.UpToDate)
        }
    }
    @Test fun pluginPreviewAndFinalHaveSemverOrdering() {
        val body=JSONArray().put(release("0.1.18-rc2","x86_64")).put(release("0.1.17","x86_64")).toString()
        assertTrue(UpdateChecker.selectRelease(body,"0.1.18-rc1",false,arrayOf("x86_64"),"companion-android-v") is UpdateChecker.Result.UpToDate)
        assertEquals("0.1.18-rc2",(UpdateChecker.selectRelease(body,"0.1.18-rc1",true,arrayOf("x86_64"),"companion-android-v") as UpdateChecker.Result.NewVersion).version)
    }
}
