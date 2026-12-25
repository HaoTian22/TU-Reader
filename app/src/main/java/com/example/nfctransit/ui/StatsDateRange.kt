package com.example.nfctransit.ui

import com.example.nfctransit.model.CardSpendingSegment
import com.example.nfctransit.model.DailySpending
import com.example.nfctransit.model.UiTransaction
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/** 统计页周期标识（数据键，显示名由 string 资源控制） */
object StatsPeriods {
    const val WEEK = "本周"
    const val MONTH = "本月"
    const val YEAR = "本年"
    const val ALL = "全部"
    const val CUSTOM = "自定义"
}

private val UTC_TZ: TimeZone = TimeZone.getTimeZone("UTC")
private val ISO_DATE_EXACT = Regex("""^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})$""")
private val ISO_DATE_COMPACT = Regex("""^(\d{4})(\d{2})(\d{2})$""")

internal fun formatIsoDate(year: Int, monthZeroBased: Int, day: Int): String =
    "%04d-%02d-%02d".format(Locale.US, year, monthZeroBased + 1, day)

/**
 * 严格解析日期字符串，支持 `yyyy-MM-dd`、`yyyy/MM/dd`、`yyyy.MM.dd` 及 8 位 `yyyyMMdd`。
 * 返回 `(year, monthZeroBased, day)`；年份限定在 `1970..2100`，无效日期（如 2025-02-29）返回 null。
 */
