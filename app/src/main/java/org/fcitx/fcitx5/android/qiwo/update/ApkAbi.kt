/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.update
import android.os.Build
import android.os.Process
object ApkAbi {
    fun processAbi(): String = (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS)
        .firstOrNull() ?: error("无法确认输入法架构")
}
