/* SPDX-License-Identifier: LGPL-2.1-or-later */
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.testkit.runner.GradleRunner
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DataDescriptorPluginTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun fixture(): File = temp.newFolder().apply {
        resolve("settings.gradle.kts").writeText("rootProject.name = \"descriptor-test\"")
        resolve("build.gradle.kts").writeText("""
            plugins {
                base
                id("org.fcitx.fcitx5.android.data-descriptor")
            }
        """.trimIndent())
        resolve("src/main/assets/usr/one").mkdirs()
    }

    private fun generate(root: File, vararg options: String) {
        GradleRunner.create().withProjectDir(root).withPluginClasspath()
            .withArguments("generateDataDescriptor", "--stacktrace", *options).build()
    }

    private fun files(root: File) = Json.parseToJsonElement(
        root.resolve("src/main/assets/descriptor.json").readText()
    ).jsonObject.getValue("files").jsonObject

    @Test fun nonIncrementalRunDropsDeletedFilesAndDirectories() {
        val root = fixture()
        val assets = root.resolve("src/main/assets")
        assets.resolve("usr/one/old.txt").writeText("old")
        generate(root)
        assertTrue("usr/one/old.txt" in files(root))
        assets.resolve("usr/one").deleteRecursively()
        assets.resolve("usr/two").mkdirs()
        assets.resolve("usr/two/new.txt").writeText("new")
        // Reproduce the original failure: no REMOVED events on a full rerun.
        generate(root, "--rerun-tasks")
        val result = files(root)
        assertFalse("usr/one/old.txt" in result)
        assertFalse("usr/one" in result)
        assertTrue("usr/two/new.txt" in result)
        assertFalse("descriptor.json" in result)
    }

    @Test fun staleDescriptorAndSameNamePathsAreReconciledWithCurrentAssets() {
        val root = fixture()
        val assets = root.resolve("src/main/assets")
        assets.resolve("usr/one/same.txt").writeText("one")
        assets.resolve("usr/two").mkdirs()
        assets.resolve("usr/two/same.txt").writeText("two")
        assets.resolve("descriptor.json").writeText("""{"sha256":"stale","files":{"ghost.txt":"abc"}}""")
        generate(root)
        val before = files(root).getValue("usr/two/same.txt")
        assertFalse("ghost.txt" in files(root))
        assets.resolve("usr/one/same.txt").delete()
        assets.resolve("usr/two/same.txt").writeText("changed")
        generate(root)
        assertFalse("usr/one/same.txt" in files(root))
        assertNotEquals(before, files(root).getValue("usr/two/same.txt"))
    }

    @Test fun exclusionsAndSymlinksRemainSupported() {
        val root = fixture()
        root.resolve("build.gradle.kts").appendText("""

            generateDataDescriptor {
                excludes.add("usr/one/excluded.txt")
                symlinks.put("usr/link", "usr/one")
            }
        """.trimIndent())
        root.resolve("src/main/assets/usr/one/excluded.txt").writeText("excluded")
        root.resolve("src/main/assets/usr/one/kept.txt").writeText("kept")
        generate(root)
        assertFalse("usr/one/excluded.txt" in files(root))
        assertTrue("usr/one/kept.txt" in files(root))
        val data = Json.parseToJsonElement(root.resolve("src/main/assets/descriptor.json").readText()).jsonObject
        assertEquals("usr/one", data.getValue("symlinks").jsonObject.getValue("usr/link").jsonPrimitive.content)
    }
}
