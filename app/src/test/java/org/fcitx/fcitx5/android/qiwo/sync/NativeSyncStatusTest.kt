/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.sync

import org.fcitx.fcitx5.android.core.RawConfig
import org.junit.Assert.*
import org.junit.Test

class NativeSyncStatusTest {
    @Test fun readsLiveValuesInsideCfgWithoutUsingDescriptionsOrRootFields() {
        val status=RawConfig(arrayOf(
            RawConfig("Lease","False"),
            RawConfig("desc",arrayOf(RawConfig("Lease","False"))),
            RawConfig("cfg",arrayOf(
                RawConfig("Lease",true),RawConfig("Quiet",true),
                RawConfig("Protocol","qiwo-sync-apply-v1"),
                RawConfig("Operation","qiwo-merge"),RawConfig("Phase","merging")
            ))
        ))
        assertEquals("True",status.syncStatusValue("Lease"))
        assertEquals("True",status.syncStatusValue("Quiet"))
        assertEquals("qiwo-sync-apply-v1",status.syncStatusValue("Protocol"))
        assertEquals("qiwo-merge",status.syncStatusValue("Operation"))
        assertEquals("merging",status.syncStatusValue("Phase"))
        assertNull(status.syncStatusValue("Missing"))
    }
    @Test fun missingConfigurationCannotLookLikeAnAcquiredLease() {
        assertNull(RawConfig(arrayOf(RawConfig("Lease",true))).syncStatusValue("Lease"))
        assertNull(RawConfig().syncStatusValue("Lease"))
    }
}
