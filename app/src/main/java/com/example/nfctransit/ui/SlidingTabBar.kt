package com.example.nfctransit.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.example.nfctransit.R

/**
 * 统一圆角分段胶囊滑轨：选中指示器在切换时平滑滑动并过渡宽度与文字色。
 * 可用于等宽周期标签（fillWidth=true）、紧凑币种切换（fillWidth=false）及图标标签（tabWidthDp 固定）。
 */
class SlidingTabBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    data class TabItem(
        val label: CharSequence,
        val enabled: Boolean = true,
        val contentDescription: CharSequence? = null
    )

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpf(v: Float): Float = v * density

    private val indicatorDrawable = GradientDrawable().apply {
        cornerRadius = dpf(999f)
        setColor(Palette.ACCENT)
    }

    private val indicatorView = View(context).apply {
        background = indicatorDrawable
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val tabRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private var accentColor = Palette.ACCENT
    private var selectedIndex = 0
    private var tabViews: List<TextView> = emptyList()
    private var tabEnabled: MutableList<Boolean> = mutableListOf()
    private var tabLabelsKey: List<CharSequence> = emptyList()
    private var fillWidthMode = true
    private var boldSelectedTab = true
    private var animator: ValueAnimator? = null
    private var onTabClickListener: ((Int) -> Unit)? = null

    init {
        setBackgroundResource(R.drawable.bg_chip_default)
        val pad = dp(3)
        setPadding(pad, pad, pad, pad)
        addView(indicatorView, LayoutParams(0, 0, Gravity.START or Gravity.CENTER_VERTICAL))
        addView(tabRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        tabRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (animator?.isRunning != true) {
                snapIndicatorTo(selectedIndex)
            }
        }
    }

    fun setAccentColor(color: Int) {
        accentColor = color
        indicatorDrawable.setColor(color)
        applyTextColorsImmediate()
    }

    fun setTabs(
        items: List<TabItem>,
        selectedIndex: Int = 0,
        typeface: Typeface? = null,
        textSizeSp: Float = 13f,
        tabHeightDp: Int = 34,
        fillWidth: Boolean = true,
        tabWidthDp: Int? = null,
        horizontalPaddingDp: Int = 12,
        minTabWidthDp: Int = 0,
        boldSelected: Boolean = true,
        onTabClick: (Int) -> Unit
    ) {
        this.onTabClickListener = onTabClick
        this.boldSelectedTab = boldSelected
        val newKeys = items.map { it.label }
        val sameShape = tabViews.size == items.size && newKeys == tabLabelsKey && fillWidthMode == fillWidth
        if (sameShape) {
            updateEnabled(items.map { it.enabled })
            selectIndex(selectedIndex, animate = false)
            return
        }

        animator?.cancel()
        animator = null
        tabRow.removeAllViews()
        tabLabelsKey = newKeys
        fillWidthMode = fillWidth
        tabEnabled = items.map { it.enabled }.toMutableList()
        this.selectedIndex = if (items.isEmpty()) 0 else selectedIndex.coerceIn(0, items.lastIndex)

        tabRow.layoutParams = LayoutParams(
            if (fillWidth) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT
        )

        val hPad = dp(horizontalPaddingDp)
        val heightPx = dp(tabHeightDp)
        val minW = dp(minTabWidthDp)

        tabViews = items.mapIndexed { idx, item ->
            TextView(context).apply {
                text = item.label
                textSize = textSizeSp
                gravity = Gravity.CENTER
                isSingleLine = true
                if (typeface != null) this.typeface = typeface
                contentDescription = item.contentDescription
                minWidth = minW
                if (tabWidthDp == null) setPadding(hPad, 0, hPad, 0)
                // 透明胶囊背景：保证全局水波纹按胶囊形状裁剪
                background = GradientDrawable().apply {
                    cornerRadius = dpf(999f)
                    setColor(Color.TRANSPARENT)
                }
                isEnabled = item.enabled
                isClickable = item.enabled
                isFocusable = item.enabled
                setOnClickListener {
                    if (tabEnabled.getOrNull(idx) == true) {
                        onTabClickListener?.invoke(idx)
                    }
                }
                val lp = when {
                    tabWidthDp != null -> LinearLayout.LayoutParams(dp(tabWidthDp), heightPx)
                    fillWidth -> LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, heightPx, 1f)
                    else -> LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, heightPx)
                }
                tabRow.addView(this, lp)
            }
        }

        indicatorView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        applyTextColorsImmediate()
        if (isLaidOut && tabRow.width > 0) {
            snapIndicatorTo(this.selectedIndex)
        } else {
            post { if (animator?.isRunning != true) snapIndicatorTo(this.selectedIndex) }
        }
    }

    fun updateEnabled(enabledFlags: List<Boolean>) {
        if (enabledFlags.size != tabViews.size) return
        enabledFlags.forEachIndexed { idx, enabled ->
            tabEnabled[idx] = enabled
            tabViews[idx].apply {
                isEnabled = enabled
                isClickable = enabled
                isFocusable = enabled
            }
        }
        if (animator?.isRunning != true) {
            applyTextColorsImmediate()
        }
    }

    fun selectIndex(index: Int, animate: Boolean = true) {
        if (tabViews.isEmpty()) return
        val target = index.coerceIn(0, tabViews.lastIndex)
        val changed = target != selectedIndex
        selectedIndex = target

        val targetView = tabViews[target]
        if (!animate || !isLaidOut || tabRow.width == 0 || targetView.width == 0) {
            animator?.cancel()
            animator = null
            snapIndicatorTo(target)
            applyTextColorsImmediate()
            return
        }

        if (!changed && animator?.isRunning != true) {
            applyTextColorsImmediate()
            return
        }

        val startX = indicatorView.translationX
        val startW = indicatorView.layoutParams.width.toFloat().let {
            if (it <= 0f) targetView.width.toFloat() else it
        }
        val endX = targetView.left.toFloat()
        val endW = targetView.width.toFloat()
        val startColors = tabViews.map { it.currentTextColor }
        val endColors = tabViews.indices.map { i -> targetTextColor(i) }

        animator?.cancel()
        if (boldSelectedTab) {
            tabViews.forEachIndexed { i, tv ->
                val currentTypeface = tv.typeface
                if (i == target) tv.setTypeface(currentTypeface, Typeface.BOLD)
                else if (currentTypeface != null && currentTypeface.isBold) {
                    tv.setTypeface(Typeface.create(currentTypeface, Typeface.NORMAL))
                }
            }
        }

        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ANIM_DURATION_MS
            interpolator = EMPHASIZED_DECEL
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                indicatorView.translationX = startX + (endX - startX) * f
                val w = (startW + (endW - startW) * f).toInt().coerceAtLeast(1)
                if (indicatorView.layoutParams.width != w) {
                    indicatorView.layoutParams = indicatorView.layoutParams.apply {
                        width = w
                        height = targetView.height
                    }
                }
                tabViews.forEachIndexed { i, tv ->
                    tv.setTextColor(ColorUtils.blendARGB(startColors[i], endColors[i], f))
                }
            }
            start()
        }
    }

    private fun snapIndicatorTo(index: Int) {
        val target = tabViews.getOrNull(index) ?: return
        if (target.width <= 0 || target.height <= 0) return
        indicatorView.visibility = View.VISIBLE
        indicatorView.translationX = target.left.toFloat()
        val lp = indicatorView.layoutParams
        if (lp.width != target.width || lp.height != target.height) {
            lp.width = target.width
            lp.height = target.height
            indicatorView.layoutParams = lp
        }
    }

    private fun targetTextColor(index: Int): Int = when {
        index == selectedIndex -> Palette.ON_ACCENT
        tabEnabled.getOrNull(index) == true -> Palette.INK_2
        else -> Palette.INK_DISABLED
    }

    private fun applyTextColorsImmediate() {
        tabViews.forEachIndexed { i, tv ->
            tv.setTextColor(targetTextColor(i))
            if (!boldSelectedTab) return@forEachIndexed
            val tf = tv.typeface
            if (i == selectedIndex) {
                if (tf != null && !tf.isBold) tv.setTypeface(tf, Typeface.BOLD)
            } else {
                if (tf != null && tf.isBold) tv.setTypeface(Typeface.create(tf, Typeface.NORMAL))
            }
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    private companion object {
        const val ANIM_DURATION_MS = 240L
        val EMPHASIZED_DECEL = PathInterpolator(0.2f, 0f, 0f, 1f)
    }
}
