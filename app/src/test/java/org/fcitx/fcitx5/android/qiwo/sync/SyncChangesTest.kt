package org.fcitx.fcitx5.android.qiwo.sync

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class SyncChangesTest {
    private fun apply(root: File, path: String, contents: String) {
        val staged = File(root, "incoming-${System.nanoTime()}").apply { writeText(contents) }
        SyncChanges.apply(root, path, staged, "phone")
    }

    @Test fun distinguishesLearningSnapshotsActiveFilesArchivesAndUnknownFiles() {
        assertEquals("learning-snapshot", SyncChanges.classify("sync/desktop/words.userdb.txt", "phone"))
        assertEquals("dictionary", SyncChanges.classify("base.dict.yaml", "phone"))
        assertEquals("snapshot-archive", SyncChanges.classify("sync/desktop/base.dict.yaml", "phone"))
        assertEquals("unknown", SyncChanges.classify("extra.txt", "phone"))
        assertEquals("internal", SyncChanges.classify(".qiwo-sync/manifest.json", "phone"))
    }

    @Test fun actualChangesSurviveFailuresAndDeploymentOnlyAcknowledgesItsCapturedGeneration() {
        val root = Files.createTempDirectory("qiwo-changes").toFile()
        try {
            apply(root, "default.custom.yaml", "version 1")
            apply(root, "sync/desktop/words.userdb.txt", "word 1")
            apply(root, "sync/desktop/base.dict.yaml", "backup")
            val pending = SyncChanges.pending(root)
            assertEquals(1, pending.merge.size)
            assertEquals(1, pending.deploy.size)
            assertEquals(1, pending.review.size)
            SyncChanges.fileResult(root, "failed")
            assertEquals(pending, SyncChanges.pending(root))
            val token = SyncChanges.begin(root, "deploy")
            apply(root, "default.custom.yaml", "version 2")
            SyncChanges.complete(root, token, "succeeded")
            assertEquals(1, SyncChanges.pending(root).deploy.size)
            val merge = SyncChanges.begin(root, "merge")
            SyncChanges.complete(root, merge, "failed")
            assertEquals(1, SyncChanges.pending(root).merge.size)
            assertTrue(SyncChanges.resultText(root).contains("合并失败"))
        } finally { root.deleteRecursively() }
    }

    @Test fun unchangedAndDeletedFilesAndNotificationDeduplication() {
        val root = Files.createTempDirectory("qiwo-changes").toFile()
        try {
            apply(root, "default.custom.yaml", "same")
            assertEquals(1, SyncChanges.claimDeploymentNotification(root))
            assertEquals(0, SyncChanges.claimDeploymentNotification(root))
            apply(root, "default.custom.yaml", "same")
            assertEquals(1, SyncChanges.pending(root).deploy.size)
            assertEquals(0, SyncChanges.claimDeploymentNotification(root))
            val token = SyncChanges.begin(root, "deploy")
            SyncChanges.complete(root, token, "succeeded")
            SyncChanges.apply(root, "default.custom.yaml", null, "phone")
            assertEquals("deleted", SyncChanges.pending(root).deploy.single().operation)
            assertEquals(1, SyncChanges.claimDeploymentNotification(root))
        } finally { root.deleteRecursively() }
    }

    @Test fun unsafePathsAreRejectedBeforeLocalFilesAreTouched() {
        val root = Files.createTempDirectory("qiwo-changes").toFile()
        try {
            try { SyncChanges.apply(root, "../escape", null, "phone"); fail("Traversal accepted") }
            catch (_: IllegalArgumentException) { }
        } finally { root.deleteRecursively() }
    }
}
