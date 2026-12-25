package com.example.nfctransit.ui

import android.content.res.ColorStateList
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
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListPopupWindow
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.checkbox.MaterialCheckBox
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.example.nfctransit.MainActivity
import com.example.nfctransit.R
import com.example.nfctransit.databinding.FragmentStatsBinding
import com.example.nfctransit.model.CardCountSegment
import com.example.nfctransit.model.CategorySpending
import com.example.nfctransit.model.CustomChartConfig
import com.example.nfctransit.model.CustomChartData
import com.example.nfctransit.model.CustomChartItem
import com.example.nfctransit.model.StatsChartType
import com.example.nfctransit.model.StatsDimension
import com.example.nfctransit.model.StatsMetric
import com.example.nfctransit.util.AppLanguage
import java.text.SimpleDateFormat
import java.util.Calendar
import com.example.nfctransit.model.DailySpending
import com.example.nfctransit.model.LineStat
import com.example.nfctransit.model.StationStat
import com.example.nfctransit.model.amountLabel
import kotlin.math.ceil
import kotlin.math.roundToInt

class StatsFragment : Fragment(R.layout.fragment_stats) {

    private var _binding: FragmentStatsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by viewModels({ requireActivity() })

    /** 是否为首页进入的多卡总览统计模式 */
    private val isOverview: Boolean
        get() = arguments?.getBoolean("overview", false) == true

    /** 当前主题色（总览模式固定 Palette.ACCENT；单卡模式跟随卡片渐变起点） */
    private var accentColor = Palette.ACCENT
    // 每日消费柱状图选中态（-1 未选中）；trendBars 为各柱视图及其原色，用于淡化未选中柱
    private var trendSelected = -1
    private var trendBars: List<Pair<View, Int>> = emptyList()
    private var trendData: List<DailySpending> = emptyList()
    private var cardFilterPopup: PopupWindow? = null
    private var periodPopup: PopupWindow? = null
    private var currencyPopup: PopupWindow? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentStatsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnBack.setOnClickListener { (activity as? MainActivity)?.animatePredictiveBack() }

        viewModel.ensureStatsMode(isOverview)
        binding.tvStatsTitle.setText(if (isOverview) R.string.stats_overview_title else R.string.stats_title)
        binding.cardBadge.visibility = if (isOverview) View.GONE else View.VISIBLE
        binding.cardFilterDropdown.visibility = if (isOverview) View.VISIBLE else View.GONE
        binding.sectionByCardTitle.visibility = if (isOverview) View.VISIBLE else View.GONE
        binding.cardCards.root.visibility = if (isOverview) View.VISIBLE else View.GONE

        // FontAwesome 图标
        val fa = Typeface.createFromAsset(requireContext().assets, "fonts/fa-solid-900.otf")
        binding.btnBackCurrent.typeface = fa
        binding.btnPrevPeriod.typeface = fa
        binding.btnNextPeriod.typeface = fa
        binding.iconPeriodChevron.typeface = fa
        binding.iconDateEdit.typeface = fa
        binding.iconCurrencyChevron.typeface = fa
        binding.iconCardFilterChevron.typeface = fa
        // 透明胶囊背景保证全局水波纹按圆/胶囊形状裁剪
        binding.btnPrevPeriod.background = pillDrawable(Color.TRANSPARENT)
        binding.btnNextPeriod.background = pillDrawable(Color.TRANSPARENT)
        binding.btnBackCurrent.background = pillDrawable(Color.TRANSPARENT)
        binding.dateRangeClickArea.background = pillDrawable(Color.TRANSPARENT)
        setupCustomChart(fa)

        binding.currencyDropdown.setOnClickListener { showCurrencyDropdown() }
        if (isOverview) {
            binding.cardFilterDropdown.setOnClickListener { showCardFilterDropdown() }
            viewModel.cards.observe(viewLifecycleOwner) { renderCardFilterSummary() }
            viewModel.overviewSelectedCardIds.observe(viewLifecycleOwner) { renderCardFilterSummary() }
            viewModel.cardChartColors.observe(viewLifecycleOwner) { renderCardFilterSummary() }
        }

