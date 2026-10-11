/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.sync

import org.fcitx.fcitx5.android.core.RawConfig

/** Android wraps native configuration values in cfg and descriptions in desc. */
internal fun RawConfig.syncStatusValue(name: String): String? =
    findByName("cfg")?.findByName(name)?.value
