/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2023 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.core

import android.os.Build
import android.view.inputmethod.InputMethodSubtype
import androidx.annotation.RequiresApi
import org.fcitx.fcitx5.android.utils.InputMethodUtil
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.inputMethodManager

object SubtypeManager {

    private const val IM_KEYBOARD = "keyboard-us"

    private val knownSubtypes: HashMap<String, InputMethodSubtype> = hashMapOf()

    fun subtypeOf(inputMethod: String): InputMethodSubtype? {
        return knownSubtypes[inputMethod]
    }

    fun inputMethodOf(subtype: InputMethodSubtype): String {
        return subtype.extraValue.ifEmpty { IM_KEYBOARD }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun syncWith(@Suppress("UNUSED_PARAMETER") inputMethods: Array<InputMethodEntry>) {
        // Qiwo: keep a single entry in the system input method picker; switching
        // between internal input methods (rime / english) stays inside the
        // keyboard. Also clears per-IM subtypes registered by previous versions.
        knownSubtypes.clear()
        val imm = appContext.inputMethodManager
        @Suppress("DEPRECATION")
        imm.setAdditionalInputMethodSubtypes(InputMethodUtil.componentName, emptyArray())
    }
}