        // 点击页面任意非柱体区域（图表空白、汇总卡、排行卡等）时取消柱状图选中。
        // 监听挂在 ScrollView 的内容容器 contentContainer（普通 LinearLayout，走 View 默认
        // onTouchEvent，会调用 OnTouchListener）上：点击柱体时柱（clickable）消费 DOWN，
        // 容器 onTouch 不触发，弹窗保持；点击其他区域时 DOWN 穿透到容器自身，onTouch 触发收起。
        binding.contentContainer.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) selectTrendBar(-1, toggle = false)
            false
        }
        binding.rootScroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            binding.headerDivider.alpha = if (scrollY > 0) 1f else 0f
        }

        setupPeriodControls()

        viewModel.customRange.observe(viewLifecycleOwner) { (start, end) ->
            if (currentPeriod == StatsPeriods.CUSTOM) {
                animateRangeText(formatPeriodRange(start, end).ifEmpty { getString(R.string.date_range_pick) })
            }
        }
        viewModel.statsPeriod.observe(viewLifecycleOwner) { updatePeriodControls() }

        // 主题色：总览模式固定 Palette.ACCENT；单卡模式跟随卡片
        viewModel.mainAccent.observe(viewLifecycleOwner) { accent ->
            accentColor = if (isOverview) Palette.ACCENT else accent.toInt()
            binding.btnBack.setTextColor(accentColor)
            binding.btnPrevPeriod.setTextColor(accentColor)
            binding.btnNextPeriod.setTextColor(accentColor)
            binding.btnBackCurrent.setTextColor(accentColor)
            binding.tvPeriodLabel.setTextColor(accentColor)
            binding.iconPeriodChevron.setTextColor(accentColor)
            binding.tvCardBadge.setTextColor(accentColor)
            binding.cardCustom.chartTypeGroup.setAccentColor(accentColor)
            updateAccentPills()
            updatePeriodControls()
            viewModel.customChartConfig.value?.let { bindCustomOptions(it, animate = false) }
            viewModel.customChart.value?.let { bindCustomChart(it) }
        }

        // 上一期/下一期 / 回到当前
        binding.btnPrevPeriod.setOnClickListener { viewModel.shiftPeriod(-1) }
        binding.btnNextPeriod.setOnClickListener { viewModel.shiftPeriod(1) }
        binding.btnBackCurrent.setOnClickListener { viewModel.backToCurrentPeriod() }
        viewModel.periodOffset.observe(viewLifecycleOwner) { offset ->
            val navigable = currentPeriod == StatsPeriods.WEEK ||
                currentPeriod == StatsPeriods.MONTH ||
                currentPeriod == StatsPeriods.YEAR
            binding.btnBackCurrent.visibility =
                if (navigable && offset != 0) View.VISIBLE else View.GONE
        }

        viewModel.selectedCard.observe(viewLifecycleOwner) { card ->
            if (card != null) {
                binding.tvCardBadge.text = MetaText.cardBadge(card.name, card.lastFour)
                binding.tvCardBadge.setTextColor(Palette.accentFor(card.gradientStartColor))
            }
        }

        viewModel.periodRange.observe(viewLifecycleOwner) { range ->
            val text = if (currentPeriod == StatsPeriods.CUSTOM && range.isEmpty()) {
                getString(R.string.date_range_pick)
            } else range
            animateRangeText(text)
        }

        viewModel.statsSummary.observe(viewLifecycleOwner) { summary ->
            binding.cardSummary.sumTotalSpending.text =
                "${summary.currency}${String.format("%.2f", summary.totalSpendingYuan)}"
            binding.cardSummary.sumRideCount.text =
                resources.getQuantityString(R.plurals.rides_count, summary.rideCount, summary.rideCount)
            binding.cardSummary.sumAvgDaily.text =
                "${summary.currency}${String.format("%.2f", summary.avgDailyYuan)}"
        }

        viewModel.topStations.observe(viewLifecycleOwner) { stations ->
            bindRankList(binding.cardStations.stationListContainer, stations, accentColor)
        }

        viewModel.topLines.observe(viewLifecycleOwner) { lines ->
            bindRankList(binding.cardLines.lineListContainer, lines, accentColor)
        }

        viewModel.dailySpending.observe(viewLifecycleOwner) { daily ->
            bindBarChart(daily)
        }

        // 多币种卡：币种切换胶囊（金额类统计只统计所选币种）
        viewModel.statsCurrencies.observe(viewLifecycleOwner) { bindCurrencyChips() }
        viewModel.statsCurrency.observe(viewLifecycleOwner) { bindCurrencyChips() }

        viewModel.cardSpending.observe(viewLifecycleOwner) { items ->
            bindCardProportionSummary(items)
            if (isOverview) {
                val card = binding.cardCards
                val total = items.sumOf { it.amountYuan }
                val currency = items.firstOrNull()?.currency ?: viewModel.statsCurrency.value ?: "¥"
                val legendWidthPx = applyDonutCardLayout(card.chartRow, card.donutChart, card.cardLegend, items.size)
                val rowViews = mutableListOf<LinearLayout>()
                var selectedIdx = -1

                fun renderSelectedRow() {
                    rowViews.forEachIndexed { i, row ->
                        (row.background as? GradientDrawable)?.setColor(
                            if (i == selectedIdx) Palette.FILL else Color.TRANSPARENT
                        )
                    }
                }

                card.donutChart.setSegments(
                    segments = items,
                    totalText = "$currency${String.format("%.2f", total)}",
                    details = items.map {
                        it.name to "$currency${String.format("%.2f", it.amountYuan)} ${String.format("%.1f%%", it.percent * 100)}"
                    },
                    onSelect = { idx ->
                        selectedIdx = idx
                        renderSelectedRow()
                    }
                )
                bindSpendingLegend(
                    container = card.cardLegend,
                    items = items,
                    legendWidthPx = legendWidthPx,
                    label = { it },
                    outRows = rowViews,
                    onRowClick = { idx ->
                        val next = if (selectedIdx == idx) -1 else idx
                        selectedIdx = next
                        card.donutChart.selectSegment(next)
                        renderSelectedRow()
                    }
                )
                renderSelectedRow()
            }
        }

        viewModel.categorySpending.observe(viewLifecycleOwner) { items ->
            val card = binding.cardCategories
            bindInteractiveDonutCard(
                chartRow = card.chartRow,
                donut = card.donutChart,
                legend = card.categoryLegend,
                breakdownHint = card.breakdownHint,
                breakdownSection = card.breakdownSection,
                breakdownDot = card.breakdownDot,
                breakdownTitle = card.breakdownTitle,
                breakdownTotal = card.breakdownTotal,
                breakdownBar = card.breakdownBar,
                breakdownLegend = card.breakdownLegend,
                items = items,
                label = TransitLabels::type
            )
        }

        viewModel.citySpending.observe(viewLifecycleOwner) { items ->
            val card = binding.cardCities
            bindInteractiveDonutCard(
                chartRow = card.chartRow,
                donut = card.donutChart,
                legend = card.cityLegend,
                breakdownHint = card.breakdownHint,
                breakdownSection = card.breakdownSection,
                breakdownDot = card.breakdownDot,
                breakdownTitle = card.breakdownTitle,
                breakdownTotal = card.breakdownTotal,
                breakdownBar = card.breakdownBar,
                breakdownLegend = card.breakdownLegend,
                items = items,
                label = TransitLabels::city
            )
        }

        viewModel.customChartConfig.observe(viewLifecycleOwner) { bindCustomOptions(it) }
        viewModel.customChart.observe(viewLifecycleOwner) { bindCustomChart(it) }
    }

    // ── 自定义图表（Google Analytics 探索报告风格） ──

    private val dimensionOptions = listOf(
        StatsDimension.CARD to R.string.stats_dim_card,
        StatsDimension.DATE to R.string.stats_dim_date,
        StatsDimension.WEEKDAY to R.string.stats_dim_weekday,
        StatsDimension.HOUR to R.string.stats_dim_hour,
        StatsDimension.MONTH to R.string.stats_dim_month,
        StatsDimension.TYPE to R.string.stats_dim_type,
        StatsDimension.CITY to R.string.stats_dim_city,
        StatsDimension.LINE to R.string.stats_dim_line,
        StatsDimension.STATION to R.string.stats_dim_station
    )

    private fun availableDimensionOptions(): List<Pair<StatsDimension, Int>> =
        if (isOverview) dimensionOptions else dimensionOptions.filter { it.first != StatsDimension.CARD }
    private val metricOptions = listOf(
        StatsMetric.SPENDING to R.string.stats_metric_spending,
        StatsMetric.RIDES to R.string.stats_metric_rides,
        StatsMetric.AVG_FARE to R.string.stats_metric_avg_fare
    )
    /** 图表类型切换：FontAwesome 图标 + 无障碍描述 */
    private val chartTypeOptions = listOf(
        Triple(StatsChartType.LINE, "", R.string.stats_chart_line),     // fa-chart-line
        Triple(StatsChartType.COLUMN, "", R.string.stats_chart_column), // fa-chart-column
        Triple(StatsChartType.BAR, "", R.string.stats_chart_bar),       // fa-chart-bar
        Triple(StatsChartType.DONUT, "", R.string.stats_chart_donut)    // fa-chart-pie
    )
    /** 数据表默认显示的行数，超出折叠 */
    private val tableCollapsedRows = 10
    private var tableExpanded = false
    private var faTypeface: Typeface? = null

    private fun metricLabel(metric: StatsMetric) = getString(metricOptions.first { it.first == metric }.second)
    private fun dimensionLabel(dimension: StatsDimension) = getString(dimensionOptions.first { it.first == dimension }.second)

    private fun setupCustomChart(fa: Typeface) {
        faTypeface = fa
        val card = binding.cardCustom
        card.chevDimension.typeface = fa
        card.chevMetric.typeface = fa
        card.pickDimension.setOnClickListener { anchor ->
            val config = viewModel.customChartConfig.value ?: return@setOnClickListener
            val options = availableDimensionOptions()
            val selected = if (!isOverview && config.dimension == StatsDimension.CARD) StatsDimension.DATE else config.dimension
            showPicker(anchor, options, selected) {
                tableExpanded = false
                viewModel.setCustomChartConfig(config.copy(dimension = it))
            }
        }
        card.pickMetric.setOnClickListener { anchor ->
            val config = viewModel.customChartConfig.value ?: return@setOnClickListener
            showPicker(anchor, metricOptions, config.metric) { viewModel.setCustomChartConfig(config.copy(metric = it)) }
        }
        val initialConfig = viewModel.customChartConfig.value ?: CustomChartConfig()
        val effectiveInitial = if (!isOverview && initialConfig.dimension == StatsDimension.CARD) {
            initialConfig.copy(dimension = StatsDimension.DATE)
        } else initialConfig
        card.chartTypeGroup.setAccentColor(accentColor)
        card.chartTypeGroup.setTabs(
            items = chartTypeOptions.map { (type, icon, res) ->
                SlidingTabBar.TabItem(
                    label = icon,
                    enabled = effectiveInitial.isChartTypeAvailable(type),
                    contentDescription = getString(res)
                )
            },
            selectedIndex = chartTypeOptions.indexOfFirst { it.first == effectiveInitial.effectiveChartType }.coerceAtLeast(0),
            typeface = fa,
            textSizeSp = 14f,
            tabHeightDp = 30,
            fillWidth = false,
            tabWidthDp = 40,
            boldSelected = false
        ) { idx ->
            val current = viewModel.customChartConfig.value ?: return@setTabs
            val effective = if (!isOverview && current.dimension == StatsDimension.CARD) {
                current.copy(dimension = StatsDimension.DATE)
            } else current
            val picked = chartTypeOptions.getOrNull(idx)?.first ?: return@setTabs
            if (effective.isChartTypeAvailable(picked)) {
                viewModel.setCustomChartConfig(effective.copy(chartType = picked))
            }
        }
    }

    /** 下拉选择：与反馈表单城市选择框同款候选列表（白色圆角外壳 + 48dp 行），宽度对齐选择框 */
    private fun <T> showPicker(anchor: View, options: List<Pair<T, Int>>, selected: T, onPick: (T) -> Unit) {
        val popup = ListPopupWindow(requireContext())
        popup.anchorView = anchor
        popup.width = anchor.width
        popup.verticalOffset = dpToPx(6)
        popup.isModal = true
        popup.setBackgroundDrawable(ContextCompat.getDrawable(requireContext(), R.drawable.bg_dropdown_popup))
        popup.setAdapter(DropdownChoiceAdapter(requireContext(), options, label = { getString(it.second) }, keys = null))
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            if (options[position].first != selected) onPick(options[position].first)
        }
        popup.show()
    }

    private fun bindCustomOptions(config: CustomChartConfig, animate: Boolean = true) {
        val effectiveConfig = if (!isOverview && config.dimension == StatsDimension.CARD) {
            config.copy(dimension = StatsDimension.DATE)
        } else config
        val card = binding.cardCustom
        card.tvDimension.text = dimensionLabel(effectiveConfig.dimension)
        card.tvMetric.text = metricLabel(effectiveConfig.metric)
        card.chartTypeGroup.setAccentColor(accentColor)
        card.chartTypeGroup.updateEnabled(
            chartTypeOptions.map { (type, _, _) -> effectiveConfig.isChartTypeAvailable(type) }
        )
        val idx = chartTypeOptions.indexOfFirst { it.first == effectiveConfig.effectiveChartType }.coerceAtLeast(0)
        card.chartTypeGroup.selectIndex(idx, animate = animate)
    }

    private fun bindCustomChart(data: CustomChartData) {
        val card = binding.cardCustom
        val config = data.config
        val type = config.effectiveChartType
        val empty = data.totals.isEmpty
        card.tvScoreLabel.text = metricLabel(config.metric)
        card.tvScoreValue.text = metricText(data, config.metric, data.total)
        card.customEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        val axis = type == StatsChartType.LINE || type == StatsChartType.COLUMN
        card.axisChart.visibility = if (!empty && axis) View.VISIBLE else View.GONE
        card.donutRow.visibility = if (!empty && type == StatsChartType.DONUT) View.VISIBLE else View.GONE
        card.barList.visibility = if (!empty && type == StatsChartType.BAR) View.VISIBLE else View.GONE

        val labeler = CustomChartLabeler(data)
        bindDataTable(data, labeler)
        if (empty) return
        when (type) {
            StatsChartType.LINE, StatsChartType.COLUMN -> card.axisChart.setData(
                data.items.map {
                    AxisChartView.Point(it.value, labeler.short(it), labeler.full(it) + "  " + metricText(data, config.metric, it.value))
                },
                if (type == StatsChartType.LINE) AxisChartView.Style.LINE else AxisChartView.Style.COLUMN,
                accentColor
            ) { axisText(data, it) }
            StatsChartType.DONUT -> {
                val slices = data.items.filter { it.value > 0 }
                card.donutChart.setSegments(
                    slices.map { CategorySpending(it.key, it.value, it.percent, it.color, data.currency) },
                    metricText(data, config.metric, data.total),
                    metricLabel(config.metric),
                    // 点选扇区时中心显示：名称 / 数值 + 占比
                    slices.map {
                        val share = if (it.percent > 0) " " + String.format("%.1f%%", it.percent * 100) else ""
                        labeler.full(it) to metricText(data, config.metric, it.value) + share
                    }
                )
            }
            StatsChartType.BAR -> {
                card.barList.removeAllViews()
                data.items.forEachIndexed { index, item ->
                    card.barList.addView(rankBlock(
                        index, customNameViews(item, config.dimension, labeler),
                        metricText(data, config.metric, item.value), item.barPercent, accentColor
                    ))
                }
            }
        }
    }

    /**
     * 数据表（GA 风格）：表头 = 维度名 + 三个指标（点击切换图表指标，当前指标着主题色并带排序图标）；
     * 合计行；分组行显示三个指标，当前指标下附占合计百分比；超过 10 行折叠。
     * 环形图时行首圆点与图表颜色对应。
     */
    private fun bindDataTable(data: CustomChartData, labeler: CustomChartLabeler) {
        val table = binding.cardCustom.dataTable
        table.removeAllViews()
        if (data.totals.isEmpty) {
            table.visibility = View.GONE
            return
        }
        table.visibility = View.VISIBLE
        val config = data.config
        val columns = listOf(StatsMetric.RIDES, StatsMetric.SPENDING, StatsMetric.AVG_FARE)
        val showDots = config.effectiveChartType == StatsChartType.DONUT

        // 表头：同数据库查询结果表头（FILL 底、medium 字重、灰字），圆角行
        table.addView(tableRow(
            nameView = tableText(dimensionLabel(config.dimension), 11f, Palette.INK_3, bold = true),
            cells = columns.map { m ->
                val active = m == config.metric
                tableText(metricLabel(m), 11f, if (active) accentColor else Palette.INK_3, bold = true, end = true).apply {
                    if (active) faTypeface?.let { fa ->
                        text = SpannableString("${metricLabel(m)} ").apply { // fa-sort-down
                            setSpan(IconFontSpan(fa), length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                    // 窄屏表头可折成两行，不截断
                    isSingleLine = false
                    maxLines = 2
                    if (!active) setOnClickListener { viewModel.setCustomChartConfig(config.copy(metric = m)) }
                }
            },
            verticalPad = 9
        ).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(10).toFloat()
                setColor(Palette.FILL)
            }
        })

        // 合计行
        table.addView(tableRow(
            nameView = tableText(getString(R.string.stats_custom_table_total), 13f, Palette.INK, bold = true),
            cells = columns.map { m -> tableText(metricText(data, m, data.totals.of(m)), 12f, Palette.INK, bold = true, end = true) },
            verticalPad = 11
        ))

        val rows = data.tableItems
        val visible = if (tableExpanded) rows else rows.take(tableCollapsedRows)
        visible.forEach { item ->
            table.addView(tableDivider())
            val name = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (showDots) name.addView(View(requireContext()).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(item.color)
                }
            }, LinearLayout.LayoutParams(dpToPx(8), dpToPx(8)).apply { marginEnd = dpToPx(6) })
            name.addView(tableText(labeler.full(item), 13f, Palette.INK).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            table.addView(tableRow(
                nameView = name,
                cells = columns.map { m ->
                    val value = item.metrics.of(m)
                    val text = metricText(data, m, value)
                    val total = data.totals.of(m)
                    // 当前指标（可相加）下附占合计百分比，如 GA 的 "(12.3%)"
                    if (m == config.metric && m != StatsMetric.AVG_FARE && total > 0) {
                        LinearLayout(requireContext()).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.END
                            addView(tableText(text, 12f, Palette.INK, end = true))
                            addView(tableText(String.format("%.1f%%", value / total * 100), 10f, Palette.INK_3, end = true))
                        }
                    } else {
                        tableText(text, 12f, Palette.INK_2, end = true)
                    }
                },
                verticalPad = 10
            ))
        }

        if (rows.size > tableCollapsedRows) {
            table.addView(tableDivider())
            table.addView(tableText(
                if (tableExpanded) getString(R.string.stats_custom_show_less)
                else getString(R.string.stats_custom_show_all, rows.size),
                13f, accentColor, bold = true
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dpToPx(12), 0, dpToPx(4))
                setOnClickListener {
                    tableExpanded = !tableExpanded
                    viewModel.customChart.value?.let { bindDataTable(it, CustomChartLabeler(it)) }
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    /** 表格行：按比例分宽（名称列 1.4 份，三个指标列各 1 份右对齐），窄屏（~360dp）下名称列也不被挤没 */
    private fun tableRow(nameView: View, cells: List<View>, verticalPad: Int): LinearLayout =
        LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(verticalPad), dpToPx(8), dpToPx(verticalPad))
            addView(nameView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
            cells.forEach { cell ->
                addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dpToPx(4) })
            }
        }

    private fun tableText(text: String, size: Float, color: Int, bold: Boolean = false, end: Boolean = false): TextView =
        TextView(requireContext()).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            if (end) {
                gravity = Gravity.END
                setSingleLine(true)
            }
        }

    private fun tableDivider(): View = View(requireContext()).apply {
        setBackgroundColor(Palette.LINE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(1))
    }

    /** 条形图名称：线路/车站沿用排行的城市药丸 + 线路色药丸，其余为纯文本 */
    private fun customNameViews(item: CustomChartItem, dimension: StatsDimension, labeler: CustomChartLabeler): List<View> {
        if (item.key == CustomChartItem.OTHER_KEY) return listOf(rankNameView(labeler.full(item)))
        return when (dimension) {
            StatsDimension.LINE -> buildLinePills(LineStat(item.key, 0, 0f, item.cityName, item.lineColor))
            StatsDimension.STATION -> buildStationViews(StationStat(item.key, 0, 0f, item.cityName))
            else -> listOf(rankNameView(labeler.full(item)).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
    }

    /** 指标数值：次数为整数，金额保留两位 */
    private fun metricText(data: CustomChartData, metric: StatsMetric, value: Double): String =
        if (metric == StatsMetric.RIDES) value.roundToInt().toString()
        else "${data.currency}${String.format("%.2f", value)}"

    /** 坐标轴刻度：去掉多余小数，金额 ≥1000 用 k */
    private fun axisText(data: CustomChartData, value: Double): String {
        val prefix = if (data.config.metric == StatsMetric.RIDES) "" else data.currency
        val (v, suffix) = if (value >= 1000) value / 1000 to "k" else value to ""
        return prefix + String.format("%.2f", v).trimEnd('0').trimEnd('.') + suffix
    }

    /** 自定义图表分组键 → 当前界面语言的显示名（数据键保持中文/数字，显示时翻译） */
    private inner class CustomChartLabeler(data: CustomChartData) {
        private val dimension = data.config.dimension
        private val multiCity = data.tableItems.map { it.cityName }.filter { it.isNotBlank() }.distinct().size > 1
        private val multiYear = dimension == StatsDimension.MONTH &&
            data.items.map { it.key.take(4) }.distinct().size > 1
        private val locale = AppLanguage.locale()

        /** 表格/气泡/条形图用的完整名 */
        fun full(item: CustomChartItem): String = when {
            item.key == CustomChartItem.OTHER_KEY -> getString(R.string.stats_custom_other)
            dimension == StatsDimension.CARD -> item.displayName.ifEmpty { item.key }
            dimension == StatsDimension.HOUR -> "${item.key.padStart(2, '0')}:00"
            dimension == StatsDimension.DATE || dimension == StatsDimension.MONTH -> item.key
            dimension == StatsDimension.LINE || dimension == StatsDimension.STATION -> {
                val name = if (dimension == StatsDimension.STATION) TransitLabels.station(item.key) else item.key
                if (multiCity && item.cityName.isNotBlank()) "${TransitLabels.city(item.cityName)} $name" else name
            }
            else -> short(item)
        }

        /** 坐标轴标签用的短名 */
        fun short(item: CustomChartItem): String {
            if (item.key == CustomChartItem.OTHER_KEY) return getString(R.string.stats_custom_other)
            return when (dimension) {
                StatsDimension.CARD -> item.displayName.ifEmpty { item.key }
                StatsDimension.TYPE -> TransitLabels.type(item.key)
                StatsDimension.CITY ->
                    if (item.key.isBlank()) getString(R.string.unknown) else TransitLabels.city(item.key)
                StatsDimension.LINE -> item.key
                StatsDimension.STATION -> TransitLabels.station(item.key)
                StatsDimension.WEEKDAY -> {
                    val cal = Calendar.getInstance().apply {
                        set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                        add(Calendar.DAY_OF_YEAR, item.key.toIntOrNull() ?: 0)
                    }
                    SimpleDateFormat("EEE", locale).format(cal.time)
                }
                StatsDimension.HOUR -> item.key.padStart(2, '0')
                StatsDimension.MONTH -> if (multiYear) item.key else {
                    val cal = Calendar.getInstance().apply {
                        set(Calendar.DAY_OF_MONTH, 1)
                        set(Calendar.MONTH, (item.key.substring(5, 7).toIntOrNull() ?: 1) - 1)
                    }
                    SimpleDateFormat("MMM", locale).format(cal.time)
                }
                StatsDimension.DATE -> item.key.substring(5)
            }
        }
    }

    private var lastRangeText: String? = null

    private fun pillDrawable(color: Int) = GradientDrawable().apply {
        cornerRadius = dpToPx(999).toFloat()
        setColor(color)
    }

    private fun animateChevron(chevron: View?, open: Boolean) {
        chevron?.animate()?.rotation(if (open) 180f else 0f)?.setDuration(180L)?.start()
    }

    private fun animateRangeText(next: String) {
        val tv = binding.tvPeriodRange
        if (lastRangeText == next) return
        val shouldAnimate = lastRangeText != null
        lastRangeText = next
        if (!shouldAnimate) {
            tv.animate().cancel()
            tv.alpha = 1f
            tv.text = next
            return
        }
        tv.animate().cancel()
        tv.alpha = 0f
        tv.text = next
        tv.animate().alpha(1f).setDuration(130L).start()
    }

    private fun bindCurrencyChips() {
        val currencies = viewModel.statsCurrencies.value.orEmpty()
        val hasMulti = currencies.size > 1
        binding.currencyDropdown.visibility = if (hasMulti) View.VISIBLE else View.GONE
        if (!hasMulti) {
            currencyPopup?.dismiss()
            return
        }
        val selected = viewModel.statsCurrency.value ?: currencies.first()
        binding.tvCurrencyLabel.text = selected.trim()
    }

    private fun showCurrencyDropdown() {
        val anchor = _binding?.currencyDropdown ?: return
        val ctx = requireContext()
        val currencies = viewModel.statsCurrencies.value.orEmpty()
        if (currencies.size <= 1) return
        currencyPopup?.dismiss()

        val selected = viewModel.statsCurrency.value ?: currencies.first()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
        }
        val activeBgColor = ColorUtils.blendARGB(Palette.SURFACE, accentColor, 0.12f)
        var popupRef: PopupWindow? = null

        currencies.forEach { currency ->
            val active = currency == selected
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpToPx(40)
                setPadding(dpToPx(12), dpToPx(6), dpToPx(12), dpToPx(6))
                background = GradientDrawable().apply {
                    cornerRadius = dpToPx(10).toFloat()
                    setColor(if (active) activeBgColor else Color.TRANSPARENT)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    popupRef?.dismiss()
                    if (!active) viewModel.setStatsCurrency(currency)
                }
                addView(TextView(ctx).apply {
                    text = currency.trim()
                    textSize = 14f
                    setTextColor(if (active) accentColor else Palette.INK)
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (active) {
                    addView(TextView(ctx).apply {
                        text = "\uF00C" // fa-check
                        typeface = faTypeface
                        textSize = 11f
                        setTextColor(accentColor)
                    })
                }
            }
            container.addView(row)
        }

        val popupWidth = maxOf(anchor.width, dpToPx(104))
        val popup = PopupWindow(container, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ContextCompat.getDrawable(ctx, R.drawable.bg_dropdown_popup))
            elevation = dpToPx(8).toFloat()
            isOutsideTouchable = true
            setOnDismissListener {
                animateChevron(_binding?.iconCurrencyChevron, open = false)
                if (currencyPopup === this) currencyPopup = null
            }
        }
        popupRef = popup
        currencyPopup = popup
        animateChevron(binding.iconCurrencyChevron, open = true)
        container.keepTouchFeedback()
        popup.showAsDropDown(anchor, anchor.width - popupWidth, dpToPx(6))
    }

    private val currentPeriod: String
        get() = viewModel.statsPeriod.value ?: StatsPeriods.WEEK

    private val periodOrder = listOf(
        StatsPeriods.WEEK to R.string.period_week,
        StatsPeriods.MONTH to R.string.period_month,
        StatsPeriods.YEAR to R.string.period_year,
        StatsPeriods.ALL to R.string.stats_all_time,
        StatsPeriods.CUSTOM to R.string.period_custom
    )

    private fun setupPeriodControls() {
        binding.periodDropdown.setOnClickListener { showPeriodDropdown() }
        binding.dateRangeClickArea.setOnClickListener {
            showCustomRangeDialog(prefillFromCurrentWindow = currentPeriod != StatsPeriods.CUSTOM)
        }
        updateAccentPills()
        updatePeriodControls()
    }

    private fun showPeriodDropdown() {
        val anchor = _binding?.periodDropdown ?: return
        val ctx = requireContext()
        periodPopup?.dismiss()

        val activePeriod = currentPeriod
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
        }
        val activeBgColor = ColorUtils.blendARGB(Palette.SURFACE, accentColor, 0.12f)
        var popupRef: PopupWindow? = null

        periodOrder.forEach { (period, res) ->
            val active = period == activePeriod
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpToPx(42)
                setPadding(dpToPx(12), dpToPx(6), dpToPx(12), dpToPx(6))
                background = GradientDrawable().apply {
                    cornerRadius = dpToPx(10).toFloat()
                    setColor(if (active) activeBgColor else Color.TRANSPARENT)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    popupRef?.dismiss()
                    if (period == StatsPeriods.CUSTOM) {
                        val (start, end) = viewModel.customRange.value ?: ("" to "")
                        if (activePeriod == StatsPeriods.CUSTOM || start.isEmpty() || end.isEmpty()) {
                            showCustomRangeDialog(prefillFromCurrentWindow = activePeriod != StatsPeriods.CUSTOM)
                        } else {
                            viewModel.setStatsPeriod(StatsPeriods.CUSTOM)
                        }
                    } else if (!active) {
                        viewModel.setStatsPeriod(period)
                    }
                }
                addView(TextView(ctx).apply {
                    setText(res)
                    textSize = 14f
                    setTextColor(if (active) accentColor else Palette.INK)
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (active) {
                    addView(TextView(ctx).apply {
                        text = "\uF00C" // fa-check
                        typeface = faTypeface
                        textSize = 11f
                        setTextColor(accentColor)
                    })
                }
            }
            container.addView(row)
        }

        val popupWidth = maxOf(anchor.width, dpToPx(152))
        val popup = PopupWindow(container, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ContextCompat.getDrawable(ctx, R.drawable.bg_dropdown_popup))
            elevation = dpToPx(8).toFloat()
            isOutsideTouchable = true
            setOnDismissListener {
                animateChevron(_binding?.iconPeriodChevron, open = false)
                if (periodPopup === this) periodPopup = null
            }
        }
        popupRef = popup
        periodPopup = popup
        animateChevron(binding.iconPeriodChevron, open = true)
        container.keepTouchFeedback()
        popup.showAsDropDown(anchor, 0, dpToPx(6))
    }

    private fun updateAccentPills() {
        val bgColor = ColorUtils.blendARGB(Palette.SURFACE, accentColor, 0.12f)
        binding.cardBadge.background = pillDrawable(bgColor)
        binding.periodDropdown.background = pillDrawable(bgColor)
    }

    private fun updatePeriodControls() {
        val period = currentPeriod
        val labelRes = periodOrder.firstOrNull { it.first == period }?.second ?: R.string.period_week
        binding.tvPeriodLabel.setText(labelRes)

        val isNavigable = period == StatsPeriods.WEEK ||
            period == StatsPeriods.MONTH ||
            period == StatsPeriods.YEAR
        val isCustom = period == StatsPeriods.CUSTOM
        binding.btnPrevPeriod.visibility = if (isNavigable) View.VISIBLE else View.GONE
        binding.btnNextPeriod.visibility = if (isNavigable) View.VISIBLE else View.GONE
        binding.btnBackCurrent.visibility =
            if (isNavigable && (viewModel.periodOffset.value ?: 0) != 0) View.VISIBLE else View.GONE
        binding.iconDateEdit.visibility = if (isCustom) View.VISIBLE else View.GONE
    }

    /** 弹出日期范围弹窗（主题色跟随卡片），确定后实时重算统计 */
    private fun showCustomRangeDialog(prefillFromCurrentWindow: Boolean = false) {
        val (prefillStart, prefillEnd) = if (prefillFromCurrentWindow) {
            viewModel.currentDisplayedDateRange()
        } else {
            viewModel.customRange.value ?: ("" to "")
        }
        val bounds = viewModel.selectedCardDateBounds()
        DateRangeDialog.show(
            context = requireContext(),
            accentColor = accentColor,
            initialStart = prefillStart.ifEmpty { null },
            initialEnd = prefillEnd.ifEmpty { null },
            minDataDate = bounds?.first,
            maxDataDate = bounds?.second
        ) { start, end ->
            viewModel.setCustomRange(start, end)
        }
    }

    private fun bindBarChart(data: List<DailySpending>) {
        val trendBinding = binding.cardTrend
        val container = trendBinding.chartContainer
        val grid = trendBinding.chartGrid
        container.removeAllViews()
        trendData = data
        trendSelected = -1
        trendPopupHide()
        val bars = mutableListOf<Pair<View, Int>>()
        // 图表区可用高 180-20(padTop)-4(padBottom)=156，减去 value(13)+label(14)，
        // 最高柱占 129dp 正好顶满图表区，"归一化到视图 max"才直观
        val maxHeight = 129
        // 满高对应的金额：由任一非零柱反推（ViewModel 的 max 可能取自窗口外日期），
        // 网格虚线按同一比例画，基线 = 底部 padding(4) + 标签(14)
        val scaleMax = data.firstOrNull { it.barHeightPercent > 0f }
            ?.let { it.amountYuan / it.barHeightPercent } ?: 0.0
        grid.setScale(scaleMax, data.firstOrNull()?.currency ?: "", dpToPx(maxHeight), dpToPx(18))
        container.setPaddingRelative(grid.gutterWidth, container.paddingTop, 0, container.paddingBottom)
        if (data.isEmpty()) return

        // 柱子很多时（如整月 30+ 根）不显示每根柱子的金额文字，避免拥挤
        val showValues = data.size <= 12
        for (d in data) {
            // 单列：金额文字(固定高) + 圆角柱 + 底部标签(固定高)，整体贴底，
            // value/label 固定高度保证所有列同构，柱子底部严格对齐
            val col = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                // 等宽列：宽度用 0dp + weight=1f 平分图表区，高度铺满
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
                )
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }

            val value = TextView(requireContext()).apply {
                text = if (showValues) d.amountLabel() else ""
                setTextColor(Palette.INK_2)
                // 窄列放不下金额（年视图每列 ~25dp），调小并强制单行，避免被裁
                textSize = 6f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setSingleLine(true)
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dpToPx(13)
                )
            }

            // 颜色随相对最大值的比例从淡主题色渐变到深主题色，今天的柱固定深主题色
            val lightAccent = ColorUtils.blendARGB(Palette.SURFACE, accentColor, 0.55f)
            val barColor = if (d.isToday) accentColor
                else ColorUtils.blendARGB(lightAccent, accentColor, d.barHeightPercent.coerceIn(0f, 1f))
            val barMargin = dpToPx(if (data.size > 31) 1 else 2)
            val topRadius = dpToPx(4).toFloat()
            val hasStack = isOverview && d.cardBreakdown.isNotEmpty() && d.amountYuan > 0.0
            val bar = View(requireContext()).apply {
                // 柱体左右留边距，柱子之间产生空隙（标签仍全宽均匀分布）
                // maxHeight 是 dp 值，必须转成 px，否则高密度屏上柱子只有几成高
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (d.barHeightPercent * dpToPx(maxHeight)).toInt().coerceAtLeast(2)
                ).apply {
                    marginStart = barMargin
                    marginEnd = barMargin
                }
                // 顶部圆角，底部直角；总览模式按卡片消费金额堆叠着色
                background = if (hasStack) {
                    StackedBarDrawable(
                        segments = d.cardBreakdown.map { it.color to (it.amountYuan / d.amountYuan).toFloat() },
                        topRadiusPx = topRadius
                    )
                } else {
                    GradientDrawable().apply {
                        cornerRadii = floatArrayOf(topRadius, topRadius, topRadius, topRadius, 0f, 0f, 0f, 0f)
                        setColor(barColor)
                    }
                }
            }

            // 稠密视图（整月 30+ 列）每列很窄，"14号" 三字符放不下被裁，去掉"号"只显示数字
            val displayLabel = if (data.size > 15) d.compactLabel else d.dayLabel
            val label = TextView(requireContext()).apply {
                text = displayLabel
                setTextColor(Palette.INK_3)
                textSize = if (data.size > 15) 7f else 8f
                gravity = Gravity.CENTER
                // 横排不换行，窄列下也不会折行显示
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dpToPx(14)
                )
            }

            bars += bar to barColor
            col.addView(value)
            col.addView(bar)
            col.addView(label)
            container.addView(col)
        }
        trendBars = bars

        // 交互与自定义图表 AxisChartView 一致：轻点选中（再点同一根取消）、横向拖动连续选中；
        // 选中柱保持原色、其余柱淡化，竖向参考线 + 顶部气泡显示日期与金额。
        // 手势按方向分流：纵向拖动交给页面滚动；横向拖动锁定图表、选中跟随手指。
        // DOWN 时不禁止父级拦截，纵向位移超过 touchSlop 时 ScrollView 自行接管（本视图收到 CANCEL）；
        // 横向位移先超过 touchSlop 时再禁止拦截，之后的纵向抖动不会滚动页面。
        val touchSlop = android.view.ViewConfiguration.get(requireContext()).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var scrubbing = false
        fun selectAt(x: Float, toggle: Boolean) {
            val idx = columnIndexAt(x, container)
            if (idx in data.indices) selectTrendBar(idx, toggle)
        }
        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    scrubbing = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scrubbing) {
                        val dx = kotlin.math.abs(event.x - downX)
                        val dy = kotlin.math.abs(event.y - downY)
                        if (dx > touchSlop && dx > dy) {
                            scrubbing = true
                            container.parent.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    if (scrubbing) selectAt(event.x, toggle = false)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    // 未进入横向拖动 = 轻点（纵向拖动早已被 ScrollView 接管，走不到这里）
                    if (!scrubbing) selectAt(event.x, toggle = true)
                    container.parent.requestDisallowInterceptTouchEvent(false)
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    // 被 ScrollView 接管（纵向滚动）：不改变选中
                    container.parent.requestDisallowInterceptTouchEvent(false)
                    scrubbing = false
                    true
                }
                else -> true
            }
        }
    }

    /** 选中第 [index] 根柱（-1 取消）；[toggle] 时再点已选中的柱即取消 */
    private fun selectTrendBar(index: Int, toggle: Boolean) {
        val next = if (toggle && index == trendSelected) -1 else index
        if (next == trendSelected) return
        trendSelected = next
        trendBars.forEachIndexed { i, (bar, color) ->
            val dim = next >= 0 && i != next
            when (val bg = bar.background) {
                is StackedBarDrawable -> bg.dimmed = dim
                is GradientDrawable -> bg.setColor(
                    if (!dim) color else ColorUtils.blendARGB(Palette.SURFACE, color, 0.35f)
                )
            }
        }
        val d = trendData.getOrNull(next)
        if (d == null) trendPopupHide() else showPopupFor(d, binding.cardTrend.chartContainer.getChildAt(next))
    }

    private fun trendPopupHide() {
        binding.cardTrend.chartPopup.visibility = View.GONE
        binding.cardTrend.chartGrid.setGuide(-1f, 0f, 0)
    }

    private fun showPopupFor(d: DailySpending, col: View) {
        val trend = binding.cardTrend
        val popup = trend.chartPopup
        val grid = trend.chartGrid
        popup.text = buildPopupText(d)
        popup.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val popupW = popup.measuredWidth
        val popupH = popup.measuredHeight
        // popup 挂在 trendRoot 上，用窗口坐标把柱中心换算成相对 trendRoot / 网格的位置
        val colLoc = IntArray(2)
        val rootLoc = IntArray(2)
        val gridLoc = IntArray(2)
        col.getLocationInWindow(colLoc)
        trend.root.getLocationInWindow(rootLoc)
        grid.getLocationInWindow(gridLoc)
        val centerX = colLoc[0] + col.width / 2
        // 气泡贴图表区顶部，水平居中于柱，不超出图表区左右边界
        val minX = gridLoc[0] - rootLoc[0]
        val px = (centerX - rootLoc[0] - popupW / 2).coerceIn(minX, (minX + grid.width - popupW).coerceAtLeast(minX))
        (popup.layoutParams as FrameLayout.LayoutParams).apply {
            this.leftMargin = px
            this.topMargin = gridLoc[1] - rootLoc[1]
        }
        if (popup.visibility != View.VISIBLE) popup.visibility = View.VISIBLE
        grid.setGuide(
            (centerX - gridLoc[0]).toFloat(),
            (popupH + dpToPx(2)).toFloat(),
            ColorUtils.setAlphaComponent(accentColor, 0x80)
        )
    }

    /** 手指横向位置落在第几列（按列左边界判断） */
    private fun columnIndexAt(x: Float, container: LinearLayout): Int {
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (x >= child.left && x < child.right) return i
        }
        return -1
    }

    /** 气泡文字：淡色小字标签（月份 / 日期）+ 粗体金额；总览模式附加按卡片分色的明细 */
    private fun buildPopupText(d: DailySpending): CharSequence {
        val amount = d.amountLabel()
        // 年视图/跨年自定义/全部时间优先使用 popupTitle，其余显示完整日期
        val title = when {
            d.popupTitle.isNotEmpty() -> d.popupTitle
            d.isMonth -> d.dayLabel
            d.date.isNotEmpty() -> d.date.split("-").let { "${it[0]}.${it[1].toInt()}.${it[2].toInt()}" }
            else -> ""
        }
        if (!isOverview || d.cardBreakdown.isEmpty()) return bubbleText(title, amount)

        val sb = SpannableStringBuilder()
        if (title.isNotEmpty()) {
            sb.append(title)
            sb.setSpan(ForegroundColorSpan(0xB3FFFFFF.toInt()), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(AbsoluteSizeSpan(10, true), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("\n")
        }
        val amtStart = sb.length
        sb.append(amount)
        sb.setSpan(StyleSpan(Typeface.BOLD), amtStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        val ranked = d.cardBreakdown.sortedByDescending { it.amountYuan }
        val shown = ranked.take(4)
        for (seg in shown) {
            sb.append("\n")
            val dotStart = sb.length
            sb.append("●")
            sb.setSpan(ForegroundColorSpan(seg.color), dotStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val lineStart = sb.length
            val segAmt = d.currency + String.format("%.2f", seg.amountYuan).trimEnd('0').trimEnd('.')
            sb.append(" ${seg.label}  $segAmt")
            sb.setSpan(AbsoluteSizeSpan(10, true), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(0xD9FFFFFF.toInt()), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (ranked.size > shown.size) {
            sb.append("\n")
            val moreStart = sb.length
            sb.append(getString(R.string.stats_popup_more_cards, ranked.size - shown.size))
            sb.setSpan(AbsoluteSizeSpan(10, true), moreStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(0x99FFFFFF.toInt()), moreStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun bubbleText(title: String, value: String): CharSequence {
        val text = if (title.isEmpty()) value else "$title\n$value"
        return SpannableString(text).apply {
            if (title.isNotEmpty()) {
                setSpan(ForegroundColorSpan(0xB3FFFFFF.toInt()), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(AbsoluteSizeSpan(10, true), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            setSpan(StyleSpan(Typeface.BOLD), text.length - value.length, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /**
     * 环形图卡片：总览模式支持点按/滑动扇区或点按图例行展开各卡片占比面板；
     * 单卡模式支持点按/滑动扇区弹出名称/金额/占比气泡。
     */
    private fun applyDonutCardLayout(
        chartRow: LinearLayout,
        donut: DonutChartView,
        legend: LinearLayout,
        itemCount: Int
    ): Int {
        val stacked = shouldStackDonutChartVertically(itemCount)
        val fallbackRowW = resources.displayMetrics.widthPixels - dpToPx(72)
        val rowW = chartRow.width.takeIf { it > 0 } ?: fallbackRowW
        return if (stacked) {
            chartRow.orientation = LinearLayout.VERTICAL
            chartRow.gravity = Gravity.CENTER_HORIZONTAL
            donut.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(148)
            )
            legend.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            legend.setPaddingRelative(0, dpToPx(12), 0, 0)
            rowW.coerceAtLeast(dpToPx(80))
        } else {
            chartRow.orientation = LinearLayout.HORIZONTAL
            chartRow.gravity = Gravity.CENTER_VERTICAL
            donut.layoutParams = LinearLayout.LayoutParams(dpToPx(132), dpToPx(132))
            legend.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            legend.setPaddingRelative(dpToPx(12), 0, 0, 0)
            (rowW - dpToPx(132 + 12)).coerceAtLeast(dpToPx(80))
        }
    }

    private fun bindInteractiveDonutCard(
        chartRow: LinearLayout,
        donut: DonutChartView,
        legend: LinearLayout,
        breakdownHint: TextView,
        breakdownSection: LinearLayout,
        breakdownDot: View,
        breakdownTitle: TextView,
        breakdownTotal: TextView,
        breakdownBar: ProportionBarView,
        breakdownLegend: FlowLayout,
        items: List<CategorySpending>,
        label: (String) -> String
    ) {
        val total = items.sumOf { it.amountYuan }
        val currency = items.firstOrNull()?.currency ?: viewModel.statsCurrency.value ?: "¥"
        val legendWidthPx = applyDonutCardLayout(chartRow, donut, legend, items.size)
        val hasBreakdown = isOverview && items.any { it.cardBreakdown.isNotEmpty() }
        val rowViews = mutableListOf<LinearLayout>()
        var selectedIdx = -1

        fun renderBreakdownPanel() {
            rowViews.forEachIndexed { i, row ->
                (row.background as? GradientDrawable)?.setColor(
                    if (i == selectedIdx) Palette.FILL else Color.TRANSPARENT
                )
            }
            if (!hasBreakdown) {
                breakdownHint.visibility = View.GONE
                breakdownSection.visibility = View.GONE
                return
            }
            val item = items.getOrNull(selectedIdx)
            if (item == null || item.cardBreakdown.isEmpty()) {
                breakdownHint.visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
                breakdownSection.visibility = View.GONE
                return
            }
            breakdownHint.visibility = View.GONE
            breakdownSection.visibility = View.VISIBLE
            breakdownDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(item.color)
            }
            breakdownTitle.text = MetaText.withDim(label(item.name), getString(R.string.stats_breakdown_by_card))
            breakdownTotal.text = "${item.currency}${String.format("%.2f", item.amountYuan)}"
            val itemTotal = item.amountYuan.coerceAtLeast(1e-6)
            breakdownBar.setSegments(item.cardBreakdown.map { it.color to (it.amountYuan / itemTotal).toFloat() })
            breakdownLegend.removeAllViews()
            item.cardBreakdown.forEach { seg ->
                val pct = ((seg.amountYuan / itemTotal) * 100.0).roundToInt()
                val amountStr = "${item.currency}${String.format("%.2f", seg.amountYuan)}"
                breakdownLegend.addView(breakdownChip(seg.color, "${seg.label}  $amountStr ($pct%)"))
            }
        }

        val details = items.map { item ->
            label(item.name) to "${item.currency}${String.format("%.2f", item.amountYuan)} ${String.format("%.1f%%", item.percent * 100)}"
        }
        donut.setSegments(
            segments = items,
            totalText = "$currency${String.format("%.2f", total)}",
            details = if (hasBreakdown) null else details,
            onSelect = { idx ->
                selectedIdx = idx
                renderBreakdownPanel()
            }
        )

        bindSpendingLegend(
            container = legend,
            items = items,
            legendWidthPx = legendWidthPx,
            label = label,
            outRows = rowViews,
            onRowClick = { idx ->
                val next = if (selectedIdx == idx) -1 else idx
                selectedIdx = next
                donut.selectSegment(next)
                renderBreakdownPanel()
            }
        )
        renderBreakdownPanel()
    }

    private fun breakdownChip(color: Int, text: String): LinearLayout = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(View(requireContext()).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
        }, LinearLayout.LayoutParams(dpToPx(8), dpToPx(8)).apply {
            marginEnd = dpToPx(5)
        })
        addView(TextView(requireContext()).apply {
            this.text = text
            textSize = 11f
            setTextColor(Palette.INK_2)
            maxLines = 1
        })
        layoutParams = ViewGroup.MarginLayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dpToPx(12)
            bottomMargin = dpToPx(4)
        }
    }

    private fun bindSpendingLegend(
        container: LinearLayout,
        items: List<CategorySpending>,
        legendWidthPx: Int,
        label: (String) -> String,
        outRows: MutableList<LinearLayout>? = null,
        onRowClick: ((Int) -> Unit)? = null
    ) {
        container.removeAllViews()
        outRows?.clear()
        if (items.isEmpty()) {
            val emptyView = TextView(requireContext()).apply {
                setText(R.string.stats_empty_spending)
                setTextColor(Palette.INK_3)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(0, dpToPx(16), 0, dpToPx(16))
            }
            container.addView(emptyView)
            return
        }

        val mediumTf = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = spToPx(13f)
            typeface = Typeface.DEFAULT
        }
        val amountPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = spToPx(13f)
            typeface = mediumTf
        }
        val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = spToPx(11.5f)
            typeface = Typeface.DEFAULT
        }
        val prepared = items.map { item ->
            val nameText = label(item.name)
            val amountText = "${item.currency}${String.format("%.2f", item.amountYuan)}"
            val pctText = formatSharePercent(item.percent)
            Triple(nameText, amountText, pctText)
        }
        val rawWidths = prepared.map { (n, a, p) ->
            Triple(namePaint.measureText(n), amountPaint.measureText(a), pctPaint.measureText(p))
        }
        val maxPctW = rawWidths.maxOfOrNull { it.third } ?: 0f
        val measuredRows = rawWidths.map { (n, a, _) -> Triple(n, a, maxPctW) }
        val availableTextW = (legendWidthPx - dpToPx(12 + 16)).coerceAtLeast(dpToPx(40)).toFloat()
        val stacked = shouldWrapDonutLegendRows(
            rowWidthsPx = measuredRows,
            availableTextWidthPx = availableTextW,
            minNameValueGapPx = dpToPx(10).toFloat(),
            amountPercentGapPx = dpToPx(6).toFloat()
        )
        val pctMinWidth = ceil(maxPctW).toInt()

        items.forEachIndexed { index, item ->
            val (nameText, amountText, pctText) = prepared[index]
            val dot = View(requireContext()).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(item.color)
                }
                layoutParams = LinearLayout.LayoutParams(dpToPx(8), dpToPx(8)).apply {
                    marginEnd = dpToPx(8)
                }
            }

            val row = LinearLayout(requireContext()).apply {
                setPadding(dpToPx(6), dpToPx(5), dpToPx(6), dpToPx(5))
                background = GradientDrawable().apply {
                    cornerRadius = dpToPx(8).toFloat()
                    setColor(Color.TRANSPARENT)
                }
                if (onRowClick != null) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onRowClick(index) }
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (index > 0) topMargin = dpToPx(if (stacked) 4 else 2)
                }
            }

            if (stacked) {
                row.orientation = LinearLayout.VERTICAL
                val topLine = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val name = TextView(requireContext()).apply {
                    text = nameText
                    textSize = 13f
                    setTextColor(Palette.INK)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setLineSpacing(0f, 1.05f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                topLine.addView(dot)
                topLine.addView(name)

                val bottomLine = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = dpToPx(16)
                        topMargin = dpToPx(2)
                    }
                }
                val amount = TextView(requireContext()).apply {
                    text = amountText
                    textSize = 12.5f
                    setTextColor(Palette.INK)
                    typeface = mediumTf
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { marginEnd = dpToPx(6) }
                }
                val percent = TextView(requireContext()).apply {
                    text = pctText
                    textSize = 11.5f
                    setTextColor(Palette.INK_3)
                    isSingleLine = true
                    gravity = Gravity.END
                }
                bottomLine.addView(amount)
                bottomLine.addView(percent)

                row.addView(topLine)
                row.addView(bottomLine)
            } else {
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                val name = TextView(requireContext()).apply {
                    text = nameText
                    textSize = 13f
                    setTextColor(Palette.INK)
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { marginEnd = dpToPx(8) }
                }
                val amount = TextView(requireContext()).apply {
                    text = amountText
                    textSize = 13f
                    setTextColor(Palette.INK)
                    typeface = mediumTf
                    isSingleLine = true
                }
                val percent = TextView(requireContext()).apply {
                    text = pctText
                    textSize = 11.5f
                    setTextColor(Palette.INK_3)
                    isSingleLine = true
                    minWidth = pctMinWidth
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dpToPx(6) }
                }
                row.addView(dot)
                row.addView(name)
                row.addView(amount)
                row.addView(percent)
            }

            outRows?.add(row)
            container.addView(row)
        }
    }

    private fun bindRankList(
        container: LinearLayout,
        items: List<Any>,
        barColor: Int
    ) {
        container.removeAllViews()

        if (items.isEmpty()) {
            val emptyView = TextView(requireContext()).apply {
                setText(R.string.stats_empty)
                setTextColor(Palette.INK_3)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(0, dpToPx(16), 0, dpToPx(16))
            }
            container.addView(emptyView)
            return
        }

        val hasCardBreakdown = isOverview && items.any {
            when (it) {
                is StationStat -> it.cardBreakdown.isNotEmpty()
                is LineStat -> it.cardBreakdown.isNotEmpty()
                else -> false
            }
        }
        var expandedIdx = -1
        val blocks = mutableListOf<LinearLayout>()
        val panels = mutableListOf<FlowLayout>()
        var hintView: TextView? = null

        fun syncExpanded() {
            blocks.forEachIndexed { i, block ->
                val active = i == expandedIdx
                block.background = GradientDrawable().apply {
                    cornerRadius = dpToPx(8).toFloat()
                    setColor(if (active) Palette.FILL else Color.TRANSPARENT)
                }
                panels[i].visibility = if (active) View.VISIBLE else View.GONE
            }
            hintView?.visibility = if (hasCardBreakdown && expandedIdx < 0) View.VISIBLE else View.GONE
        }

        items.forEachIndexed { index, item ->
            val nameViews: List<View>
            val count: Int
            val barPercent: Float
            val breakdown: List<CardCountSegment>
            when (item) {
                is StationStat -> {
                    nameViews = buildStationViews(item)
                    count = item.count
                    barPercent = item.barWidthPercent
                    breakdown = if (isOverview) item.cardBreakdown else emptyList()
                }
                is LineStat -> {
                    nameViews = buildLinePills(item)
                    count = item.count
                    barPercent = item.barWidthPercent
                    breakdown = if (isOverview) item.cardBreakdown else emptyList()
                }
                else -> return@forEachIndexed
            }

            val block = rankBlock(
                index = index,
                nameViews = nameViews,
                valueText = resources.getQuantityString(R.plurals.rides_count, count, count),
                barPercent = barPercent,
                barColor = barColor,
                cardBreakdown = breakdown
            )
            if (hasCardBreakdown && breakdown.isNotEmpty()) {
                val panel = FlowLayout(requireContext()).apply {
                    visibility = View.GONE
                    val total = breakdown.sumOf { it.count }.coerceAtLeast(1)
                    breakdown.sortedByDescending { it.count }.forEach { seg ->
                        val pct = ((seg.count.toDouble() / total) * 100.0).roundToInt()
                        val ridesText = resources.getQuantityString(R.plurals.rides_count, seg.count, seg.count)
                        addView(breakdownChip(seg.color, "${seg.label}  $ridesText ($pct%)"))
                    }
                }
                block.addView(panel, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpToPx(8)
                    marginStart = dpToPx(28)
                })
                block.setPadding(dpToPx(6), dpToPx(6), dpToPx(6), dpToPx(6))
                block.background = GradientDrawable().apply {
                    cornerRadius = dpToPx(8).toFloat()
                    setColor(Color.TRANSPARENT)
                }
                block.isClickable = true
                block.isFocusable = true
                block.setOnClickListener {
                    expandedIdx = if (expandedIdx == index) -1 else index
                    syncExpanded()
                }
                blocks.add(block)
                panels.add(panel)
            }
            container.addView(block)
        }

        if (hasCardBreakdown) {
            hintView = TextView(requireContext()).apply {
                setText(R.string.stats_tap_row_card_breakdown)
                textSize = 11f
                setTextColor(Palette.INK_3)
                gravity = Gravity.CENTER
                setPadding(0, dpToPx(10), 0, 0)
            }
            container.addView(hintView)
            syncExpanded()
        }
    }

    /** 排行行：上行 名次 + 名称（药丸）+ 数值；下行 按占比缩放的圆角条（总览模式支持多卡分色堆叠） */
    private fun rankBlock(
        index: Int,
        nameViews: List<View>,
        valueText: String,
        barPercent: Float,
        barColor: Int,
        cardBreakdown: List<CardCountSegment> = emptyList()
    ): LinearLayout {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(requireContext()).apply {
            text = "${index + 1}"
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (index == 0) barColor else Palette.INK_3)
            layoutParams = LinearLayout.LayoutParams(dpToPx(20), LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dpToPx(8) }
        })
        val names = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        nameViews.forEach { names.addView(it) }
        row.addView(names)
        row.addView(TextView(requireContext()).apply {
            text = valueText
            textSize = 13f
            setTextColor(Palette.INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })

        val barWeight = barPercent.coerceIn(0.03f, 1f)
        val track = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(999).toFloat()
                setColor(Palette.FILL)
            }
            weightSum = 1f
        }
        val fillView: View = if (cardBreakdown.isNotEmpty()) {
            ProportionBarView(requireContext()).apply {
                setSegments(cardBreakdown.map { it.color to it.count.toFloat() })
            }
        } else {
            View(requireContext()).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dpToPx(999).toFloat()
                    setColor(barColor)
                }
            }
        }
        track.addView(fillView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, barWeight))

        val block = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (index > 0) topMargin = dpToPx(10) }
        }
        block.addView(row)
        block.addView(track, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(6)
        ).apply {
            topMargin = dpToPx(6)
            marginStart = dpToPx(28)
        })
        return block
    }

    /** 车站行：城市药丸 + 站名文本（城市未知时不加药丸） */
    private fun buildStationViews(station: StationStat): List<TextView> {
        val views = mutableListOf<TextView>()
        if (station.cityName.isNotBlank()) views.add(rankPill(TransitLabels.city(station.cityName)))
        views.add(rankNameView(TransitLabels.station(station.name)))
        return views
    }

    /** 车站排行名称（保持原文本样式） */
    private fun rankNameView(name: String): TextView = TextView(requireContext()).apply {
        text = name
        textSize = 13f
        setTextColor(Palette.INK)
    }

    /** 线路行药丸：先城市后线路；线路药丸按数据库线路颜色着色（无颜色保持灰色），与交易列表一致 */
    private fun buildLinePills(line: LineStat): List<TextView> {
        val pills = mutableListOf<TextView>()
        if (line.cityName.isNotBlank()) pills.add(rankPill(TransitLabels.city(line.cityName)))
        pills.add(rankPill(line.name, line.lineColor))
        return pills
    }

    private fun rankPill(text: String, color: String? = null): TextView = requireContext().linePill(text, color).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dpToPx(6) }
    }

    // ── 总览模式：卡片筛选下拉框与摘要占比条 ──

    private fun renderCardFilterSummary() {
        val b = _binding ?: return
        if (!isOverview) return
        val cards = viewModel.cards.value.orEmpty()
        val selected = viewModel.overviewSelectedCardIds.value.orEmpty()
        val colors = viewModel.cardChartColors.value.orEmpty()
        val activeCards = cards.filter { it.id in selected }

        b.tvCardFilterSummary.text = when {
            selected.isEmpty() -> getString(R.string.stats_cards_none)
            cards.isNotEmpty() && selected.size == cards.size -> getString(R.string.stats_cards_all, cards.size)
            activeCards.size == 1 -> activeCards.single().name
            else -> getString(R.string.stats_cards_selected, selected.size, cards.size)
        }

        val dots = b.cardFilterDots
        dots.removeAllViews()
        val shown = activeCards.take(3)
        dots.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        shown.forEachIndexed { idx, card ->
            dots.addView(View(requireContext()).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colors[card.id] ?: Palette.ACCENT)
                }
            }, LinearLayout.LayoutParams(dpToPx(7), dpToPx(7)).apply {
                if (idx > 0) marginStart = dpToPx(3)
                if (idx == shown.lastIndex) marginEnd = dpToPx(6)
            })
        }
    }

    private fun showCardFilterDropdown() {
        val anchor = _binding?.cardFilterDropdown ?: return
        val ctx = requireContext()
        val cards = viewModel.cards.value.orEmpty()
        if (cards.isEmpty()) return
        cardFilterPopup?.dismiss()

        val colors = viewModel.cardChartColors.value.orEmpty()
        val selected = viewModel.overviewSelectedCardIds.value.orEmpty().toMutableSet()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
        }

        // 顶部快捷操作栏：全选 / 反选 / 清空 + 右侧计数
        val counterText = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Palette.INK_3)
        }
        val actionBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(4), dpToPx(2), dpToPx(4), dpToPx(8))
        }
        fun quickAction(labelRes: Int, onClick: () -> Unit): TextView = TextView(ctx).apply {
            setText(labelRes)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Palette.ACCENT)
            setPadding(dpToPx(8), dpToPx(5), dpToPx(8), dpToPx(5))
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(999).toFloat()
                setColor(Color.TRANSPARENT)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val checkBoxes = mutableMapOf<String, MaterialCheckBox>()
        fun syncSelection() {
            counterText.text = "${selected.size}/${cards.size}"
            cards.forEach { card -> checkBoxes[card.id]?.isChecked = card.id in selected }
            viewModel.setOverviewSelectedCardIds(selected.toSet())
        }
        actionBar.addView(quickAction(R.string.stats_cards_select_all) {
            selected.clear()
            selected.addAll(cards.map { it.id })
            syncSelection()
        })
        actionBar.addView(quickAction(R.string.stats_cards_invert) {
            val next = cards.map { it.id }.filter { it !in selected }.toSet()
            selected.clear()
            selected.addAll(next)
            syncSelection()
        })
        actionBar.addView(quickAction(R.string.stats_cards_clear) {
            selected.clear()
            syncSelection()
        })
        actionBar.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        actionBar.addView(counterText)
        container.addView(actionBar)

        container.addView(View(ctx).apply {
            setBackgroundColor(Palette.LINE)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            bottomMargin = dpToPx(4)
        })

        val listLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val checkTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Palette.ACCENT, Palette.INK_3)
        )
        cards.forEach { card ->
            val cardColor = colors[card.id] ?: Palette.ACCENT
            val cb = MaterialCheckBox(ctx).apply {
                isChecked = card.id in selected
                isClickable = false
                isFocusable = false
                buttonTintList = checkTint
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
            }
            checkBoxes[card.id] = cb
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpToPx(46)
                setPadding(dpToPx(4), dpToPx(4), dpToPx(8), dpToPx(4))
                background = GradientDrawable().apply {
                    cornerRadius = dpToPx(10).toFloat()
                    setColor(Color.TRANSPARENT)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (!selected.remove(card.id)) selected.add(card.id)
                    syncSelection()
                }
                addView(cb)
                addView(View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(cardColor)
                    }
                }, LinearLayout.LayoutParams(dpToPx(12), dpToPx(12)).apply {
                    marginStart = dpToPx(4)
                    marginEnd = dpToPx(10)
                })
                addView(TextView(ctx).apply {
                    text = MetaText.cardBadge(card.name, card.lastFour)
                    textSize = 14f
                    setTextColor(Palette.INK)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            listLayout.addView(row)
        }
        counterText.text = "${selected.size}/${cards.size}"

        val popupWidth = maxOf(anchor.width, minOf(dpToPx(260), resources.displayMetrics.widthPixels - dpToPx(40)))
        val maxListHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            addView(listLayout)
        }
        listLayout.measure(
            View.MeasureSpec.makeMeasureSpec(popupWidth - dpToPx(24), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val scrollHeight = minOf(listLayout.measuredHeight, maxListHeight)
        container.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, scrollHeight))

        val popup = PopupWindow(
            container,
            popupWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(ContextCompat.getDrawable(ctx, R.drawable.bg_dropdown_popup))
            elevation = dpToPx(8).toFloat()
            isOutsideTouchable = true
            setOnDismissListener {
                animateChevron(_binding?.iconCardFilterChevron, open = false)
                if (cardFilterPopup === this) cardFilterPopup = null
            }
        }
        cardFilterPopup = popup
        animateChevron(binding.iconCardFilterChevron, open = true)
        container.keepTouchFeedback()
        popup.showAsDropDown(anchor, anchor.width - popupWidth, dpToPx(6))
    }

    private fun bindCardProportionSummary(items: List<CategorySpending>) {
        val summary = binding.cardSummary
        val show = isOverview && items.isNotEmpty()
        summary.cardProportionSection.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return

        summary.cardProportionBar.setSegments(items.map { it.color to it.percent })
        val legend = summary.cardProportionLegend
        legend.removeAllViews()
        items.forEach { item ->
            val chip = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(View(requireContext()).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(item.color)
                    }
                }, LinearLayout.LayoutParams(dpToPx(8), dpToPx(8)).apply {
                    marginEnd = dpToPx(5)
                })
                addView(TextView(requireContext()).apply {
                    text = "${item.name}  ${(item.percent * 100).roundToInt()}%"
                    textSize = 11f
                    setTextColor(Palette.INK_2)
                    maxLines = 1
                })
            }
            legend.addView(chip, ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpToPx(12)
                bottomMargin = dpToPx(4)
            })
        }
    }

    /** 堆叠柱状图背景：自底向上按卡片配色分段绘制，顶部圆角裁剪；支持选中其他柱时整体淡化 */
    private class StackedBarDrawable(
        private val segments: List<Pair<Int, Float>>,
        private val topRadiusPx: Float
    ) : Drawable() {
        var dimmed: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidateSelf()
                }
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clipPath = Path()
        private val rect = RectF()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f || segments.isEmpty()) return

            rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            clipPath.reset()
            clipPath.addRoundRect(
                rect,
                floatArrayOf(topRadiusPx, topRadiusPx, topRadiusPx, topRadiusPx, 0f, 0f, 0f, 0f),
                Path.Direction.CW
            )
            val save = canvas.save()
            canvas.clipPath(clipPath)

            val total = segments.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(1e-6f)
            var bottom = b.bottom.toFloat()
            for (i in segments.indices) {
                val (rawColor, frac) = segments[i]
                paint.color = if (dimmed) ColorUtils.blendARGB(Palette.SURFACE, rawColor, 0.35f) else rawColor
                val segH = (frac / total) * h
                val top = if (i == segments.lastIndex) b.top.toFloat() else (bottom - segH).coerceAtLeast(b.top.toFloat())
                canvas.drawRect(b.left.toFloat(), top, b.right.toFloat(), bottom, paint)
                bottom = top
            }
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)

    override fun onDestroyView() {
        cardFilterPopup?.dismiss()
        cardFilterPopup = null
        periodPopup?.dismiss()
        periodPopup = null
        currencyPopup?.dismiss()
        currencyPopup = null
        lastRangeText = null
        super.onDestroyView()
        _binding = null
    }
}
