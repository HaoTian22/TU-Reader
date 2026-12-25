package com.example.nfctransit.ui

import com.example.nfctransit.model.CardSpendingSegment
import com.example.nfctransit.model.CategorySpending
import com.example.nfctransit.model.UiCard
import com.example.nfctransit.model.UiTransaction
import com.example.nfctransit.model.currency
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/** 总览统计中单张卡的图表元数据 */
internal data class CardChartMeta(
    val cardId: String,
    val label: String,
    val color: Int
)

/** 总览统计中单张卡及其交易列表与配色 */
internal data class CardTransactions(
    val card: UiCard,
    val txns: List<UiTransaction>,
    val chartColor: Int
)

/** 纯文本卡片标签（避免 JVM 单测依赖 SpannableStringBuilder） */
internal fun cardChartLabel(name: String, lastFour: String): String {
    val cleanName = name.trim()
    val cleanLast = lastFour.trim()
    return when {
        cleanLast.isEmpty() -> cleanName
        cleanName.isEmpty() -> cleanLast
        else -> "$cleanName  $cleanLast"
    }
}

/**
 * 为多张卡分配在浅/深色背景下清晰可辨且互不撞色的图表色。
 * 使用纯 Kotlin RGB↔HSL 计算，保证 JVM 单测不依赖 Android Color/ColorUtils。
 */
internal fun assignCardChartColors(cards: List<UiCard>, isDark: Boolean): Map<String, Int> {
    val result = linkedMapOf<String, Int>()
    val usedHues = mutableListOf<Float>()
    val minHueGap = 14f

    fun isCollision(hue: Float): Boolean =
        usedHues.any { circularHueDistance(it, hue) < minHueGap }

    fun tuneForChart(argb: Int): Int {
        val (h, s, l) = argbToHsl(argb)
        val tunedS = if (isDark) s.coerceIn(0.42f, 0.68f) else s.coerceIn(0.45f, 0.72f)
        val tunedL = if (isDark) l.coerceIn(0.58f, 0.70f) else l.coerceIn(0.42f, 0.56f)
        return hslToArgb(h, tunedS, tunedL)
    }

    val fallbackPalette = CHART_PALETTE.map { raw ->
        val (h, s, l) = argbToHsl(raw)
        if (isDark) hslToArgb(h, s.coerceIn(0.42f, 0.70f), l.coerceIn(0.58f, 0.70f))
        else raw
    }

    var fallbackCursor = 0
    for (card in cards) {
        val tuned = tuneForChart(card.gradientStartColor.toInt())
        val (baseHue, _, _) = argbToHsl(tuned)
        val chosen = if (!isCollision(baseHue)) {
            usedHues.add(baseHue)
            tuned
        } else {
            // 按调色板顺序挑选首个不与已有色相撞色的颜色
            var picked: Int? = null
            for (offset in fallbackPalette.indices) {
                val candidate = fallbackPalette[(fallbackCursor + offset) % fallbackPalette.size]
                val (ch, _, _) = argbToHsl(candidate)
                if (!isCollision(ch)) {
                    picked = candidate
                    usedHues.add(ch)
                    fallbackCursor = (fallbackCursor + offset + 1) % fallbackPalette.size
                    break
                }
            }
            // 卡片极多超过色相容忍度时：均匀旋转色相确保仍有区分度
            if (picked == null) {
                val spreadHue = (baseHue + usedHues.size * 37f) % 360f
                usedHues.add(spreadHue)
                hslToArgb(spreadHue, if (isDark) 0.58f else 0.60f, if (isDark) 0.64f else 0.48f)
            } else {
                picked
            }
        }
        result[card.id] = chosen
    }
    return result
}

