/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant;
/** Loaded by the input method in an isolated class loader; never owns input-method data. */
public final class SharedCore {
    static { System.loadLibrary("qiwo_assistant_core"); }
    public static native String callNative(String command, String payload);
    private SharedCore() {}
}
