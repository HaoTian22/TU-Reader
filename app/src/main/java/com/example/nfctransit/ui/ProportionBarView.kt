package com.example.nfctransit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * 轻量横向多色占比条：整条胶囊圆角裁剪，段间保留细间距，小占比保底最小可见宽。
 * 用于首页总览卡片的余额占比条与总览统计摘要卡的消费占比条。
 */
class ProportionBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var segments: List<Pair<Int, Float>> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val boundsRect = RectF()
    private val segRect = RectF()

    private val density get() = resources.displayMetrics.density
    private val gapPx get() = 1.5f * density
    private val minWidthPx get() = 3f * density

    fun setSegments(segments: List<Pair<Int, Float>>) {
        this.segments = segments.filter { it.second > 0f }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = h / 2f
        boundsRect.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(boundsRect, radius, radius, Path.Direction.CW)

        val save = canvas.save()
        canvas.clipPath(clipPath)

        if (segments.isEmpty()) {
            paint.color = Palette.FILL
            canvas.drawRect(boundsRect, paint)
            canvas.restoreToCount(save)
            return
        }

        val totalGap = gapPx * (segments.size - 1)
        val usableW = (w - totalGap).coerceAtLeast(1f)
        val totalFraction = segments.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(1e-6f)
        val rawWidths = FloatArray(segments.size) { i ->
            (segments[i].second / totalFraction) * usableW
        }

        // 确保极小的非零段也能看到，从宽段按比例扣回多余部分
        if (segments.size > 1 && usableW > minWidthPx * segments.size) {
            var deficit = 0f
            var surplus = 0f
            for (i in rawWidths.indices) {
                if (rawWidths[i] < minWidthPx) {
                    deficit += minWidthPx - rawWidths[i]
                    rawWidths[i] = minWidthPx
                } else {
                    surplus += rawWidths[i] - minWidthPx
                }
            }
            if (deficit > 0f && surplus > 0f) {
                for (i in rawWidths.indices) {
                    if (rawWidths[i] > minWidthPx) {
                        val share = (rawWidths[i] - minWidthPx) / surplus
                        rawWidths[i] -= deficit * share
                    }
                }
            }
        }

        var x = 0f
        for (i in segments.indices) {
            val segW = if (i == segments.lastIndex) (w - x).coerceAtLeast(0f) else rawWidths[i]
            paint.color = segments[i].first
            segRect.set(x, 0f, x + segW, h)
            canvas.drawRect(segRect, paint)
            x += segW + gapPx
        }
        canvas.restoreToCount(save)
    }
}