/** 按卡片聚合当前周期所选币种的消费金额与占比（排除充值及 0 元事件），降序排列 */
internal fun computeCardSpending(
    cardTxns: List<CardTransactions>,
    currency: String
): List<CategorySpending> {
    val totals = mutableListOf<Triple<CardTransactions, Double, String>>()
    var grandTotal = 0.0
    for (entry in cardTxns) {
        var sum = 0.0
        for (t in entry.txns) {
            if (t.amountText.startsWith("+") || t.typeHex == "02" || t.amountYuan <= 0) continue
            if (t.currency != currency) continue
            sum += t.amountYuan
        }
        if (sum > 0.0) {
            totals.add(Triple(entry, sum, cardChartLabel(entry.card.name, entry.card.lastFour)))
            grandTotal += sum
        }
    }
    if (grandTotal <= 0.0) return emptyList()
    return totals
        .sortedByDescending { it.second }
        .map { (entry, sum, label) ->
            CategorySpending(
                name = label,
                amountYuan = sum,
                percent = (sum / grandTotal).toFloat(),
                color = entry.chartColor,
                currency = currency
            )
        }
}

/** 首页总览卡片的余额占比条：只包含正余额人民币钱包，按卡片顺序返回 (颜色, 占比) */
internal fun computeBalanceProportions(
    cards: List<UiCard>,
    rmbBalanceFenByCard: Map<String, Long>,
    colors: Map<String, Int>
): List<Pair<Int, Float>> {
    val positive = cards.mapNotNull { card ->
        val fen = rmbBalanceFenByCard[card.id] ?: 0L
        if (fen > 0L) (colors[card.id] ?: Palette.ACCENT) to fen else null
    }
    val total = positive.sumOf { it.second }
    if (total <= 0L) return emptyList()
    return positive.map { (color, fen) -> color to (fen.toFloat() / total.toFloat()) }
}

/** 建立交易对象引用 -> 所属卡片图表元数据 的映射，供堆叠柱和自定义图表 CARD 维度使用 */
internal fun buildCardMetaMap(
    cardTxns: List<CardTransactions>
): IdentityHashMap<UiTransaction, CardChartMeta> {
    val map = IdentityHashMap<UiTransaction, CardChartMeta>()
    for (entry in cardTxns) {
        val meta = CardChartMeta(
            cardId = entry.card.id,
            label = cardChartLabel(entry.card.name, entry.card.lastFour),
            color = entry.chartColor
        )
        for (t in entry.txns) {
            map[t] = meta
        }
    }
    return map
}

/** 分类开销：按交通类型聚合有金额的支出（排除充值与 0 元事件），可选附带各卡片明细（降序） */
internal fun computeCategorySpendingForStats(
    uiTxns: List<UiTransaction>,
    cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap()
): List<CategorySpending> = aggregateSpendingWithCards(
    uiTxns = uiTxns,
    keySelector = { it.transitType },
    colorSelector = { _, name -> transitTypeColor(name) },
    cardMetaByTxn = cardMetaByTxn
)

/** 城市开销：按城市聚合有金额的支出（排除充值与 0 元事件），可选附带各卡片明细（降序） */
internal fun computeCitySpendingForStats(
    uiTxns: List<UiTransaction>,
    unknownCityLabel: String,
    cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap()
): List<CategorySpending> = aggregateSpendingWithCards(
    uiTxns = uiTxns,
    keySelector = { it.cityName.takeIf(String::isNotBlank) ?: unknownCityLabel },
    colorSelector = { i, _ -> CHART_PALETTE[i % CHART_PALETTE.size] },
    cardMetaByTxn = cardMetaByTxn
)

