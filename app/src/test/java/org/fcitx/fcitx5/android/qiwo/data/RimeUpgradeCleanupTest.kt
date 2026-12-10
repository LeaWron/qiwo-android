/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.yaml.snakeyaml.Yaml
import org.fcitx.fcitx5.android.qiwo.sync.FileSelector
import java.nio.file.Files

class RimeUpgradeCleanupTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = RimeUpgradeCleanup.fingerprint(mapOf("usr/share/rime-data/rime_frost.schema.yaml" to "v1"))
    private val second = RimeUpgradeCleanup.fingerprint(mapOf("usr/share/rime-data/rime_frost.schema.yaml" to "v2"))

    @Test fun upgradeClearsOnlyBuildAndFiltersMissingSchemaWithExactBackup() {
        val shared = temp.newFolder("shared");val user = temp.newFolder("user")
        shared.resolve("rime_frost.schema.yaml").writeText("schema")
        user.resolve("my_custom.schema.yaml").writeText("user schema")
        user.resolve("build").mkdirs();user.resolve("build/old.schema.yaml").writeText("old")
        user.resolve("test.userdb").mkdirs();user.resolve("test.userdb/data").writeText("learning")
        user.resolve("sync/device").mkdirs();user.resolve("sync/device/data").writeText("sync")
        user.resolve("custom_phrase.txt").writeText("phrase")
        user.resolve(GrammarModelManager.FILE_NAME).writeText("manual model")
        user.resolve("qiwo_grammar.yaml").writeText(GrammarModelManager.GRAMMAR_CONFIG)
        val original = """
            # 用户配置 😀
            patch:
              schema_list:
                - schema: rime_frost # keep shared
                - schema: bopomofo
                - schema: my_custom # keep personal
              other: "unchanged"
        """.trimIndent() + "\n"
        user.resolve("default.custom.yaml").writeText(original)
        val result = RimeUpgradeCleanup.run(shared, user, first)
        assertTrue(result.changed);assertEquals(listOf("bopomofo"), result.removedSchemas)
        val updated = user.resolve("default.custom.yaml").readText()
        assertFalse(updated.contains("schema: bopomofo"))
        assertTrue(updated.contains("- schema: rime_frost # keep shared"))
        assertTrue(updated.contains("- schema: my_custom # keep personal"))
        assertTrue(updated.contains("other: \"unchanged\""))
        assertEquals(original, user.resolve(".qiwo-sync/upgrade-backups").walkTopDown().single { it.name=="default.custom.yaml" }.readText())
        assertFalse(user.resolve("build").exists())
        assertFalse(FileSelector.shouldSync(".qiwo-sync/upgrade-backups/example/default.custom.yaml"))
        assertEquals("learning", user.resolve("test.userdb/data").readText())
        assertEquals("sync", user.resolve("sync/device/data").readText())
        assertEquals("phrase", user.resolve("custom_phrase.txt").readText())
        assertEquals("manual model", user.resolve(GrammarModelManager.FILE_NAME).readText())
        assertEquals(GrammarModelManager.GRAMMAR_CONFIG, user.resolve("qiwo_grammar.yaml").readText())
        user.resolve("build").mkdirs();user.resolve("build/new.cache").writeText("new")
        assertFalse(RimeUpgradeCleanup.run(shared, user, first).changed)
        assertTrue(user.resolve("build/new.cache").exists())
        assertTrue(RimeUpgradeCleanup.run(shared, user, second).changed)
        assertFalse(user.resolve("build").exists())
    }

    @Test fun flowSequenceQuotedKeyAndLastInvalidEntryRemainValidYaml() {
        val shared = temp.newFolder();val user = temp.newFolder()
        shared.resolve("rime_frost.schema.yaml").writeText("schema")
        user.resolve("default.custom.yaml").writeText("# 😀\npatch:\n  \"schema_list\": [{schema: rime_frost}, {schema: retired}]\n  untouched: yes\n")
        assertEquals(listOf("retired"), RimeUpgradeCleanup.run(shared, user, first).removedSchemas)
        val data = Yaml().load<Map<String, Any>>(user.resolve("default.custom.yaml").readText())
        assertTrue((data["patch"] as Map<*, *>).containsKey("untouched"))
        user.resolve("default.custom.yaml").writeText("patch:\n  schema_list:\n    - schema: retired\n  untouched: 7\n")
        RimeUpgradeCleanup.run(shared, user, second)
        val result = Yaml().load<Map<String, Any>>(user.resolve("default.custom.yaml").readText())
        assertFalse((result["patch"] as Map<*, *>).containsKey("schema_list"))
        assertEquals(7, (result["patch"] as Map<*, *>)["untouched"])
    }

    @Test fun allRetiredFlowOverrideFallsBackButUnrelatedNestedListsAreUntouched() {
        val shared = temp.newFolder();val user = temp.newFolder()
        user.resolve("default.custom.yaml").writeText("patch: {schema_list: [{schema: retired}], untouched: 9}\nother: {schema_list: [{schema: extension}]}\n")
        val result = RimeUpgradeCleanup.run(shared, user, first)
        assertEquals(listOf("retired"), result.removedSchemas)
        val parsed = Yaml().load<Map<String, Any>>(user.resolve("default.custom.yaml").readText())
        assertFalse((parsed["patch"] as Map<*, *>).containsKey("schema_list"))
        assertEquals(9, (parsed["patch"] as Map<*, *>)["untouched"])
        assertTrue((parsed["other"] as Map<*, *>).containsKey("schema_list"))
    }

    @Test fun onlyObsoleteOverrideBecomesAnEmptyMappingInsteadOfANullPatch() {
        val shared = temp.newFolder()
        for (source in listOf(
            "patch:\n  schema_list:\n    - schema: retired\n",
            "patch: {schema_list: [{schema: retired}]}\n",
            "schema_list:\n  - schema: retired\n"
        )) {
            val user = temp.newFolder()
            user.resolve("default.custom.yaml").writeText(source)
            RimeUpgradeCleanup.run(shared, user, first)
            val parsed = Yaml().load<Map<String, Any>>(user.resolve("default.custom.yaml").readText())
            if (source.startsWith("patch")) assertEquals(emptyMap<Any, Any>(), parsed["patch"])
            else assertEquals(emptyMap<Any, Any>(), parsed)
        }
    }

    @Test fun unchangedOrMalformedPersonalFileIsNotRewritten() {
        val shared = temp.newFolder();val user = temp.newFolder()
        shared.resolve("valid.schema.yaml").writeText("schema")
        val config = "patch:\n  schema_list: [{schema: valid}]\n  custom: keep\n"
        user.resolve("default.custom.yaml").writeText(config)
        assertEquals(emptyList<String>(), RimeUpgradeCleanup.run(shared, user, first).removedSchemas)
        assertEquals(config, user.resolve("default.custom.yaml").readText())
        assertFalse(user.resolve(".qiwo-sync/upgrade-backups").exists())
        user.resolve("default.custom.yaml").writeText("patch: [broken")
        RimeUpgradeCleanup.run(shared, user, second)
        assertEquals("patch: [broken", user.resolve("default.custom.yaml").readText())
    }

    @Test fun cacheSymlinkCannotDeleteModelOrLearningData() {
        val shared = temp.newFolder();val user = temp.newFolder();val outside = temp.newFolder()
        outside.resolve("private.userdb").writeText("safe")
        Files.createSymbolicLink(user.resolve("build").toPath(), outside.toPath())
        RimeUpgradeCleanup.run(shared, user, first)
        assertEquals("safe", outside.resolve("private.userdb").readText())
        assertFalse(Files.exists(user.resolve("build").toPath()))
    }

    @Test fun onlyRimeContentAffectsFingerprint() {
        assertEquals(first, RimeUpgradeCleanup.fingerprint(mapOf(
            "usr/share/rime-data/rime_frost.schema.yaml" to "v1", "unrelated" to "changed"
        )))
        assertNotEquals(first, second)
    }
}
