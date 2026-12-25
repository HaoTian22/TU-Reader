package com.example.nfctransit.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.example.nfctransit.R
import com.example.nfctransit.util.AppLanguage
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 自定义日期范围弹窗：
 * 支持四种内联模式切换（日历选日 / 年份网格 / 月份网格 / 手动输入 YYYY-MM-DD），
 * 日历头部含「« / < / 年份▾ 月份▾ / > / »」，区间以 M3 连续淡色带连接起止端点圆。
 */
object DateRangeDialog {

    private enum class PickerMode { DAYS, YEARS, MONTHS, INPUT }

    fun show(
        context: Context,
        accentColor: Int,
        initialStart: String?,
        initialEnd: String?,
        minDataDate: String? = null,
        maxDataDate: String? = null,
        onSelected: (start: String, end: String) -> Unit
    ) {
        val dm = context.resources.displayMetrics
        val density = dm.density
        fun dp(v: Int) = (v * density).toInt()
        fun dpf(v: Float) = v * density

        val todayCal = Calendar.getInstance()
        val todayYear = todayCal.get(Calendar.YEAR)
        val todayMonth = todayCal.get(Calendar.MONTH)
        val today = formatIsoDate(todayYear, todayMonth, todayCal.get(Calendar.DAY_OF_MONTH))

        val primary = accentColor
        val surface = Palette.SURFACE
        val fieldBg = Palette.FILL
        val onSurface = Palette.INK
        val muted = Palette.INK_3
        val primaryContainer = ColorUtils.blendARGB(surface, primary, 0.14f)
        val onPrimaryContainer = if (Palette.isDark || isDark(primary)) Palette.INK
            else ColorUtils.blendARGB(Palette.INK, primary, 0.5f)

        // 起止选择状态（yyyy-MM-dd，区间内排序保证 start <= end）
        var start: String? = initialStart?.let { parseStrictIsoDate(it)?.let { (y, m, d) -> formatIsoDate(y, m, d) } }
        var end: String? = initialEnd?.let { parseStrictIsoDate(it)?.let { (y, m, d) -> formatIsoDate(y, m, d) } }
        if (start != null && end != null && start!! > end!!) {
            val t = start; start = end; end = t
        }

        // 当前展示的年月（优先定位到开始日期，其次最晚数据日期，最后今天）
        val anchorParts = start?.let(::parseStrictIsoDate)
            ?: maxDataDate?.let(::parseStrictIsoDate)
        var displayYear = anchorParts?.first ?: todayYear
        var displayMonth = anchorParts?.second ?: todayMonth
        var mode = PickerMode.DAYS

        val minYear = listOfNotNull(
            2000,
            todayYear - 15,
            displayYear - 5,
            minDataDate?.take(4)?.toIntOrNull()
        ).min()
        val maxYear = listOfNotNull(
            todayYear + 5,
            displayYear + 5,
            maxDataDate?.take(4)?.toIntOrNull()
        ).max()

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.setCancelable(true)

        val fa = Typeface.createFromAsset(context.assets, "fonts/fa-solid-900.otf")
        fun icon(code: String, sizeDp: Int, color: Int, textSp: Float? = null) = TextView(context).apply {
            text = code
            typeface = fa
            textSize = textSp ?: (sizeDp * 0.65f).roundToInt().coerceAtLeast(12).toFloat()
            setTextColor(color)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

        fun pillBg(color: Int, strokeColor: Int = Color.TRANSPARENT, strokeWidthDp: Float = 0f, radiusDp: Float = 999f) =
            GradientDrawable().apply {
                cornerRadius = dpf(radiusDp)
                setColor(color)
                if (strokeWidthDp > 0f) setStroke(dpf(strokeWidthDp).roundToInt().coerceAtLeast(1), strokeColor)
            }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dpf(28f)
                setColor(surface)
            }
        }