private fun aggregateSpendingWithCards(
    uiTxns: List<UiTransaction>,
    keySelector: (UiTransaction) -> String,
    colorSelector: (index: Int, key: String) -> Int,
    cardMetaByTxn: Map<UiTransaction, CardChartMeta>
): List<CategorySpending> {
    val byKey = mutableMapOf<String, Double>()
    val trackCards = cardMetaByTxn.isNotEmpty()
    val perKeyCard = if (trackCards) mutableMapOf<String, MutableMap<String, Double>>() else null
    val metaById = if (trackCards) mutableMapOf<String, CardChartMeta>() else null

    for (t in uiTxns) {
        if (t.amountText.startsWith("+") || t.typeHex == "02" || t.amountYuan <= 0) continue
        val key = keySelector(t)
        byKey[key] = (byKey[key] ?: 0.0) + t.amountYuan
        if (trackCards) {
            val meta = cardMetaByTxn[t]
            if (meta != null) {
                metaById!![meta.cardId] = meta
                val bucket = perKeyCard!!.getOrPut(key) { mutableMapOf() }
                bucket[meta.cardId] = (bucket[meta.cardId] ?: 0.0) + t.amountYuan
            }
        }
    }
    val total = byKey.values.sum()
    if (total <= 0.0) return emptyList()
    return byKey.entries
        .sortedByDescending { it.value }
        .mapIndexed { i, (name, amt) ->
            val breakdown = if (!trackCards) emptyList() else {
                perKeyCard!![name].orEmpty().entries
                    .filter { it.value > 0.0 }
                    .sortedByDescending { it.value }
                    .mapNotNull { (cardId, cardAmt) ->
                        val meta = metaById!![cardId] ?: return@mapNotNull null
                        CardSpendingSegment(cardId, meta.label, cardAmt, meta.color)
                    }
            }
            CategorySpending(
                name = name,
                amountYuan = amt,
                percent = (amt / total).toFloat(),
                color = colorSelector(i, name),
                cardBreakdown = breakdown
            )
        }
}

/** 环形图卡片条目较多时改为上下堆叠（圆环居中在上、图例全宽在下） */
internal fun shouldStackDonutChartVertically(itemCount: Int): Boolean = itemCount >= 6

/** 任意一行在「名称 + 金额 + 百分比」单行排布时超宽，则整体切到双行排版（名称在上、金额与百分比在下） */
internal fun shouldWrapDonutLegendRows(
    rowWidthsPx: List<Triple<Float, Float, Float>>,
    availableTextWidthPx: Float,
    minNameValueGapPx: Float,
    amountPercentGapPx: Float
): Boolean = rowWidthsPx.any { (nameW, amountW, pctW) ->
    nameW + minNameValueGapPx + amountW + amountPercentGapPx + pctW > availableTextWidthPx
}

/** 百分比文案：正值但四舍五入为 0% 时显示 <1%，避免小占比误读为 0% */
internal fun formatSharePercent(percent: Float): String {
    if (percent <= 0f) return "0%"
    val rounded = (percent * 100.0).roundToInt()
    return if (rounded == 0) "<1%" else "$rounded%"
}

/** 根据 12 点方向顺时针角度（可任意实数）命中对应扇区索引；空列表返回 -1 */
internal fun donutSegmentIndexForAngle(percents: List<Float>, angleDegrees: Double): Int {
    if (percents.isEmpty()) return -1
    val angle = ((angleDegrees % 360.0) + 360.0) % 360.0
    var start = 0.0
    percents.forEachIndexed { i, p ->
        start += p.coerceAtLeast(0f) * 360.0
        if (angle < start) return i
    }
    return percents.lastIndex
}

private fun circularHueDistance(a: Float, b: Float): Float {
    val d = abs(a - b) % 360f
    return if (d > 180f) 360f - d else d
}

private fun argbToHsl(argb: Int): Triple<Float, Float, Float> {
    val r = ((argb ushr 16) and 0xFF) / 255f
    val g = ((argb ushr 8) and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val d = max - min
    val l = (max + min) / 2f
    if (d == 0f) return Triple(0f, 0f, l)
    val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
    val h = when (max) {
        r -> ((g - b) / d + if (g < b) 6f else 0f)
        g -> ((b - r) / d + 2f)
        else -> ((r - g) / d + 4f)
    } * 60f
    return Triple(h, s, l)
}

private fun hslToArgb(h: Float, s: Float, l: Float): Int {
    val c = (1f - abs(2f * l - 1f)) * s
    val hp = ((h % 360f) + 360f) % 360f / 60f
    val x = c * (1f - abs(hp % 2f - 1f))
    val (r1, g1, b1) = when {
        hp < 1f -> Triple(c, x, 0f)
        hp < 2f -> Triple(x, c, 0f)
        hp < 3f -> Triple(0f, c, x)
        hp < 4f -> Triple(0f, x, c)
        hp < 5f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val m = l - c / 2f
    val r = ((r1 + m).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    val g = ((g1 + m).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    val b = ((b1 + m).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}
