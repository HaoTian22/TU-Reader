package com.example.nfctransit.ui

import com.example.nfctransit.model.CustomChartConfig
import com.example.nfctransit.model.StatsDimension
import com.example.nfctransit.model.StatsMetric
import com.example.nfctransit.model.TransitDirection
import com.example.nfctransit.model.UiCard
import com.example.nfctransit.model.UiTransaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class OverviewStatsTest {

    @Test
    fun assignCardChartColorsResolvesCollisionsInLightAndDarkModes() {
        val c1 = card("c1", "深圳通", "1111", 0xFF9BE7C4)
        val c2 = card("c2", "羊城通", "2222", 0xFF9BE7C4) // identical gradient start
        val c3 = card("c3", "交通联合", "3333", 0xFFA7C7E7)

        val light = assignCardChartColors(listOf(c1, c2, c3), isDark = false)
        assertEquals(3, light.values.toSet().size)
        assertNotEquals(light["c1"], light["c2"])

        val dark = assignCardChartColors(listOf(c1, c2, c3), isDark = true)
        assertEquals(3, dark.values.toSet().size)
        assertNotEquals(dark["c1"], dark["c2"])
    }

    @Test
    fun computeCardSpendingAggregatesByCurrencyExcludesTopUpsAndSortsDescending() {
        val c1 = card("c1", "Card A", "1111", 0xFF9BE7C4)
        val c2 = card("c2", "Card B", "2222", 0xFFA7C7E7)
        val c3 = card("c3", "Card C", "3333", 0xFFFFB5A7)

        val items = computeCardSpending(
            cardTxns = listOf(
                CardTransactions(
                    c1,
                    listOf(
                        txn("2026-12-20", 4.0),
                        txn("2026-12-21", 50.0, typeHex = "02", amountText = "+¥50.00"),
                        txn("2026-12-22", 10.0, protocol = "MPASS")
                    ),
                    0xFF11AA66.toInt()
                ),
                CardTransactions(c2, listOf(txn("2026-12-20", 12.0)), 0xFF2266CC.toInt()),
                CardTransactions(c3, listOf(txn("2026-12-20", 0.0)), 0xFFCC4444.toInt())
            ),
            currency = "¥"
        )

        assertEquals(2, items.size)
        assertEquals("Card B  2222", items[0].name)
        assertEquals(12.0, items[0].amountYuan, 1e-9)
        assertEquals(0.75f, items[0].percent, 1e-5f)
        assertEquals("Card A  1111", items[1].name)
        assertEquals(4.0, items[1].amountYuan, 1e-9)
        assertEquals(0.25f, items[1].percent, 1e-5f)
    }

    @Test
    fun computeBalanceProportionsFiltersPositiveBalancesAndSumsToOne() {
        val c1 = card("c1", "A", "1", 0xFF9BE7C4)
        val c2 = card("c2", "B", "2", 0xFFA7C7E7)
        val c3 = card("c3", "C", "3", 0xFFFFB5A7)
        val props = computeBalanceProportions(
            cards = listOf(c1, c2, c3),
            rmbBalanceFenByCard = mapOf("c1" to 3000L, "c2" to 0L, "c3" to 7000L),
            colors = mapOf("c1" to 1, "c2" to 2, "c3" to 3)
        )
        assertEquals(listOf(1 to 0.3f, 3 to 0.7f), props)
        assertEquals(1.0f, props.sumOf { it.second.toDouble() }.toFloat(), 1e-5f)
    }

    @Test
    fun multiCardClassifierDoesNotPairEntryAndExitAcrossDifferentCards() {
        val entryOnA = txn("2026-12-20", 0.0, time = "08:00:00", typeHex = "03", direction = TransitDirection.ENTRY)
        val exitOnB = txn("2026-12-20", 0.0, time = "08:25:00", typeHex = "04", direction = null)

        val merged = classifyMultiCardTransactionsForStats(listOf(listOf(entryOnA), listOf(exitOnB)))
        // Both remain ENTRY_ONLY independently instead of exitOnB being paired as COMPLETED_RIDE with entryOnA
        assertEquals(StatsRideRole.ENTRY_ONLY, merged.roleOf(entryOnA))
        assertEquals(StatsRideRole.ENTRY_ONLY, merged.roleOf(exitOnB))
    }

    @Test
    fun dailyMonthlyAndYearlyStackedBreakdownsMatchBucketTotalsAndOrder() {
        val c1 = card("c1", "A", "1111", 0xFF9BE7C4)
        val c2 = card("c2", "B", "2222", 0xFFA7C7E7)

        val t1 = txn("2024-03-10", 5.0)
        val t2 = txn("2024-03-10", 7.0)
        val t3 = txn("2026-08-02", 10.0)
        val meta = buildCardMetaMap(
            listOf(
                CardTransactions(c1, listOf(t1), 0xFF11AA66.toInt()),
                CardTransactions(c2, listOf(t2, t3), 0xFF2266CC.toInt())
            )
        )
        val order = listOf("c1", "c2")

        // Weekly / daily bucket
        val weekBars = computeDailySpendingForPeriod(
            uiTxns = listOf(t1, t2),
            period = StatsPeriods.WEEK,
            winStart = "2024-03-04",
            winEnd = "2024-03-10",
            today = "2026-12-26",
            weekdayLabel = { it.substring(5) },
            dayOfMonthLabel = { "${it}日" },
            shortMonthLabel = { "${it}月" },
            yearMonthPopupLabel = { y, m -> "%04d-%02d".format(Locale.US, y, m) },
            cardMetaByTxn = meta,
            cardOrder = order
        )
        val sunday = weekBars.last()
        assertEquals(12.0, sunday.amountYuan, 1e-9)
        assertEquals(listOf("c1", "c2"), sunday.cardBreakdown.map { it.cardId })
        assertEquals(5.0, sunday.cardBreakdown[0].amountYuan, 1e-9)
        assertEquals(7.0, sunday.cardBreakdown[1].amountYuan, 1e-9)

        // All-time > 24 months -> yearly rollup
        val yearBars = computeDailySpendingForPeriod(
            uiTxns = listOf(t1, t2, t3),
            period = StatsPeriods.ALL,
            winStart = "",
            winEnd = "",
            today = "2026-12-26",
            weekdayLabel = { it },
            dayOfMonthLabel = { "${it}日" },
            shortMonthLabel = { "${it}月" },
            yearMonthPopupLabel = { y, m -> "%04d-%02d".format(Locale.US, y, m) },
            cardMetaByTxn = meta,
            cardOrder = order
        )
        assertEquals(listOf("2024", "2025", "2026"), yearBars.map { it.dayLabel })
        assertEquals(12.0, yearBars[0].cardBreakdown.sumOf { it.amountYuan }, 1e-9)
        assertTrue(yearBars[1].cardBreakdown.isEmpty())
        assertEquals(listOf("c2"), yearBars[2].cardBreakdown.map { it.cardId })
    }

    @Test
    fun customChartCardDimensionUsesCardColorAndLabel() {
        val c1 = card("c1", "深圳通", "1111", 0xFF9BE7C4)
        val c2 = card("c2", "羊城通", "2222", 0xFFA7C7E7)
        val t1 = txn("2026-12-20", 3.0)
        val t2 = txn("2026-12-21", 6.0)
        val t3 = txn("2026-12-22", 2.0)
        val meta = buildCardMetaMap(
            listOf(
                CardTransactions(c1, listOf(t1, t3), 0xFF11AA66.toInt()),
                CardTransactions(c2, listOf(t2), 0xFF2266CC.toInt())
            )
        )
        val data = computeCustomChart(
            txns = listOf(t1, t2, t3),
            config = CustomChartConfig(StatsDimension.CARD, StatsMetric.SPENDING),
            currency = "¥",
            cardMetaByTxn = meta
        )
        assertEquals(listOf("c2", "c1"), data.items.map { it.key })
        assertEquals("羊城通  2222", data.items[0].displayName)
        assertEquals(0xFF2266CC.toInt(), data.items[0].color)
        assertEquals(6.0, data.items[0].value, 1e-9)
        assertEquals(5.0, data.items[1].value, 1e-9)
        assertEquals(2, data.items[1].metrics.rides)
    }

    @Test
    fun categoryAndCitySpendingIncludePerCardBreakdownSortedDescending() {
        val c1 = card("c1", "Card A", "1111", 0xFF9BE7C4)
        val c2 = card("c2", "Card B", "2222", 0xFFA7C7E7)
        val t1 = txn("2026-12-20", 3.0)
        val t2 = txn("2026-12-21", 9.0)
        val t3 = txn("2026-12-22", 50.0, typeHex = "02", amountText = "+¥50.00")
        val t4 = txn("2026-12-22", 2.0).copy(transitType = "公交", cityName = "深圳")
        val meta = buildCardMetaMap(
            listOf(
                CardTransactions(c1, listOf(t1, t3, t4), 0xFF11AA66.toInt()),
                CardTransactions(c2, listOf(t2), 0xFF2266CC.toInt())
            )
        )

        val cats = computeCategorySpendingForStats(listOf(t1, t2, t3, t4), meta)
        assertEquals(listOf("地铁", "公交"), cats.map { it.name })
        assertEquals(listOf("c2", "c1"), cats[0].cardBreakdown.map { it.cardId })
        assertEquals(9.0, cats[0].cardBreakdown[0].amountYuan, 1e-9)
        assertEquals(3.0, cats[0].cardBreakdown[1].amountYuan, 1e-9)
        assertEquals(0xFF2266CC.toInt(), cats[0].cardBreakdown[0].color)
        assertEquals(listOf("c1"), cats[1].cardBreakdown.map { it.cardId })

        val cities = computeCitySpendingForStats(listOf(t1, t2, t3, t4), "未知", meta)
        assertEquals(listOf("广州", "深圳"), cities.map { it.name })
        assertEquals(listOf("c2", "c1"), cities[0].cardBreakdown.map { it.cardId })
        assertEquals(listOf("c1"), cities[1].cardBreakdown.map { it.cardId })
    }

    @Test
    fun topStationsAndLinesIncludeOrderedCardBreakdown() {
        val c1 = card("c1", "Card A", "1111", 0xFF9BE7C4)
        val c2 = card("c2", "Card B", "2222", 0xFFA7C7E7)
        val t1 = txn("2026-12-20", 3.0)
        val t2 = txn("2026-12-21", 3.0)
        val t3 = txn("2026-12-22", 3.0)
        val meta = buildCardMetaMap(
            listOf(
                CardTransactions(c1, listOf(t1), 0xFF11AA66.toInt()),
                CardTransactions(c2, listOf(t2, t3), 0xFF2266CC.toInt())
            )
        )
        val order = listOf("c1", "c2")

        val stations = computeTopStationsForStats(listOf(t1, t2, t3), cardMetaByTxn = meta, cardOrder = order)
        assertEquals(1, stations.size)
        assertEquals(listOf("c1", "c2"), stations[0].cardBreakdown.map { it.cardId })
        assertEquals(listOf(1, 2), stations[0].cardBreakdown.map { it.count })

        val lines = computeTopLinesForStats(listOf(t1, t2, t3), cardMetaByTxn = meta, cardOrder = order)
        assertEquals(1, lines.size)
        assertEquals(listOf("c1", "c2"), lines[0].cardBreakdown.map { it.cardId })
        assertEquals(listOf(1, 2), lines[0].cardBreakdown.map { it.count })
    }

    @Test
    fun donutLayoutHelpersHandleStackingWrappingAndSmallPercents() {
        assertFalse(shouldStackDonutChartVertically(0))
        assertFalse(shouldStackDonutChartVertically(5))
        assertTrue(shouldStackDonutChartVertically(6))

        assertFalse(
            shouldWrapDonutLegendRows(
                rowWidthsPx = listOf(Triple(60f, 50f, 24f), Triple(70f, 40f, 24f)),
                availableTextWidthPx = 160f,
                minNameValueGapPx = 10f,
                amountPercentGapPx = 6f
            )
        )
        assertTrue(
            shouldWrapDonutLegendRows(
                rowWidthsPx = listOf(Triple(60f, 50f, 24f), Triple(80f, 55f, 24f)),
                availableTextWidthPx = 160f,
                minNameValueGapPx = 10f,
                amountPercentGapPx = 6f
            )
        )

        assertEquals("0%", formatSharePercent(0f))
        assertEquals("0%", formatSharePercent(-0.1f))
        assertEquals("<1%", formatSharePercent(0.002f))
        assertEquals("1%", formatSharePercent(0.008f))
        assertEquals("42%", formatSharePercent(0.42f))
    }

    @Test
    fun donutSegmentIndexForAngleResolvesTinySlicesAndWraparound() {
        assertEquals(-1, donutSegmentIndexForAngle(emptyList(), 0.0))

        val percents = listOf(0.8f, 0.19f, 0.01f)
        assertEquals(0, donutSegmentIndexForAngle(percents, 0.0))
        assertEquals(0, donutSegmentIndexForAngle(percents, 287.9))
        assertEquals(1, donutSegmentIndexForAngle(percents, 288.01))
        assertEquals(2, donutSegmentIndexForAngle(percents, 356.5))
        assertEquals(2, donutSegmentIndexForAngle(percents, -1.0)) // wraps to 359°
        assertEquals(0, donutSegmentIndexForAngle(percents, 360.0)) // wraps to 0°
    }

    private fun card(id: String, name: String, lastFour: String, startColor: Long) = UiCard(
        id = id,
        name = name,
        cardType = "TU",
        protocolType = "TU",
        lastFour = lastFour,
        gradientStartColor = startColor,
        gradientEndColor = startColor
    )

    private fun txn(
        date: String,
        amount: Double,
        time: String = "08:00:00",
        typeHex: String = "06",
        protocol: String = "TU",
        direction: TransitDirection? = null,
        amountText: String = "-¥%.2f".format(Locale.US, amount)
    ) = UiTransaction(
        id = 1,
        seq = 1,
        protocol = protocol,
        typeHex = typeHex,
        amountYuan = amount,
        amountText = amountText,
        transitType = "地铁",
        terminal = "",
        stationName = "体育西路",
        direction = direction,
        cityName = "广州",
        lineName = "1号线",
        date = date,
        time = time,
        displayDateTime = "$date $time",
        balanceAfterYuan = null,
        balanceAfterText = null,
        icon = "",
        iconBgColor = 0L
    )
}
