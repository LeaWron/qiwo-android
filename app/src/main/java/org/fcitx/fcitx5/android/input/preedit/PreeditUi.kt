/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.preedit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Paint
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.text.Spanned
import android.text.SpannedString
import android.text.style.DynamicDrawableSpan
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import kotlin.math.abs
import androidx.annotation.ColorInt
import androidx.core.text.buildSpannedString
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout

open class PreeditUi(
    override val ctx: Context,
    private val theme: Theme,
    private val setupTextView: (TextView.() -> Unit)? = null
) : Ui {

    class CursorSpan(ctx: Context, @ColorInt color: Int, metrics: Paint.FontMetricsInt) :
        DynamicDrawableSpan() {
        private val drawable = ShapeDrawable(RectShape()).apply {
            paint.color = color
            setBounds(0, metrics.ascent, ctx.dp(1), metrics.bottom)
        }

        override fun getDrawable() = drawable
    }

    private val cursorSpan by lazy {
        CursorSpan(ctx, theme.keyTextColor, upView.paint.fontMetricsInt)
    }

    private fun createTextView() = textView {
        setTextColor(theme.keyTextColor)
        textSize = 16f
        setupTextView?.invoke(this)
    }

    private val upView = createTextView()

    private val downView = createTextView()

    var visible = false
        private set

    /**
     * Invoked with the tapped position as a char index into the preedit string
     * (0..preedit.length). Qiwo: tap-to-move-caret in the preedit area.
     */
    var onPreeditSelectAt: ((Int) -> Unit)? = null

    // rendering state of the last update(), used to map tap position back to preedit index
    private var renderedAuxUpLength = 0
    private var renderedCursor = -1
    private var renderedPreeditLength = 0

    private var touchDownX = 0f
    private var touchDownY = 0f

    init {
        setupPreeditTouch()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPreeditTouch() {
        upView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val slop = v.context.dp(8)
                    if (abs(event.x - touchDownX) <= slop && abs(event.y - touchDownY) <= slop) {
                        handlePreeditTap(v as TextView, event.x, event.y)
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun handlePreeditTap(view: TextView, x: Float, y: Float) {
        if (renderedPreeditLength <= 0) return
        var offset = view.getOffsetForPosition(x, y)
        if (offset < 0) return
        // remove the inline cursor char '|' inserted at renderedCursor
        if (renderedCursor >= 0 && offset > renderedCursor) offset -= 1
        val target = (offset - renderedAuxUpLength).coerceIn(0, renderedPreeditLength)
        onPreeditSelectAt?.invoke(target)
    }

    override val root: View = verticalLayout {
        add(upView, lParams())
        add(downView, lParams())
    }

    private fun updateTextView(view: TextView, str: CharSequence, visible: Boolean) {
        view.text = str
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun update(inputPanel: FcitxEvent.InputPanelEvent.Data) {
        val activeBkg = theme.genericActiveBackgroundColor
        val upString: SpannedString
        val upCursor: Int
        if (inputPanel.auxUp.isEmpty()) {
            upString = inputPanel.preedit.toSpannedString(activeBkg)
            upCursor = inputPanel.preedit.cursor
        } else {
            upString = buildSpannedString {
                append(inputPanel.auxUp.toSpannedString(activeBkg))
                append(inputPanel.preedit.toSpannedString(activeBkg))
            }
            upCursor = inputPanel.preedit.cursor.let {
                if (it < 0) it
                else inputPanel.auxUp.length + it
            }
        }
        val downString = inputPanel.auxDown.toSpannedString(activeBkg)
        val hasUp = upString.isNotEmpty()
        val hasDown = downString.isNotEmpty()
        renderedAuxUpLength = upString.length - inputPanel.preedit.length
        renderedCursor = upCursor
        renderedPreeditLength = inputPanel.preedit.length
        visible = hasUp || hasDown
        if (!visible) {
            updateTextView(upView, "", false)
            updateTextView(downView, "", false)
            return
        }
        // Qiwo: render the cursor even at the end of preedit, so the caret is
        // always visible and the bar reads as editable
        val upStringWithCursor = if (upCursor < 0) {
            upString
        } else buildSpannedString {
            if (upCursor > 0) append(upString, 0, upCursor)
            append('|')
            setSpan(cursorSpan, upCursor, upCursor + 1, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
            append(upString, upCursor, upString.length)
        }
        updateTextView(upView, upStringWithCursor, hasUp)
        updateTextView(downView, downString, hasDown)
    }
}
