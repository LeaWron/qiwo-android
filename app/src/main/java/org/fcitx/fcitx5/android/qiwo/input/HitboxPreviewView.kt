/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A proportional illustration; changing it never changes the persisted preference. */
class HitboxPreviewView(context: Context) : View(context) {

    private fun dp(value: Float) = value * resources.displayMetrics.density
    private fun sp(value: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    private val colors = context.obtainStyledAttributes(intArrayOf(
        androidx.appcompat.R.attr.colorPrimary, android.R.attr.colorForeground, android.R.attr.colorBackground
    )).run {
        try {
            intArrayOf(getColor(0, Color.DKGRAY), getColor(1, Color.BLACK), getColor(2, Color.WHITE))
        } finally {
            recycle()
        }
    }
    private val edgeColor = ColorUtils.setAlphaComponent(colors[0], 64)
    private val centerColor = ColorUtils.blendARGB(colors[2], colors[1], 0.16f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgeOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors[0]
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val centerOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorUtils.setAlphaComponent(colors[1], 160)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(2f)), 0f)
    }
    private val keyText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors[1]
        textSize = sp(16f)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val legendText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors[1]
        textSize = sp(12f)
    }

    var edgeRatio: Float = 0.32f
        set(value) {
            val bounded = if (value.isFinite()) value.coerceIn(0.15f, 0.45f) else 0.32f
            if (field == bounded) return
            field = bounded
            updateDescription()
            requestLayout()
            invalidate()
        }

    private val edgePercent get() = (edgeRatio * 100).roundToInt()
    private val centerPercent get() = 100 - 2 * edgePercent
    private val centerLabel get() = context.getString(R.string.qiwo_hitbox_preview_center, centerPercent)
    private val edgeLabel get() = context.getString(R.string.qiwo_hitbox_preview_edge, edgePercent)
    private val labelHeight get() = keyText.fontMetrics.run { descent - ascent }
    private val legendHeight get() = max(dp(12f), legendText.fontMetrics.run { descent - ascent })
    private fun legendWidth(label: String) = dp(18f) + legendText.measureText(label)
    private fun singleLineLegend(width: Float) =
        legendWidth(centerLabel) + dp(16f) + legendWidth(edgeLabel) <= width

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        updateDescription()
    }

    private fun updateDescription() {
        contentDescription = context.getString(R.string.qiwo_hitbox_preview_description, edgePercent, centerPercent)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize(max(suggestedMinimumWidth, dp(280f).roundToInt()), widthMeasureSpec)
        val available = (width - paddingLeft - paddingRight).toFloat()
        val legendRows = if (singleLineLegend(available)) 1 else 2
        val height = paddingTop + paddingBottom + dp(8f) + labelHeight + dp(6f) + dp(76f) +
            dp(16f) + legendRows * legendHeight + (legendRows - 1) * dp(8f) + dp(8f)
        setMeasuredDimension(width, resolveSize(height.roundToInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val available = (width - paddingLeft - paddingRight).toFloat()
        if (available <= dp(16f)) return
        val gap = dp(8f)
        val keyWidth = min(dp(88f), (available - 2 * gap) / 3)
        val start = paddingLeft + (available - (3 * keyWidth + 2 * gap)) / 2
        val labelTop = paddingTop + dp(8f)
        val keyTop = labelTop + labelHeight + dp(6f)
        for ((index, letter) in listOf("A", "S", "D").withIndex()) {
            val left = start + index * (keyWidth + gap)
            val key = RectF(left, keyTop, left + keyWidth, keyTop + dp(76f))
            canvas.drawText(letter, key.centerX(), labelTop - keyText.fontMetrics.ascent, keyText)
            fill.color = edgeColor
            canvas.drawRoundRect(key, dp(6f), dp(6f), fill)
            canvas.drawRoundRect(key, dp(6f), dp(6f), edgeOutline)
            val center = RectF(key).apply { inset(width() * edgeRatio, height() * edgeRatio) }
            fill.color = centerColor
            canvas.drawRect(center, fill)
            canvas.drawRect(center, centerOutline)
        }
        val legendTop = keyTop + dp(76f) + dp(16f)
        if (singleLineLegend(available)) {
            val total = legendWidth(centerLabel) + dp(16f) + legendWidth(edgeLabel)
            val x = paddingLeft + (available - total) / 2
            drawLegend(canvas, x, legendTop, centerLabel, centerColor, centerOutline)
            drawLegend(canvas, x + legendWidth(centerLabel) + dp(16f), legendTop, edgeLabel, edgeColor, edgeOutline)
        } else {
            // Keep the graphic readable with large system fonts and narrow dialogs.
            drawLegend(canvas, paddingLeft.toFloat(), legendTop, centerLabel, centerColor, centerOutline)
            drawLegend(canvas, paddingLeft.toFloat(), legendTop + legendHeight + dp(8f), edgeLabel, edgeColor, edgeOutline)
        }
    }

    private fun drawLegend(canvas: Canvas, x: Float, top: Float, label: String, color: Int, outline: Paint) {
        val swatchTop = top + (legendHeight - dp(12f)) / 2
        val swatch = RectF(x, swatchTop, x + dp(12f), swatchTop + dp(12f))
        fill.color = color
        canvas.drawRect(swatch, fill)
        canvas.drawRect(swatch, outline)
        val baseline = top + (legendHeight - (legendText.descent() + legendText.ascent())) / 2
        canvas.drawText(label, x + dp(18f), baseline, legendText)
    }
}
