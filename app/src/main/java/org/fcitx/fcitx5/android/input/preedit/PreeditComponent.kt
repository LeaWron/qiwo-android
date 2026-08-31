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
import org.fcitx.fcitx5.android.qiwo.input.RimeCaretNavigator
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

    // preedit state (char units) of the last input panel update; cursor -1 when absent
    private var preeditCursor = -1
    private var preeditText = ""

    // Qiwo 编辑模式状态机：
    // reverting —— 进入编辑模式后用退格逐段回退（fluid_editor 有段只回退不删字），
    //              还原为纯拼音、切分固定；期间冻结渲染
    // navFramesLeft/navTargetCursor —— 定位 burst 在途帧计数与预期落点；
    //              期间冻结渲染，落点帧一到即渲染 → 视觉上「直达」
    private var reverting = false
    private var revertRounds = 0
    private var navTargetCursor = -1
    private var navExpectText: String? = null
    private var navDeadline = 0L
    private var lastData: FcitxEvent.InputPanelEvent.Data? = null
    // 每次真实渲染 +1；被抑制的帧会调度一个兜底重绘，若期间没有任何
    // 真实渲染发生（世代号没变）就强制画出最后状态——防合并帧吞掉终态
    private var renderGen = 0

    private fun renderNow(data: FcitxEvent.InputPanelEvent.Data) {
        renderGen++
        ui.update(data)
        val newVisibility = if (ui.visible) View.VISIBLE else View.INVISIBLE
        if (ui.root.visibility != newVisibility) {
            ui.root.visibility = newVisibility
            ui.root.requestLayout()
        }
    }

    private fun scheduleEnsureRepaint() {
        val gen = renderGen
        ui.root.postDelayed({
            if (renderGen == gen) {
                reverting = false
                navExpectText = null
                lastData?.let { renderNow(it) }
            }
        }, 250)
    }

    private fun hasCjk(s: CharSequence) = s.any { c ->
        Character.UnicodeBlock.of(c).let { b ->
            b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                b == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
        }
    }

    private fun isSeparator(c: Char) = c == ' ' || c == '\''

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
            // Qiwo: tap preedit to move the caret (edit mode, stable raw string)
            onPreeditSelectAt = { target -> moveCaretTo(target) }
            // Qiwo: 首次点击进入编辑模式——先全量回退为纯拼音（切分固定）
            onEnterEditMode = {
                if (hasCjk(preeditText)) {
                    reverting = true
                    revertRounds = 0
                    fcitx.launchOnReady { api -> api.sendKey("BackSpace") }
                }
            }
            // Qiwo: 编辑模式单步微调——KP 方向键永远单字符移动
            onNudge = { direction ->
                reverting = false
                navExpectText = null
                val key = if (direction < 0) RimeCaretNavigator.KEY_LEFT
                else RimeCaretNavigator.KEY_RIGHT
                fcitx.launchOnReady { api -> api.sendKey(key) }
            }
        }
    }

    private fun moveCaretTo(target: Int) {
        val text = preeditText
        val cursor = preeditCursor
        if (cursor < 0 || text.isEmpty()) return
        // 编辑模式下串已是纯拼音、切分固定：目标吸附出分隔符、按非分隔符
        // 字符数一次算准 burst，KP 键纯字符步进保证精确
        var snapped = target.coerceIn(0, text.length)
        while (snapped in 1 until text.length && isSeparator(text[snapped]) &&
            !isSeparator(text[snapped - 1])
        ) snapped++
        if (snapped == cursor) return
        val (from, to) = if (snapped < cursor) snapped to cursor else cursor to snapped
        var steps = 0
        for (i in from until to) if (!isSeparator(text[i])) steps++
        if (steps == 0) return
        val key = if (snapped < cursor) RimeCaretNavigator.KEY_LEFT
        else RimeCaretNavigator.KEY_RIGHT
        navTargetCursor = snapped
        navExpectText = text
        navDeadline = android.os.SystemClock.uptimeMillis() + 200
        fcitx.launchOnReady { api -> repeat(steps) { api.sendKey(key) } }
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        preeditCursor = data.preedit.cursor
        preeditText = data.preedit.toString()
        lastData = data
        var render = true
        if (preeditText.isEmpty()) {
            reverting = false
            navExpectText = null
        } else if (reverting) {
            if (hasCjk(preeditText) && revertRounds < 16) {
                // fluid_editor：有已选段时退格只回退不删字，逐段还原为纯拼音
                revertRounds++
                render = false
                fcitx.launchOnReady { api -> api.sendKey("BackSpace") }
            } else {
                reverting = false
            }
        } else if (navExpectText != null) {
            when {
                // 文本变化 = 非纯移动帧（用户打字/删除），立即放行
                preeditText != navExpectText -> navExpectText = null
                preeditCursor == navTargetCursor -> navExpectText = null
                android.os.SystemClock.uptimeMillis() > navDeadline -> navExpectText = null
                else -> render = false // 在途帧
            }
        }
        if (render) {
            renderNow(data)
        } else {
            scheduleEnsureRepaint()
        }
    }
}