        // ── 头部：日历图标 + 标题 + 模式切换 + 关闭 ──
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(icon("\uF073", 24, primary, 17f)) // fa-calendar-days
        header.addView(TextView(context).apply {
            setText(R.string.date_range_title)
            setTextColor(onSurface)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val modeToggleBtn = icon("\uF044", 32, primary, 15f).apply { // fa-pen-to-square
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.date_range_switch_input_cd)
        }
        val closeBtn = icon("\uF00D", 32, muted, 16f).apply { // fa-xmark
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.action_close)
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(modeToggleBtn)
        header.addView(closeBtn)
        root.addView(header)

        // ── 起止日期摘要盒（日历模式可见） ──
        fun fieldBox() = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = pillBg(fieldBg, radiusDp = 12f)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun populateField(box: LinearLayout, isStart: Boolean): TextView {
            box.addView(TextView(context).apply {
                setText(if (isStart) R.string.label_start_date else R.string.label_end_date)
                setTextColor(muted)
                textSize = 11f
            })
            return TextView(context).apply {
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setSingleLine(true)
                setPadding(0, dp(2), 0, 0)
                box.addView(this)
            }
        }
        val startBox = fieldBox()
        val startValue = populateField(startBox, true)
        val endBox = fieldBox()
        val endValue = populateField(endBox, false)
        val rangeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        rangeRow.addView(startBox)
        rangeRow.addView(icon("\uF061", 24, primary, 12f)) // fa-arrow-right
        rangeRow.addView(endBox)
        root.addView(rangeRow)

        // ── 日历导航条：«  <  [年份 ▾] [月份 ▾]  >  » ──
        val prevYearBtn = icon("\uF100", 30, primary, 12f).apply { // fa-angles-left
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.date_range_prev_year_cd)
        }
        val prevMonthBtn = icon("\uF053", 30, primary, 12f).apply { // fa-chevron-left
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.date_range_prev_month_cd)
        }
        val nextMonthBtn = icon("\uF054", 30, primary, 12f).apply { // fa-chevron-right
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.date_range_next_month_cd)
        }
        val nextYearBtn = icon("\uF101", 30, primary, 12f).apply { // fa-angles-right
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.date_range_next_year_cd)
        }

        fun makeDropdownPill(descRes: Int): Triple<LinearLayout, TextView, TextView> {
            val label = TextView(context).apply {
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(onSurface)
                setSingleLine(true)
            }
            val chev = TextView(context).apply {
                text = "\uF078" // fa-chevron-down
                typeface = fa
                textSize = 10f
                setTextColor(muted)
                setPadding(dp(4), 0, 0, 0)
            }
            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(5), dp(8), dp(5))
                background = pillBg(Color.TRANSPARENT)
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(descRes)
                addView(label)
                addView(chev)
            }
            return Triple(pill, label, chev)
        }

        val (yearPill, yearPillLabel, yearPillChev) = makeDropdownPill(R.string.date_range_select_year_cd)
        val (monthPill, monthPillLabel, monthPillChev) = makeDropdownPill(R.string.date_range_select_month_cd)

        val centerPills = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (AppLanguage.isChinese()) {
            centerPills.addView(yearPill)
            centerPills.addView(monthPill)
        } else {
            centerPills.addView(monthPill)
            centerPills.addView(yearPill)
        }

        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(8))
        }
        navBar.addView(prevYearBtn)
        navBar.addView(prevMonthBtn)
        navBar.addView(centerPills)
        navBar.addView(nextMonthBtn)
        navBar.addView(nextYearBtn)
        root.addView(navBar)

        // ── 固定高度 252dp 日历内容区（日/年/月切换无抖动） ──
        val calendarBodyHeight = dp(252) // 24dp weekday + 6 * 38dp rows
        val calendarBody = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, calendarBodyHeight)
        }

        // 1) 日网格容器
        val daysContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val weekdays = (Calendar.SUNDAY..Calendar.SATURDAY).map { dow ->
            val cal = Calendar.getInstance().apply { set(Calendar.DAY_OF_WEEK, dow) }
            SimpleDateFormat("EEEEE", AppLanguage.locale()).format(cal.time)
        }
        val weekdayRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        weekdays.forEach { w ->
            weekdayRow.addView(TextView(context).apply {
                text = w
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(muted)
                layoutParams = LinearLayout.LayoutParams(0, dp(24), 1f)
            })
        }
        daysContainer.addView(weekdayRow)

        val cells = Array(6) {
            val rowView = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            daysContainer.addView(rowView)
            Array(7) {
                TextView(context).apply {
                    gravity = Gravity.CENTER
                    textSize = 14f
                    rowView.addView(this, LinearLayout.LayoutParams(0, dp(38), 1f))
                }
            }
        }
        calendarBody.addView(daysContainer)

        // 2) 年份网格容器（3 列可滚动）
        val yearScroll = ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
        }
        val yearGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        yearScroll.addView(yearGrid)
        calendarBody.addView(yearScroll)

        // 3) 月份网格容器（4×3）
        val monthGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }
        val monthButtons = arrayOfNulls<TextView>(12)
        for (r in 0 until 4) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            for (c in 0 until 3) {
                val monthIdx = r * 3 + c
                val cal = Calendar.getInstance().apply {
                    set(Calendar.DAY_OF_MONTH, 1)
                    set(Calendar.MONTH, monthIdx)
                }
                val btn = TextView(context).apply {
                    text = SimpleDateFormat("MMM", AppLanguage.locale()).format(cal.time)
                    gravity = Gravity.CENTER
                    textSize = 15f
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setMargins(dp(4), 0, dp(4), 0)
                    }
                }
                monthButtons[monthIdx] = btn
                row.addView(btn)
            }
            monthGrid.addView(row)
        }
        calendarBody.addView(monthGrid)
        root.addView(calendarBody)

        // 4) 手动输入容器（INPUT 模式可见）
        val inputContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, dp(8))
            visibility = View.GONE
        }
        fun makeInputField(labelRes: Int, imeOption: Int): EditText {
            inputContainer.addView(TextView(context).apply {
                setText(labelRes)
                setTextColor(muted)
                textSize = 12f
                setPadding(dp(4), 0, 0, dp(6))
            })
            return EditText(context).apply {
                hint = context.getString(R.string.date_range_input_hint)
                setHintTextColor(muted)
                setTextColor(onSurface)
                textSize = 15f
                isSingleLine = true
                imeOptions = imeOption
                setPadding(dp(14), 0, dp(14), 0)
                background = pillBg(fieldBg, radiusDp = 12f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
                ).apply { bottomMargin = dp(12) }
                inputContainer.addView(this)
            }
        }
        val startInput = makeInputField(R.string.label_start_date, EditorInfo.IME_ACTION_NEXT)
        val endInput = makeInputField(R.string.label_end_date, EditorInfo.IME_ACTION_DONE)
        val inputError = TextView(context).apply {
            textSize = 12f
            setTextColor(Palette.DANGER)
            setPadding(dp(4), 0, dp(4), 0)
            visibility = View.GONE
        }
        inputContainer.addView(inputError)
        root.addView(inputContainer)

        // ── 底部按钮：今天（左） | 取消 / 确定（右） ──
        val todayBtn = TextView(context).apply {
            setText(R.string.date_range_today)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primary)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
        }
        val cancelBtn = TextView(context).apply {
            setText(R.string.action_cancel)
            textSize = 15f
            setTextColor(onSurface)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = pillBg(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        val confirmBtn = TextView(context).apply {
            setText(R.string.action_ok)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primary)
            setPadding(dp(14), dp(8), dp(8), dp(8))
            background = pillBg(Color.TRANSPARENT)
            setOnClickListener {
                if (start != null && end != null) {
                    dialog.dismiss()
                    onSelected(start!!, end!!)
                }
            }
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        btnRow.addView(todayBtn)
        btnRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        btnRow.addView(cancelBtn)
        btnRow.addView(confirmBtn)
        root.addView(btnRow)

        val yearViews = mutableMapOf<Int, TextView>()
        var updatingInputs = false

        fun hideKeyboard() {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(root.windowToken, 0)
        }

        fun updateConfirm() {
            val ready = start != null && end != null && inputError.visibility != View.VISIBLE
            confirmBtn.setTextColor(if (ready) primary else Palette.INK_DISABLED)
            confirmBtn.isClickable = ready
        }

        fun updateTodayButton() {
            val onToday = displayYear == todayYear && displayMonth == todayMonth
            todayBtn.visibility = if (mode != PickerMode.INPUT && !onToday) View.VISIBLE else View.INVISIBLE
        }

        fun renderFields() {
            val pickPlaceholder = context.getString(R.string.date_range_pick)
            startValue.text = start ?: pickPlaceholder
            startValue.setTextColor(if (start != null) onSurface else muted)
            endValue.text = end ?: pickPlaceholder
            endValue.setTextColor(if (end != null) onSurface else muted)

            val awaitingStart = start == null || end != null
            val awaitingEnd = start != null && end == null
            startBox.background = if (awaitingStart) {
                pillBg(fieldBg, primary, 1.5f, 12f)
            } else {
                pillBg(fieldBg, radiusDp = 12f)
            }
            endBox.background = if (awaitingEnd) {
                pillBg(fieldBg, primary, 1.5f, 12f)
            } else {
                pillBg(fieldBg, radiusDp = 12f)
            }
        }

        fun renderNavBar() {
            yearPillLabel.text = context.getString(R.string.date_range_year_label, displayYear)
            val monthCal = Calendar.getInstance().apply {
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.YEAR, displayYear)
                set(Calendar.MONTH, displayMonth)
            }
            monthPillLabel.text = SimpleDateFormat("MMM", AppLanguage.locale()).format(monthCal.time)

            val yearsOpen = mode == PickerMode.YEARS
            val monthsOpen = mode == PickerMode.MONTHS
            yearPill.background = pillBg(if (yearsOpen) primaryContainer else Color.TRANSPARENT)
            yearPillLabel.setTextColor(if (yearsOpen) primary else onSurface)
            yearPillChev.setTextColor(if (yearsOpen) primary else muted)
            yearPillChev.text = if (yearsOpen) "\uF077" else "\uF078"

            monthPill.background = pillBg(if (monthsOpen) primaryContainer else Color.TRANSPARENT)
            monthPillLabel.setTextColor(if (monthsOpen) primary else onSurface)
            monthPillChev.setTextColor(if (monthsOpen) primary else muted)
            monthPillChev.text = if (monthsOpen) "\uF077" else "\uF078"

            prevYearBtn.visibility = if (yearsOpen) View.INVISIBLE else View.VISIBLE
            nextYearBtn.visibility = if (yearsOpen) View.INVISIBLE else View.VISIBLE
            prevMonthBtn.visibility = if (mode == PickerMode.DAYS) View.VISIBLE else View.INVISIBLE
            nextMonthBtn.visibility = if (mode == PickerMode.DAYS) View.VISIBLE else View.INVISIBLE
        }

        fun renderDayGrid() {
            val cal = Calendar.getInstance().apply {
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.YEAR, displayYear)
                set(Calendar.MONTH, displayMonth)
            }
            val firstOffset = cal.get(Calendar.DAY_OF_WEEK) - 1
            val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            val s = start
            val e = end
            val hasRange = s != null && e != null && s < e
            for (i in 0 until 42) {
                val row = i / 7
                val col = i % 7
                val cell = cells[row][col]
                val day = i - firstOffset + 1
                if (day < 1 || day > daysInMonth) {
                    cell.text = ""
                    cell.background = null
                    cell.isClickable = false
                    cell.setTextColor(onSurface)
                    continue
                }
                val dateStr = formatIsoDate(displayYear, displayMonth, day)
                val isStart = dateStr == s
                val isEnd = dateStr == e
                val inRange = hasRange && dateStr > s!! && dateStr < e!!
                val isToday = dateStr == today
                cell.text = day.toString()
                cell.isClickable = true
                cell.typeface = if (isToday || isStart || isEnd) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                cell.background = when {
                    isStart || isEnd || inRange || isToday -> RangeDayDrawable(
                        primary = primary,
                        stripColor = primaryContainer,
                        isStart = isStart,
                        isEnd = isEnd,
                        hasRange = hasRange,
                        inRange = inRange,
                        isToday = isToday,
                        roundLeft = col == 0 || day == 1,
                        roundRight = col == 6 || day == daysInMonth,
                        strokePx = dpf(1f)
                    )
                    else -> null
                }
                cell.setTextColor(
                    when {
                        isStart || isEnd -> Palette.ON_ACCENT
                        inRange -> onPrimaryContainer
                        isToday -> primary
                        else -> onSurface
                    }
                )
                cell.setOnClickListener {
                    when {
                        start == null -> start = dateStr
                        end != null -> { start = dateStr; end = null }
                        else -> {
                            end = dateStr
                            if (start!! > end!!) { val t = start; start = end; end = t }
                        }
                    }
                    inputError.visibility = View.GONE
                    renderFields()
                    renderDayGrid()
                    updateConfirm()
                }
            }
        }

        fun styleYearButtons() {
            yearViews.forEach { (yr, view) ->
                val selected = yr == displayYear
                val current = yr == todayYear
                view.background = when {
                    selected -> pillBg(primary)
                    current -> pillBg(Color.TRANSPARENT, primary, 1f)
                    else -> pillBg(Color.TRANSPARENT)
                }
                view.setTextColor(
                    when {
                        selected -> Palette.ON_ACCENT
                        current -> primary
                        else -> onSurface
                    }
                )
                view.typeface = if (selected || current) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }

        fun renderMonthGrid() {
            monthButtons.forEachIndexed { monthIdx, btn ->
                if (btn == null) return@forEachIndexed
                val selected = monthIdx == displayMonth
                val current = displayYear == todayYear && monthIdx == todayMonth
                btn.background = when {
                    selected -> pillBg(primary)
                    current -> pillBg(Color.TRANSPARENT, primary, 1f)
                    else -> pillBg(Color.TRANSPARENT)
                }
                btn.setTextColor(
                    when {
                        selected -> Palette.ON_ACCENT
                        current -> primary
                        else -> onSurface
                    }
                )
                btn.typeface = if (selected || current) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }

        fun scrollToSelectedYear() {
            val target = yearViews[displayYear] ?: return
            val rowParent = target.parent as? View ?: return
            yearScroll.post {
                val y = (rowParent.top - (yearScroll.height - rowParent.height) / 2).coerceAtLeast(0)
                yearScroll.scrollTo(0, y)
            }
        }

        lateinit var setMode: (PickerMode) -> Unit

        // 构建年份网格（3 列）
        val allYears = (minYear..maxYear).toList()
        allYears.chunked(3).forEach { chunk ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
                ).apply { bottomMargin = dp(4) }
            }
            chunk.forEach { yr ->
                val btn = TextView(context).apply {
                    text = yr.toString()
                    gravity = Gravity.CENTER
                    textSize = 15f
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setMargins(dp(4), 0, dp(4), 0)
                    }
                    setOnClickListener {
                        displayYear = yr
                        setMode(PickerMode.DAYS)
                    }
                }
                yearViews[yr] = btn
                row.addView(btn)
            }
            repeat(3 - chunk.size) {
                row.addView(View(context), LinearLayout.LayoutParams(0, dp(38), 1f))
            }
            yearGrid.addView(row)
        }

        monthButtons.forEachIndexed { monthIdx, btn ->
            btn?.setOnClickListener {
                displayMonth = monthIdx
                setMode(PickerMode.DAYS)
            }
        }

        fun validateInputs() {
            if (updatingInputs || mode != PickerMode.INPUT) return
            val rawStart = startInput.text.toString()
            val rawEnd = endInput.text.toString()
            val pStart = parseStrictIsoDate(rawStart)
            val pEnd = parseStrictIsoDate(rawEnd)
            if (rawStart.isBlank() || rawEnd.isBlank() || pStart == null || pEnd == null) {
                inputError.setText(R.string.date_range_err_format)
                inputError.visibility = View.VISIBLE
                confirmBtn.setTextColor(Palette.INK_DISABLED)
                confirmBtn.isClickable = false
                return
            }
            val isoStart = formatIsoDate(pStart.first, pStart.second, pStart.third)
            val isoEnd = formatIsoDate(pEnd.first, pEnd.second, pEnd.third)
            if (isoStart > isoEnd) {
                inputError.setText(R.string.date_range_err_order)
                inputError.visibility = View.VISIBLE
                confirmBtn.setTextColor(Palette.INK_DISABLED)
                confirmBtn.isClickable = false
                return
            }
            start = isoStart
            end = isoEnd
            inputError.visibility = View.GONE
            updateConfirm()
        }

        val inputWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = validateInputs()
        }
        startInput.addTextChangedListener(inputWatcher)
        endInput.addTextChangedListener(inputWatcher)

        setMode = { next ->
            val leavingInput = mode == PickerMode.INPUT && next != PickerMode.INPUT
            mode = next
            if (leavingInput) {
                hideKeyboard()
                start?.let(::parseStrictIsoDate)?.let { (y, m, _) ->
                    displayYear = y
                    displayMonth = m
                }
                inputError.visibility = View.GONE
            }
            val isInput = mode == PickerMode.INPUT
            rangeRow.visibility = if (isInput) View.GONE else View.VISIBLE
            navBar.visibility = if (isInput) View.GONE else View.VISIBLE
            calendarBody.visibility = if (isInput) View.GONE else View.VISIBLE
            inputContainer.visibility = if (isInput) View.VISIBLE else View.GONE

            daysContainer.visibility = if (mode == PickerMode.DAYS) View.VISIBLE else View.GONE
            yearScroll.visibility = if (mode == PickerMode.YEARS) View.VISIBLE else View.GONE
            monthGrid.visibility = if (mode == PickerMode.MONTHS) View.VISIBLE else View.GONE

            modeToggleBtn.text = if (isInput) "\uF073" else "\uF044"
            modeToggleBtn.contentDescription = context.getString(
                if (isInput) R.string.date_range_switch_calendar_cd else R.string.date_range_switch_input_cd
            )

            if (isInput) {
                updatingInputs = true
                startInput.setText(start.orEmpty())
                endInput.setText(end.orEmpty())
                startInput.setSelection(startInput.text.length)
                updatingInputs = false
                inputError.visibility = View.GONE
                startInput.requestFocus()
            } else {
                renderFields()
                renderNavBar()
                when (mode) {
                    PickerMode.DAYS -> renderDayGrid()
                    PickerMode.YEARS -> {
                        styleYearButtons()
                        scrollToSelectedYear()
                    }
                    PickerMode.MONTHS -> renderMonthGrid()
                    PickerMode.INPUT -> Unit
                }
            }
            updateTodayButton()
            updateConfirm()
        }

        modeToggleBtn.setOnClickListener {
            setMode(if (mode == PickerMode.INPUT) PickerMode.DAYS else PickerMode.INPUT)
        }
        yearPill.setOnClickListener {
            setMode(if (mode == PickerMode.YEARS) PickerMode.DAYS else PickerMode.YEARS)
        }
        monthPill.setOnClickListener {
            setMode(if (mode == PickerMode.MONTHS) PickerMode.DAYS else PickerMode.MONTHS)
        }
        startBox.setOnClickListener {
            start?.let(::parseStrictIsoDate)?.let { (y, m, _) ->
                displayYear = y
                displayMonth = m
                setMode(PickerMode.DAYS)
            }
        }
        endBox.setOnClickListener {
            end?.let(::parseStrictIsoDate)?.let { (y, m, _) ->
                displayYear = y
                displayMonth = m
                setMode(PickerMode.DAYS)
            }
        }
        prevYearBtn.setOnClickListener {
            displayYear--
            renderNavBar()
            if (mode == PickerMode.MONTHS) renderMonthGrid() else renderDayGrid()
            updateTodayButton()
        }
        nextYearBtn.setOnClickListener {
            displayYear++
            renderNavBar()
            if (mode == PickerMode.MONTHS) renderMonthGrid() else renderDayGrid()
            updateTodayButton()
        }
        prevMonthBtn.setOnClickListener {
            if (displayMonth == 0) { displayYear--; displayMonth = 11 } else displayMonth--
            renderNavBar(); renderDayGrid(); updateTodayButton()
        }
        nextMonthBtn.setOnClickListener {
            if (displayMonth == 11) { displayYear++; displayMonth = 0 } else displayMonth++
            renderNavBar(); renderDayGrid(); updateTodayButton()
        }
        todayBtn.setOnClickListener {
            displayYear = todayYear
            displayMonth = todayMonth
            setMode(PickerMode.DAYS)
        }

        setMode(PickerMode.DAYS)

        dialog.setContentView(root)
        val width = minOf(dp(332), dm.widthPixels - dp(32))
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
        dialog.window?.decorView?.keepTouchFeedback()
    }

    /** 日历格背景：M3 连续淡色区间带 + 起止实心圆 / 今日描边圆 */
    private class RangeDayDrawable(
        private val primary: Int,
        private val stripColor: Int,
        private val isStart: Boolean,
        private val isEnd: Boolean,
        private val hasRange: Boolean,
        private val inRange: Boolean,
        private val isToday: Boolean,
        private val roundLeft: Boolean,
        private val roundRight: Boolean,
        private val strokePx: Float
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val cx = b.centerX().toFloat()
            val cy = b.centerY().toFloat()
            val circleRadius = (minOf(w, h) - strokePx * 2f) / 2f
            val stripTop = cy - circleRadius
            val stripBottom = cy + circleRadius

            // 连续区间底带
            if (inRange) {
                paint.style = Paint.Style.FILL
                paint.color = stripColor
                rect.set(b.left.toFloat(), stripTop, b.right.toFloat(), stripBottom)
                val rl = if (roundLeft) circleRadius else 0f
                val rr = if (roundRight) circleRadius else 0f
                if (rl > 0f || rr > 0f) {
                    path.reset()
                    path.addRoundRect(rect, floatArrayOf(rl, rl, rr, rr, rr, rr, rl, rl), Path.Direction.CW)
                    canvas.drawPath(path, paint)
                } else {
                    canvas.drawRect(rect, paint)
                }
            } else if (hasRange && (isStart || isEnd)) {
                paint.style = Paint.Style.FILL
                paint.color = stripColor
                if (isStart) {
                    canvas.drawRect(cx, stripTop, b.right.toFloat(), stripBottom, paint)
                } else {
                    canvas.drawRect(b.left.toFloat(), stripTop, cx, stripBottom, paint)
                }
            }

            // 端点实心圆 / 今日描边圆
            when {
                isStart || isEnd -> {
                    paint.style = Paint.Style.FILL
                    paint.color = primary
                    canvas.drawCircle(cx, cy, circleRadius, paint)
                }
                isToday -> {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = strokePx
                    paint.color = primary
                    canvas.drawCircle(cx, cy, circleRadius - strokePx / 2f, paint)
                }
            }
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun isDark(color: Int): Boolean {
        val r = Color.red(color); val g = Color.green(color); val b = Color.blue(color)
        return (0.2126 * r + 0.7152 * g + 0.0722 * b) < 160
    }
}
