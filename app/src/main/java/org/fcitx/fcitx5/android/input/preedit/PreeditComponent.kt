/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.preedit

import android.view.View
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.theme
import org.mechdancer.dependency.Dependent
import org.mechdancer.dependency.UniqueComponent
import org.mechdancer.dependency.manager.ManagedHandler
import org.mechdancer.dependency.manager.managedHandler
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.horizontalPadding

class PreeditComponent : UniqueComponent<PreeditComponent>(), Dependent, InputBroadcastReceiver,
    ManagedHandler by managedHandler() {

    private val context by manager.context()
    private val theme by manager.theme()
    private val fcitx by manager.fcitx()

    // preedit cursor (char index) of the last input panel update; -1 when absent
    private var preeditCursor = -1

    val ui by lazy {
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        val bkgColor =
            if (!keyBorder && theme is Theme.Builtin) theme.barColor else theme.backgroundColor
        PreeditUi(context, theme, setupTextView = {
            backgroundColor = bkgColor
            horizontalPadding = dp(8)
        }).apply {
            // TODO make it customizable
            root.alpha = 0.8f
            root.visibility = View.INVISIBLE
            // Qiwo: tap preedit to move the caret via Left/Right key events,
            // which rime's navigator handles natively within the composition
            onPreeditSelectAt = { target -> moveCaretTo(target) }
        }
    }

    private fun moveCaretTo(target: Int) {
        if (preeditCursor < 0 || target == preeditCursor) return
        // fcitx5-rime does not implement invokeAction, so moveCursor() is a no-op
        // for rime; send Left/Right instead, which rime's navigator handles within
        // the composition. Display offsets differ from raw input steps when part of
        // the preedit is converted or contains syllable separators; close enough,
        // and another tap refines.
        val delta = target - preeditCursor
        val key = if (delta < 0) "Left" else "Right"
        val n = minOf(kotlin.math.abs(delta), 64)
        fcitx.launchOnReady { api ->
            repeat(n) { api.sendKey(key) }
        }
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        preeditCursor = data.preedit.cursor
        ui.update(data)
        val newVisibility = if (ui.visible) View.VISIBLE else View.INVISIBLE
        if (ui.root.visibility != newVisibility) {
            ui.root.visibility = newVisibility
            // force a layout pass so onComputeInsets refreshes the touchable region
            ui.root.requestLayout()
        }
    }
}
