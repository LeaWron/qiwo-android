/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.update

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class ReleaseVersionTest {
    private fun version(raw: String)=ReleaseVersion.parse(raw)!!
    @Test fun ordersCandidateNumbersAndFinalVersions() {
        val versions=listOf("0.2.8","0.2.9-alpha1","0.2.9-beta1","0.2.9-rc1","0.2.9-rc2","0.2.9-rc10","0.2.9","0.2.10-rc1")
        versions.zipWithNext().forEach { (a,b) -> assertTrue("$a < $b",version(a)<version(b)) }
        assertEquals(0,version("0.2.9-rc1").compareTo(version("0.2.9-rc.1")))
        assertEquals(0,version("0.2.9+build.2").compareTo(version("0.2.9")))
        assertNull(ReleaseVersion.parse("0.2.9-"))
    }
    private fun release(name: String, preview: Boolean=false, draft: Boolean=false)=JSONObject()
        .put("tag_name","android-v$name").put("prerelease",preview).put("draft",draft)
        .put("html_url","https://github.com/LeaWron/qiwo-releases/releases/tag/android-v$name")
        .put("assets",JSONArray().put(JSONObject().put("name","qiwo-$name-arm64-v8a-release.apk")
            .put("browser_download_url","https://github.com/LeaWron/qiwo-releases/releases/download/android-v$name/app.apk")
            .put("size",42).put("digest","sha256:"+"a".repeat(64))))
    private fun select(current: String, previews: Boolean, vararg releases: JSONObject)=
        UpdateChecker.selectRelease(JSONArray(releases.toList()).toString(),current,previews,arrayOf("arm64-v8a"))
    @Test fun previewChannelIsOptInAndCannotDowngrade() {
        val stable=release("0.2.8");val rc1=release("0.2.9-rc1",true);val rc10=release("0.2.9-rc10",true)
        assertTrue(select("0.2.8",false,rc1,stable) is UpdateChecker.Result.UpToDate)
        assertEquals("0.2.9-rc1",(select("0.2.8",true,stable,rc1) as UpdateChecker.Result.NewVersion).version)
        assertEquals("0.2.9-rc10",(select("0.2.9-rc1",true,rc1,rc10) as UpdateChecker.Result.NewVersion).version)
        assertEquals("0.2.9",(select("0.2.9-rc10",true,rc10,release("0.2.9")) as UpdateChecker.Result.NewVersion).version)
        assertTrue(select("0.2.9",true,rc10,stable) is UpdateChecker.Result.UpToDate)
        assertTrue(select("0.2.8",true,release("0.2.10",draft=true),stable) is UpdateChecker.Result.UpToDate)
        assertTrue(select("0.2.8",false,release("0.2.9-rc1"),stable) is UpdateChecker.Result.UpToDate)
    }
}
