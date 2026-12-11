package org.fcitx.fcitx5.android.qiwo.sync

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlatformArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private fun allowed(prefix: String, path: String) = platformEntryAllowed(prefix, path, "app_preferences.xml")

    @Test fun preferencesExcludeSecretsAndPathAliases() {
        assertTrue(allowed("shared_prefs", "app_preferences.xml"))
        for (name in listOf("qiwo_ai_private.xml", "qiwo_ai_private.xml.bak", "./qiwo_ai_private.xml",
                "../shared_prefs/qiwo_ai_private.xml")) {
            assertFalse(allowed("shared_prefs", name))
        }
        assertFalse(allowed("external", ".qiwo-sync/webdav.ini"))
    }

    @Test fun importingLegacyArchiveDiscardsSecretsAndSqliteSidecars() {
        val zip = temp.newFile("legacy.zip")
        val paths = listOf("shared_prefs/qiwo_ai_private.xml", "shared_prefs/./qiwo_ai_private.xml",
            "shared_prefs/app_preferences.xml", "databases/clbdb", "databases/clbdb-shm",
            "databases/clbdb-wal", "databases/clbdb-journal", "databases/androidx.work.workdb")
        java.util.zip.ZipOutputStream(zip.outputStream()).use { out ->
            for (name in paths) {
                out.putNextEntry(java.util.zip.ZipEntry(name))
                out.write(name.toByteArray())
            }
        }
        val dest = temp.newFolder()
        extractPlatformArchive(zip, dest, "app_preferences.xml")
        assertEquals(setOf("databases/clbdb", "shared_prefs/app_preferences.xml"),
            dest.walk().filter { it.isFile }.map { it.relativeTo(dest).path }.toSet())
    }

    @Test fun onlyClipboardMainDatabaseIsPortable() {
        assertTrue(allowed("databases", "clbdb"))
        for (name in listOf("androidx.work.workdb", "androidx.work.workdb-wal", "clbdb-wal",
                "clbdb-shm", "clbdb-journal", "clbdb.restore")) {
            assertFalse(allowed("databases", name))
        }
    }

    @Test fun restoreRemovesOnlyMatchingSidecarsBeforeRoomOpens() {
        val db = temp.newFile("clbdb").apply { writeText("old") }
        val unrelated = temp.newFile("androidx.work.workdb-wal")
        val companions = listOf("-wal", "-shm", "-journal").map { temp.newFile(db.name + it) }
        restorePlatformDatabase(db)
        assertTrue(companions.all { it.exists() })
        temp.newFile("clbdb.restore").writeText("new")
        restorePlatformDatabase(db)
        restorePlatformDatabase(db)
        assertEquals("new", db.readText())
        assertTrue(companions.none { it.exists() })
        assertTrue(unrelated.isFile)
    }
}
