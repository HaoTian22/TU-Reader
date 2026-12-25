package com.example.nfctransit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import com.example.nfctransit.R
import com.example.nfctransit.model.CategorySpending
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 环形饼图（空心圆）：按分类画圆弧，中心显示总开销。
 * 支持轻点与滑动（scrub）选择扇区：选中扇区加粗高亮置顶、其余淡化，
 * 可通过 details 弹出气泡，也可通过 onSelect 同步外部图例/明细面板。
 */
class DonutChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val labelBaseSize = 45f
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.INK_3
        textSize = labelBaseSize
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val amountBaseSize = 84f
    private val amountPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.INK
        textSize = amountBaseSize
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.INK }
    private val bubbleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpToPx(1)
    }
    private val bubbleTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3FFFFFF.toInt()
        textSize = sp(10f)
    }
    private val bubbleValuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = sp(12f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bubbleRect = RectF()
    private val arcRect = RectF()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var startedOnRing = false
    private var scrubbing = false

    private var segments: List<CategorySpending> = emptyList()
    private var totalText = "¥0.00"
    private var centerLabel: String? = null
    private var details: List<Pair<String, String>>? = null
    private var onSegmentSelected: ((Int) -> Unit)? = null
    private var selected = -1

    /**
     * centerLabel 为中心小标题，null = 默认"总开销"；
     * details 与 segments 一一对应（名称, 数值文字），非 null 时在选中扇区旁显示气泡；
     * onSelect 在用户点选/滑动扇区变化时回调（-1 表示取消选中）。
     */
    fun setSegments(
        segments: List<CategorySpending>,
        totalText: String,
        centerLabel: String? = null,
        details: List<Pair<String, String>>? = null,
        onSelect: ((Int) -> Unit)? = null
    ) {
        this.segments = segments
        this.totalText = totalText
        this.centerLabel = centerLabel
        this.details = details?.takeIf { it.size == segments.size }
        this.onSegmentSelected = onSelect
        selected = -1
        invalidate()
    }

    /** 由外部图例行同步选中态（传 -1 取消选中） */
    fun selectSegment(index: Int) {
        val normalized = if (index in segments.indices) index else -1
        if (selected != normalized) {
            selected = normalized
            invalidate()
        }
    }

    private fun ringStroke(size: Float): Float = (size * 0.155f).coerceIn(dpToPx(16), dpToPx(24))

    private fun ringRadius(size: Float, strokeW: Float): Float = size / 2f - strokeW / 2f - dpToPx(5)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val size = min(width, height).toFloat()
        val strokeW = ringStroke(size)
        val radius = ringRadius(size, strokeW)
        val centerX = width / 2f
        val centerY = height / 2f
        arcRect.set(
            centerX - radius, centerY - radius,
            centerX + radius, centerY + radius
        )

        if (segments.isNotEmpty()) {
            val gapDegrees = if (segments.size <= 1) 0f else 2f
            var start = -90f // 从 12 点方向起画
            var selectedStart = 0f
            var selectedSweep = 0f
            for (i in segments.indices) {
                val seg = segments[i]
                val sweep = seg.percent * 360f
                val effectiveGap = minOf(gapDegrees, sweep * 0.35f)
                val drawSweep = (sweep - effectiveGap).coerceAtLeast(1f)
                val drawStart = start + effectiveGap / 2f
                if (i == selected) {
                    selectedStart = drawStart
                    selectedSweep = drawSweep
                } else {
                    ringPaint.strokeWidth = strokeW
                    ringPaint.color = if (selected < 0) seg.color
                    else ColorUtils.blendARGB(Palette.SURFACE, seg.color, 0.35f)
                    canvas.drawArc(arcRect, drawStart, drawSweep, false, ringPaint)
                }
                start += sweep
            }
            if (selected in segments.indices) {
                ringPaint.strokeWidth = strokeW + dpToPx(2.5f)
                ringPaint.color = segments[selected].color
                canvas.drawArc(arcRect, selectedStart, selectedSweep, false, ringPaint)
            }
        }

        // 中心：总开销金额 + 标签。按圆环内径缩放，避免长金额贴近或压到圆环
        labelPaint.color = Palette.INK_3
        amountPaint.color = Palette.INK
        val innerDiameter = (radius - strokeW / 2f) * 2f
        val maxTextW = (innerDiameter * 0.84f).coerceAtLeast(dpToPx(24))
        val maxBlockH = (innerDiameter * 0.72f).coerceAtLeast(dpToPx(24))
        val gap = dpToPx(6)
        amountPaint.textSize = amountBaseSize
        labelPaint.textSize = labelBaseSize
        val labelFm = labelPaint.fontMetrics
        val labelLineH = labelFm.bottom - labelFm.top

        var scale = 1f
        val amountW = amountPaint.measureText(totalText)
        if (amountW > maxTextW) scale = min(scale, maxTextW / amountW)
        val totalLabel = centerLabel ?: context.getString(R.string.stats_donut_total)
        val labelW = labelPaint.measureText(totalLabel)
        if (labelW > maxTextW) scale = min(scale, maxTextW / labelW)
        val baseGlyphH = Rect().also { amountPaint.getTextBounds(totalText, 0, totalText.length, it) }.height().toFloat()
        val baseBlockH = labelLineH + gap + baseGlyphH
        if (baseBlockH > maxBlockH) scale = min(scale, maxBlockH / baseBlockH)

        amountPaint.textSize = amountBaseSize * scale * 0.78f
        labelPaint.textSize = labelBaseSize * scale
        val lFm = labelPaint.fontMetrics
        val lH = lFm.bottom - lFm.top
        val aBounds = Rect().also { amountPaint.getTextBounds(totalText, 0, totalText.length, it) }
        val aTop = aBounds.top.toFloat()
        val aH = aBounds.height().toFloat()
        val blockH = lH + gap + aH
        val blockTop = centerY - blockH / 2f - dpToPx(2)
        val labelBaseline = blockTop - lFm.top
        val amountBaseline = labelBaseline + gap - aTop
        canvas.drawText(totalLabel, centerX, labelBaseline, labelPaint)
        canvas.drawText(totalText, centerX, amountBaseline, amountPaint)

        details?.getOrNull(selected)?.let { (title, value) ->
            drawBubble(canvas, title, value, centerX, centerY, radius, strokeW)
        }
    }

    /** 选中气泡：锚在扇区弧线中点，上半环放在锚点上方、下半环放在下方，左右不超出视图 */
    private fun drawBubble(
        canvas: Canvas,
        title: String,
        value: String,
        cx: Float,
        cy: Float,
        radius: Float,
        strokeW: Float
    ) {
        val startFraction = segments.take(selected).sumOf { it.percent.toDouble() }
        val mid = Math.toRadians((startFraction + segments[selected].percent / 2.0) * 360.0 - 90.0)
        val ax = cx + (radius * cos(mid)).toFloat()
        val ay = cy + (radius * sin(mid)).toFloat()

        val padH = dpToPx(8)
        val maxW = (width - padH * 2).coerceAtLeast(0f)
        val name = TextUtils.ellipsize(title, bubbleTitlePaint, maxW, TextUtils.TruncateAt.END).toString()
        val valText = TextUtils.ellipsize(value, bubbleValuePaint, maxW, TextUtils.TruncateAt.END).toString()
        val w = (maxOf(bubbleTitlePaint.measureText(name), bubbleValuePaint.measureText(valText)) + padH * 2)
            .coerceAtMost(width.toFloat())
        val h = dpToPx(38)
        val offset = strokeW / 2f + dpToPx(5)
        val top = (if (ay <= cy) ay - offset - h else ay + offset).coerceIn(0f, (height - h).coerceAtLeast(0f))
        val left = (ax - w / 2f).coerceIn(0f, (width - w).coerceAtLeast(0f))
        bubbleRect.set(left, top, left + w, top + h)

        bubblePaint.color = if (Palette.isDark) Palette.NIGHT_2 else Palette.INK
        val corner = dpToPx(8)
        canvas.drawRoundRect(bubbleRect, corner, corner, bubblePaint)
        if (Palette.isDark) {
            bubbleBorderPaint.color = Palette.LINE
            canvas.drawRoundRect(bubbleRect, corner, corner, bubbleBorderPaint)
        }
        canvas.drawText(name, left + padH, top + dpToPx(15), bubbleTitlePaint)
        canvas.drawText(valText, left + padH, top + dpToPx(31), bubbleValuePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if ((details == null && onSegmentSelected == null) || segments.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                startedOnRing = isOnRing(event.x, event.y)
                scrubbing = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scrubbing) {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (hypot(dx, dy) > touchSlop) {
                        if (dx > dy * 0.7f || (selected >= 0 && startedOnRing)) {
                            scrubbing = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                        } else {
                            return false
                        }
                    }
                }
                if (scrubbing) {
                    val idx = segmentAtAngle(event.x, event.y)
                    if (idx >= 0 && idx != selected) {
                        selected = idx
                        invalidate()
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onSegmentSelected?.invoke(idx)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!scrubbing) {
                    val index = segmentAt(event.x, event.y)
                    val next = if (index == selected) -1 else index
                    if (next != selected) {
                        selected = next
                        invalidate()
                        onSegmentSelected?.invoke(next)
                    }
                }
                scrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                scrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun isOnRing(x: Float, y: Float): Boolean {
        val size = min(width, height).toFloat()
        val strokeW = ringStroke(size)
        val radius = ringRadius(size, strokeW)
        val dist = hypot(x - width / 2f, y - height / 2f)
        val minDist = (radius - strokeW).coerceAtLeast(dpToPx(10))
        return dist in minDist..(radius + strokeW)
    }

    /** 仅按角度命中扇区（允许滑动时手指偏离窄圆环，便于精确选中极小扇区） */
    private fun segmentAtAngle(x: Float, y: Float): Int {
        val dx = x - width / 2f
        val dy = y - height / 2f
        if (hypot(dx, dy) < dpToPx(10)) return -1
        val angle = (Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 90.0 + 360.0) % 360.0
        return donutSegmentIndexForAngle(segments.map { it.percent }, angle)
    }

    /** 触点所在扇区：圆环内外各放宽一些便于点中；圆心或环外返回 -1 */
    private fun segmentAt(x: Float, y: Float): Int =
        if (!isOnRing(x, y)) -1 else segmentAtAngle(x, y)

    private fun dpToPx(dp: Int): Float = dp * resources.displayMetrics.density
    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
