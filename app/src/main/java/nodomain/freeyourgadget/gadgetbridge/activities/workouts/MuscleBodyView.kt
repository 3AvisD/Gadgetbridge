/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.activities.workouts

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import nodomain.freeyourgadget.gadgetbridge.R
import kotlin.math.min

/**
 * Small front-facing body figure that highlights the muscle groups used by a strength workout.
 */
class MuscleBodyView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {
    private var muscles: Set<String> = emptySet()

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@MuscleBodyView, com.google.android.material.R.attr.colorOnSurfaceVariant)
        alpha = 70
        style = Paint.Style.FILL
    }

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@MuscleBodyView, com.google.android.material.R.attr.colorOnSurfaceVariant)
        alpha = 170
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.body_energy_level_color)
        alpha = 210
        style = Paint.Style.FILL
    }

    fun setMuscles(muscles: Set<String>) {
        this.muscles = muscles
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = min(width / 220f, height / 300f)
        val dx = (width - 220f * scale) / 2f
        val dy = (height - 300f * scale) / 2f
        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)

        drawBody(canvas)
        drawHighlights(canvas)
        canvas.restore()
    }

    private fun drawBody(canvas: Canvas) {
        // head and neck
        canvas.drawCircle(110f, 32f, 18f, basePaint)
        canvas.drawCircle(110f, 32f, 18f, outlinePaint)
        canvas.drawRoundRect(RectF(102f, 48f, 118f, 64f), 4f, 4f, basePaint)

        // torso
        canvas.drawRoundRect(RectF(76f, 64f, 144f, 154f), 18f, 18f, basePaint)
        canvas.drawRoundRect(RectF(76f, 64f, 144f, 154f), 18f, 18f, outlinePaint)
        // hips
        canvas.drawRoundRect(RectF(78f, 148f, 142f, 172f), 12f, 12f, basePaint)

        // arms
        drawLimb(canvas, 76f, 72f, 52f, 124f, 11f)
        drawLimb(canvas, 144f, 72f, 168f, 124f, 11f)
        drawLimb(canvas, 52f, 124f, 40f, 178f, 9f)
        drawLimb(canvas, 168f, 124f, 180f, 178f, 9f)
        canvas.drawCircle(39f, 181f, 7f, basePaint)
        canvas.drawCircle(181f, 181f, 7f, basePaint)

        // legs
        drawLimb(canvas, 92f, 168f, 84f, 236f, 14f)
        drawLimb(canvas, 128f, 168f, 136f, 236f, 14f)
        drawLimb(canvas, 84f, 236f, 80f, 292f, 10f)
        drawLimb(canvas, 136f, 236f, 140f, 292f, 10f)
    }

    private fun drawLimb(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, radius: Float) {
        val paint = Paint(basePaint).apply { strokeWidth = radius * 2f; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
        canvas.drawLine(x1, y1, x2, y2, paint)
    }

    private fun drawHighlights(canvas: Canvas) {
        for (muscle in muscles) {
            when (muscle) {
                "neck" -> oval(canvas, 102f, 48f, 118f, 64f)
                "front_delts", "rear_delts" -> {
                    circle(canvas, 76f, 74f, 11f)
                    circle(canvas, 144f, 74f, 11f)
                }
                "chest" -> {
                    oval(canvas, 80f, 82f, 108f, 110f)
                    oval(canvas, 112f, 82f, 140f, 110f)
                }
                "abs", "lower_abs" -> {
                    val top = if (muscle == "lower_abs") 126f else 112f
                    for (x in 0..1) {
                        for (y in 0..1) {
                            val left = 92f + x * 10f
                            val topY = top + y * 12f
                            canvas.drawRoundRect(RectF(left, topY, left + 8f, topY + 10f), 2f, 2f, highlightPaint)
                        }
                    }
                }
                "obliques" -> {
                    canvas.drawRoundRect(RectF(82f, 112f, 90f, 146f), 4f, 4f, highlightPaint)
                    canvas.drawRoundRect(RectF(130f, 112f, 138f, 146f), 4f, 4f, highlightPaint)
                }
                "biceps", "triceps" -> {
                    canvas.drawCircle(56f, 98f, 9f, highlightPaint)
                    canvas.drawCircle(164f, 98f, 9f, highlightPaint)
                }
                "forearms" -> {
                    canvas.drawCircle(46f, 150f, 8f, highlightPaint)
                    canvas.drawCircle(174f, 150f, 8f, highlightPaint)
                }
                "quads", "hamstrings", "inner_thighs", "outer_hips", "hip_flexors" -> {
                    canvas.drawRoundRect(RectF(78f, 178f, 94f, 224f), 8f, 8f, highlightPaint)
                    canvas.drawRoundRect(RectF(126f, 178f, 142f, 224f), 8f, 8f, highlightPaint)
                }
                "glutes" -> {
                    canvas.drawRoundRect(RectF(82f, 150f, 108f, 172f), 8f, 8f, highlightPaint)
                    canvas.drawRoundRect(RectF(112f, 150f, 138f, 172f), 8f, 8f, highlightPaint)
                }
                "calves", "shins" -> {
                    canvas.drawRoundRect(RectF(76f, 242f, 88f, 278f), 6f, 6f, highlightPaint)
                    canvas.drawRoundRect(RectF(132f, 242f, 144f, 278f), 6f, 6f, highlightPaint)
                }
                "lats", "upper_back", "lower_back" -> {
                    canvas.drawRoundRect(RectF(82f, 82f, 96f, 148f), 7f, 7f, highlightPaint)
                    canvas.drawRoundRect(RectF(124f, 82f, 138f, 148f), 7f, 7f, highlightPaint)
                }
                "others" -> Unit // no specific muscle group to highlight
                else -> canvas.drawRoundRect(RectF(80f, 70f, 140f, 150f), 18f, 18f, highlightPaint)
            }
        }
    }

    private fun circle(canvas: Canvas, x: Float, y: Float, radius: Float) {
        canvas.drawCircle(x, y, radius, highlightPaint)
    }

    private fun oval(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        canvas.drawOval(RectF(left, top, right, bottom), highlightPaint)
    }
}