internal fun parseStrictIsoDate(raw: String): Triple<Int, Int, Int>? {
    val trimmed = raw.trim()
    val match = ISO_DATE_EXACT.matchEntire(trimmed) ?: ISO_DATE_COMPACT.matchEntire(trimmed) ?: return null
    val y = match.groupValues[1].toIntOrNull() ?: return null
    val m = match.groupValues[2].toIntOrNull() ?: return null
    val d = match.groupValues[3].toIntOrNull() ?: return null
    if (y !in 1970..2100 || m !in 1..12 || d !in 1..31) return null
    val cal = Calendar.getInstance(UTC_TZ, Locale.US).apply {
        isLenient = false
        clear()
        set(y, m - 1, d)
    }
    return try {
        cal.timeInMillis
        if (cal.get(Calendar.YEAR) == y && cal.get(Calendar.MONTH) == m - 1 && cal.get(Calendar.DAY_OF_MONTH) == d) {
            Triple(y, m - 1, d)
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }
}

private fun utcCalendarOf(date: String): Calendar? {
    val (y, m, d) = parseStrictIsoDate(date) ?: return null
    return Calendar.getInstance(UTC_TZ, Locale.US).apply {
        clear()
        set(y, m, d)
    }
}

/** 两个日期（含首尾）之间的日历天数；使用 UTC 避免夏令时导致的 23/25 小时偏移 */
internal fun daysBetween(start: String, end: String): Int {
    val s = utcCalendarOf(start) ?: return 1
    val e = utcCalendarOf(end) ?: return 1
    val diffMs = e.timeInMillis - s.timeInMillis
    return (diffMs / 86_400_000.0).roundToInt() + 1
}

/** 在 `yyyy-MM-dd` 日期上增减天数 */
internal fun addDays(date: String, days: Int): String {
    val cal = utcCalendarOf(date) ?: return date
    cal.add(Calendar.DAY_OF_YEAR, days)
    return formatIsoDate(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
}

/** 某周期的日期窗口 `[起, 止]`（`yyyy-MM-dd`）；全部或未设置的自定义返回空串 */
internal fun periodWindow(
    period: String,
    offset: Int,
    customStart: String,
    customEnd: String,
    anchor: Calendar = Calendar.getInstance()
): Pair<String, String> {
    val cal = (anchor.clone() as Calendar).apply {
        set(Calendar.HOUR_OF_DAY, 12)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return when (period) {
        StatsPeriods.WEEK -> {
            // 纯算术计算周一为起点的自然周，不受 firstDayOfWeek locale 影响
            val dow = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7 // 周一=0 … 周日=6
            cal.add(Calendar.DAY_OF_YEAR, offset * 7 - dow)
            val start = formatIsoDate(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
            cal.add(Calendar.DAY_OF_YEAR, 6)
            val end = formatIsoDate(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
            start to end
        }
        StatsPeriods.MONTH -> {
            cal.set(Calendar.DAY_OF_MONTH, 1)
            cal.add(Calendar.MONTH, offset)
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH)
            val start = formatIsoDate(y, m, 1)
            val end = formatIsoDate(y, m, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
            start to end
        }
        StatsPeriods.YEAR -> {
            cal.set(Calendar.DAY_OF_MONTH, 1)
            cal.set(Calendar.MONTH, Calendar.JANUARY)
            cal.add(Calendar.YEAR, offset)
            val y = cal.get(Calendar.YEAR)
            formatIsoDate(y, Calendar.JANUARY, 1) to formatIsoDate(y, Calendar.DECEMBER, 31)
        }
        StatsPeriods.ALL -> "" to ""
        StatsPeriods.CUSTOM ->
            if (customStart.isNotEmpty() && customEnd.isNotEmpty() && customStart <= customEnd) {
                customStart to customEnd
            } else {
                "" to ""
            }
        else -> "" to ""
    }
}

/** 格式化日期区间文案：同年省去结束年份，跨年完整显示，单日只显示一次 */
internal fun formatPeriodRange(start: String, end: String): String = when {
    start.isEmpty() || end.isEmpty() -> ""
    start == end -> start
    start.take(4) == end.take(4) && end.length >= 10 -> "$start ~ ${end.substring(5)}"
    else -> "$start ~ $end"
}

/** 交易记录中最早和最晚的有效 `yyyy-MM-dd` 日期 */
internal fun allTimeSpan(txns: List<UiTransaction>): Pair<String, String> =
    dateSpan(txns.map { it.date })

private fun dateSpan(dates: Iterable<String>): Pair<String, String> {
    var min: String? = null
    var max: String? = null
    for (raw in dates) {
        if (raw.length != 10 || parseStrictIsoDate(raw) == null) continue
        if (min == null || raw < min) min = raw
        if (max == null || raw > max) max = raw
    }
    return if (min != null && max != null) min to max else "" to ""
}

/**
 * 日均消费分母：有窗口时从窗口起点到 min(窗口终点, 今天)（含首尾）；
 * 全部时间时取交易记录最早到最晚的日历跨度（含首尾）；空数据返回 1。
 */
internal fun summaryDayCount(
    periodTxns: List<UiTransaction>,
    winStart: String,
    winEnd: String,
    today: String
): Int {
    if (winStart.isNotEmpty() && winEnd.isNotEmpty()) {
        val effectiveEnd = if (winEnd < today) winEnd else today
        return if (winStart <= effectiveEnd) daysBetween(winStart, effectiveEnd).coerceAtLeast(1) else 1
    }
    val (first, last) = allTimeSpan(periodTxns)
    return if (first.isNotEmpty() && last.isNotEmpty()) daysBetween(first, last).coerceAtLeast(1) else 1
}

/** 均匀挑选约 [targetLabels] 个刻度下标（始终包含首尾，间距过近时不贴在一起） */
private fun thinnedLabelIndices(count: Int, targetLabels: Int = 6): Set<Int> {
    if (count <= 0) return emptySet()
    if (count <= targetLabels) return (0 until count).toSet()
    val result = linkedSetOf(0, count - 1)
    val intervals = (targetLabels - 1).coerceAtLeast(1)
    val step = (count - 1).toDouble() / intervals
    val minGap = (step * 0.5).coerceAtLeast(1.0)
    for (k in 1 until intervals) {
        val idx = (k * step).roundToInt().coerceIn(1, count - 2)
        if (result.all { kotlin.math.abs(it - idx) >= minGap }) {
            result.add(idx)
        }
    }
    return result
}

internal fun computeDailySpendingForPeriod(
    uiTxns: List<UiTransaction>,
    period: String,
    winStart: String,
    winEnd: String,
    today: String,
    weekdayLabel: (String) -> String,
    dayOfMonthLabel: (Int) -> String,
    shortMonthLabel: (Int) -> String,
    yearMonthPopupLabel: (Int, Int) -> String,
    cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap(),
    cardOrder: List<String> = emptyList()
): List<DailySpending> {
    // 充值金额也是正数，必须排除，否则会把充值算进每日消费
    val dayMap = mutableMapOf<String, Double>() // "yyyy-MM-dd" -> 金额
    val trackCards = cardMetaByTxn.isNotEmpty()
    val metaById = if (trackCards) mutableMapOf<String, CardChartMeta>() else null
    val dayCardMap = if (trackCards) mutableMapOf<String, MutableMap<String, Double>>() else null
    val cardRank = if (trackCards) cardOrder.withIndex().associate { it.value to it.index } else emptyMap()

    for (t in uiTxns) {
        if (t.typeHex == "02" || t.amountText.startsWith("+") || t.amountYuan <= 0) continue
        if (t.date.length == 10 && parseStrictIsoDate(t.date) != null) {
            dayMap[t.date] = (dayMap[t.date] ?: 0.0) + t.amountYuan
            if (trackCards) {
                val meta = cardMetaByTxn[t]
                if (meta != null) {
                    metaById!![meta.cardId] = meta
                    val bucket = dayCardMap!!.getOrPut(t.date) { mutableMapOf() }
                    bucket[meta.cardId] = (bucket[meta.cardId] ?: 0.0) + t.amountYuan
                }
            }
        }
    }

    fun breakdownFrom(map: Map<String, Double>?): List<CardSpendingSegment> {
        if (!trackCards || map.isNullOrEmpty()) return emptyList()
        return map.entries
            .filter { it.value > 0.0 }
            .sortedBy { cardRank[it.key] ?: Int.MAX_VALUE }
            .mapNotNull { (cardId, amt) ->
                val meta = metaById!![cardId] ?: return@mapNotNull null
                CardSpendingSegment(cardId, meta.label, amt, meta.color)
            }
    }

    fun rollupCardMap(keySelector: (String) -> String): Map<String, MutableMap<String, Double>> {
        if (!trackCards) return emptyMap()
        val out = mutableMapOf<String, MutableMap<String, Double>>()
        for ((date, perCard) in dayCardMap!!) {
            val bucketKey = keySelector(date)
            val dest = out.getOrPut(bucketKey) { mutableMapOf() }
            for ((cardId, amt) in perCard) {
                dest[cardId] = (dest[cardId] ?: 0.0) + amt
            }
        }
        return out
    }

    // 本周：周一~周日完整 7 天，无数据补 0，标签为星期
    if (period == StatsPeriods.WEEK && winStart.isNotEmpty()) {
        val max = dayMap.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        return (0 until 7).map { i ->
            val date = addDays(winStart, i)
            val amt = dayMap[date] ?: 0.0
            DailySpending(
                dayLabel = weekdayLabel(date),
                amountYuan = amt,
                barHeightPercent = (amt / max).toFloat(),
                isToday = date == today,
                date = date,
                cardBreakdown = breakdownFrom(dayCardMap?.get(date))
            )
        }
    }

    // 本月：整月 1号~最后一天，只标 1/7/14/21/28 等关键日期
    if (period == StatsPeriods.MONTH && winStart.isNotEmpty()) {
        val cal = utcCalendarOf(winStart) ?: return emptyList()
        val lastDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val max = dayMap.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val keyDays = setOf(1, 7, 14, 21, 28)
        return (1..lastDay).map { d ->
            val date = addDays(winStart, d - 1)
            val amt = dayMap[date] ?: 0.0
            DailySpending(
                dayLabel = if (d in keyDays) dayOfMonthLabel(d) else "",
                compactLabel = if (d in keyDays) d.toString() else "",
                amountYuan = amt,
                barHeightPercent = (amt / max).toFloat(),
                isToday = date == today,
                date = date,
                cardBreakdown = breakdownFrom(dayCardMap?.get(date))
            )
        }
    }

    // 本年：1月~12月，按月汇总
    if (period == StatsPeriods.YEAR && winStart.isNotEmpty()) {
        val monthMap = mutableMapOf<String, Double>() // "yyyy-MM" -> 金额
        for ((date, amt) in dayMap) {
            monthMap[date.take(7)] = (monthMap[date.take(7)] ?: 0.0) + amt
        }
        val monthCardMap = rollupCardMap { it.take(7) }
        val max = monthMap.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val year = winStart.take(4)
        return (1..12).map { m ->
            val key = "$year-${m.toString().padStart(2, '0')}"
            val label = shortMonthLabel(m)
            val amt = monthMap[key] ?: 0.0
            DailySpending(
                dayLabel = label,
                isMonth = true,
                amountYuan = amt,
                barHeightPercent = (amt / max).toFloat(),
                date = "$key-01",
                popupTitle = label,
                cardBreakdown = breakdownFrom(monthCardMap[key])
            )
        }
    }

    // 自定义 / 全部时间：根据跨度自适应按日 / 按月 / 按年聚合
    val (spanStart, spanEnd) = when (period) {
        StatsPeriods.ALL -> {
            if (dayMap.isEmpty()) return emptyList()
            dateSpan(dayMap.keys)
        }
        else -> {
            if (winStart.isEmpty() || winEnd.isEmpty() || winStart > winEnd) return emptyList()
            winStart to winEnd
        }
    }
    if (spanStart.isEmpty() || spanEnd.isEmpty() || spanStart > spanEnd) return emptyList()

    val dayCount = daysBetween(spanStart, spanEnd)
    if (dayCount <= 62) {
        val max = dayMap.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val labelIndices = if (dayCount > 12) thinnedLabelIndices(dayCount, 6) else null
        return (0 until dayCount).map { i ->
            val date = addDays(spanStart, i)
            val amt = dayMap[date] ?: 0.0
            val showLabel = labelIndices == null || i in labelIndices
            val md = "${date.substring(5, 7).toInt()}/${date.substring(8).toInt()}"
            DailySpending(
                dayLabel = if (showLabel) md else "",
                compactLabel = if (showLabel) md else "",
                amountYuan = amt,
                barHeightPercent = (amt / max).toFloat(),
                isToday = date == today,
                date = date,
                cardBreakdown = breakdownFrom(dayCardMap?.get(date))
            )
        }
    }

    val startParts = parseStrictIsoDate(spanStart) ?: return emptyList()
    val endParts = parseStrictIsoDate(spanEnd) ?: return emptyList()
    val monthKeys = mutableListOf<Pair<Int, Int>>() // (year, month 1..12)
    var y = startParts.first
    var m = startParts.second + 1
    val endY = endParts.first
    val endM = endParts.second + 1
    while (y < endY || (y == endY && m <= endM)) {
        monthKeys.add(y to m)
        if (++m > 12) {
            m = 1
            y++
        }
    }

    if (monthKeys.size <= 24) {
        val monthMap = mutableMapOf<String, Double>()
        for ((date, amt) in dayMap) {
            monthMap[date.take(7)] = (monthMap[date.take(7)] ?: 0.0) + amt
        }
        val monthCardMap = rollupCardMap { it.take(7) }
        val monthMax = monthMap.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val multiYear = startParts.first != endParts.first
        val dense = monthKeys.size > 12
        val labelIndices = if (dense) thinnedLabelIndices(monthKeys.size, 6) else null
        return monthKeys.mapIndexed { idx, (yr, mo) ->
            val key = "%04d-%02d".format(Locale.US, yr, mo)
            val amt = monthMap[key] ?: 0.0
            val shortLabel = when {
                labelIndices != null && idx !in labelIndices -> ""
                multiYear && (idx == 0 || mo == 1) -> "'%02d/%d".format(Locale.US, yr % 100, mo)
                multiYear && dense -> "$yr/${mo}"
                else -> shortMonthLabel(mo)
            }
            DailySpending(
                dayLabel = shortLabel,
                compactLabel = shortLabel,
                isMonth = true,
                amountYuan = amt,
                barHeightPercent = (amt / monthMax).toFloat(),
                date = "$key-01",
                popupTitle = if (multiYear) yearMonthPopupLabel(yr, mo) else shortMonthLabel(mo),
                cardBreakdown = breakdownFrom(monthCardMap[key])
            )
        }
    }

    // 超过 24 个月：按自然年聚合
    val yearMap = mutableMapOf<Int, Double>()
    for ((date, amt) in dayMap) {
        val yr = date.take(4).toIntOrNull() ?: continue
        yearMap[yr] = (yearMap[yr] ?: 0.0) + amt
    }
    val yearCardMap = rollupCardMap { it.take(4) }
    val yearMax = yearMap.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    val years = (startParts.first..endParts.first).toList()
    val labelIndices = if (years.size > 8) thinnedLabelIndices(years.size, 6) else null
    return years.mapIndexed { idx, yr ->
        val amt = yearMap[yr] ?: 0.0
        val text = if (labelIndices == null || idx in labelIndices) yr.toString() else ""
        DailySpending(
            dayLabel = text,
            compactLabel = text,
            isMonth = false,
            amountYuan = amt,
            barHeightPercent = (amt / yearMax).toFloat(),
            date = "%04d-01-01".format(Locale.US, yr),
            popupTitle = yr.toString(),
            cardBreakdown = breakdownFrom(yearCardMap[yr.toString()])
        )
    }
}
