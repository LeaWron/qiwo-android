/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.input

import kotlin.math.abs

/**
 * Rime 组合串光标导航器（字符精度 + 分隔符感知）。
 *
 * 事实基础（librime navigator.cc）：
 * - Left/Right（Rewind/Forward）在分段顶点会跳音节——不可用于精确定位；
 * - KP_Left/KP_Right（LeftByChar/RightByChar）永远单字符移动，但会把
 *   紧邻的拼写分隔符（空格/'）一并跳过——即一步消费「一个非分隔符
 *   字符 + 若干分隔符」；
 * - 光标向左穿过已转换段会把该段还原为拼音（串头变化、尾部稳定）。
 *
 * 因此：
 * - 度量 = 「距串尾的非分隔符字符数」（步数与之一一对应，空格不计）；
 * - 目标钳位到已转换段（CJK 前缀）之后，点击汉字不会误还原它们；
 * - 单次连发差值步数，反馈轮校正，方向翻转或达轮数上限即停。
 */
object RimeCaretNavigator {

    enum class Source { Panel, Inline }

    const val KEY_LEFT = "KP_Left"
    const val KEY_RIGHT = "KP_Right"

    private const val MAX_ROUNDS = 3
    private const val MAX_BURST = 128

    private var source: Source? = null
    private var targetFromEnd = -1
    private var rounds = 0
    private var lastDirection = 0
    private var lastLen = -1
    private var lastCursor = -1

    fun isActive(src: Source) = source == src && targetFromEnd >= 0

    /** 用户点击：钳位并设定目标，发出第一轮。 */
    suspend fun begin(
        src: Source,
        text: CharSequence,
        cursor: Int,
        target: Int,
        send: suspend (key: String, count: Int) -> Unit
    ) {
        val len = text.length
        if (len <= 0 || cursor < 0) return
        // 点击已转换段（CJK）时落到段后，避免 KP 步进穿入并还原它
        val clamped = target.coerceIn(convertedPrefixEnd(text), len)
        source = src
        targetFromEnd = unitsFromEnd(text, clamped)
        rounds = 0
        lastDirection = 0
        lastLen = -1
        lastCursor = -1
        step(text, cursor, send)
    }

    /** 组合串状态更新反馈：未到位则补发校正。 */
    suspend fun onState(
        src: Source,
        text: CharSequence,
        cursor: Int,
        send: suspend (key: String, count: Int) -> Unit
    ) {
        if (!isActive(src)) return
        step(text, cursor, send)
    }

    fun cancel() {
        source = null
        targetFromEnd = -1
    }

    private suspend fun step(
        text: CharSequence,
        cursor: Int,
        send: suspend (String, Int) -> Unit
    ) {
        val len = text.length
        if (len <= 0 || cursor < 0) {
            cancel()
            return
        }
        if (len == lastLen && cursor == lastCursor) return
        lastLen = len
        lastCursor = cursor

        val delta = targetFromEnd - unitsFromEnd(text, cursor)
        if (delta == 0 || rounds >= MAX_ROUNDS) {
            cancel()
            return
        }
        val direction = if (delta > 0) 1 else -1
        if (lastDirection != 0 && direction != lastDirection) {
            cancel()
            return
        }
        lastDirection = direction
        rounds++
        val key = if (direction > 0) KEY_LEFT else KEY_RIGHT
        send(key, minOf(abs(delta), MAX_BURST))
    }

    // ---- 度量 ----

    private fun isSeparator(c: Char) = c == ' ' || c == '\''

    private fun isCjk(c: Char): Boolean {
        val b = Character.UnicodeBlock.of(c) ?: return false
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            b == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
    }

    /** 位置 pos 右侧的非分隔符字符数（= 从串尾到该处所需的 KP 步数）。 */
    private fun unitsFromEnd(text: CharSequence, pos: Int): Int {
        var units = 0
        for (i in pos.coerceIn(0, text.length) until text.length) {
            if (!isSeparator(text[i])) units++
        }
        return units
    }

    /** 已转换段（CJK 前缀，含其后紧随的分隔符）的结束位置。 */
    private fun convertedPrefixEnd(text: CharSequence): Int {
        var i = 0
        var lastCjkEnd = 0
        while (i < text.length) {
            val c = text[i]
            when {
                isCjk(c) -> {
                    i++
                    lastCjkEnd = i
                }
                isSeparator(c) && lastCjkEnd == i -> {
                    i++
                    lastCjkEnd = i
                }
                else -> break
            }
        }
        return lastCjkEnd
    }
}
