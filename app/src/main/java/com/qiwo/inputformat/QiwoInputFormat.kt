/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Qiwo: JNI wrapper for qiwo-input-format-core (auto-spacing between CJK and
 * ASCII alphanumerics). The native library is a prebuilt cdylib vendored at
 * app/src/main/jniLibs/arm64-v8a/libqiwo_input_format.so; source lives in the
 * qiwo-input-format-core repo (see README.QIWO.md for the build command and
 * the source commit it was built from).
 */
package com.qiwo.inputformat

object QiwoInputFormat {

    // 库加载失败（缺 ABI、损坏等）时静默降级为直通：自动空格是增强功能，
    // 不能因为它让上屏路径崩溃。
    private val available: Boolean =
        runCatching { System.loadLibrary("qiwo_input_format") }.isSuccess

    @JvmStatic
    private external fun nativeFormatCommitText(
        commitText: String?,
        beforeCursor: String?,
        afterCursor: String?,
        enabled: Boolean
    ): String?

    /**
     * Format [commitText] for committing: insert spaces between CJK and ASCII
     * alphanumerics, both inside the text and across the cursor boundary
     * described by [beforeCursor]/[afterCursor]. Returns the input unchanged
     * when the native library is unavailable or throws.
     */
    fun format(commitText: String, beforeCursor: String?, afterCursor: String?): String {
        if (!available) return commitText
        return runCatching {
            nativeFormatCommitText(commitText, beforeCursor, afterCursor, true)
        }.getOrNull() ?: commitText
    }
}
