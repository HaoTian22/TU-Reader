package com.example.nfctransit.ui

import com.example.nfctransit.model.UiTransaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class StatsDateRangeTest {

    @Test
    fun parseStrictIsoDateAcceptsValidFormatsAndRejectsInvalidDates() {
        assertEquals(Triple(2024, 1, 29), parseStrictIsoDate("2024-02-29"))
        assertEquals(Triple(2024, 1, 29), parseStrictIsoDate("2024/02/29"))
        assertEquals(Triple(2024, 1, 29), parseStrictIsoDate("2024.02.29"))
        assertEquals(Triple(2024, 1, 29), parseStrictIsoDate("20240229"))
        assertEquals(Triple(2026, 0, 5), parseStrictIsoDate(" 2026-1-5 "))

        assertNull(parseStrictIsoDate("2025-02-29"))
        assertNull(parseStrictIsoDate("2026-13-01"))
        assertNull(parseStrictIsoDate("2026-04-31"))
        assertNull(parseStrictIsoDate("1969-12-31"))
        assertNull(parseStrictIsoDate("2101-01-01"))
        assertNull(parseStrictIsoDate("not-a-date"))
        assertNotNull(parseStrictIsoDate("1970-01-01"))
    }

    @Test
    fun periodWindowComputesWeekMonthYearAllAndCustom() {
        val anchor = Calendar.getInstance().apply {
            set(2024, Calendar.DECEMBER, 31, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2024-12-30" to "2025-01-05", periodWindow(StatsPeriods.WEEK, 0, "", "", anchor))
        assertEquals("2024-12-23" to "2024-12-29", periodWindow(StatsPeriods.WEEK, -1, "", "", anchor))

        val leapAnchor = Calendar.getInstance().apply {
            set(2024, Calendar.FEBRUARY, 15, 12, 0, 0)
        }
        assertEquals("2024-02-01" to "2024-02-29", periodWindow(StatsPeriods.MONTH, 0, "", "", leapAnchor))
        assertEquals("2024-01-01" to "2024-12-31", periodWindow(StatsPeriods.YEAR, 0, "", "", leapAnchor))
        assertEquals("2023-01-01" to "2023-12-31", periodWindow(StatsPeriods.YEAR, -1, "", "", leapAnchor))
        assertEquals("" to "", periodWindow(StatsPeriods.ALL, 0, "2024-01-01", "2024-02-01", leapAnchor))
        assertEquals("2023-05-01" to "2024-06-30", periodWindow(StatsPeriods.CUSTOM, 0, "2023-05-01", "2024-06-30", leapAnchor))
        assertEquals("" to "", periodWindow(StatsPeriods.CUSTOM, 0, "2024-06-30", "2023-05-01", leapAnchor))
        assertEquals("" to "", periodWindow(StatsPeriods.CUSTOM, 0, "", "2024-06-30", leapAnchor))
    }

    @Test
    fun formatPeriodRangeHandlesSameYearCrossYearSingleDayAndEmpty() {
        assertEquals("", formatPeriodRange("", "2025-01-01"))
        assertEquals("2025-03-10", formatPeriodRange("2025-03-10", "2025-03-10"))
        assertEquals("2025-03-01 ~ 03-31", formatPeriodRange("2025-03-01", "2025-03-31"))
        assertEquals("2024-12-30 ~ 2025-01-05", formatPeriodRange("2024-12-30", "2025-01-05"))
    }

    @Test
    fun summaryDayCountHandlesBoundedAndAllTimeSpans() {
        val txns = listOf(txn("2025-01-01", 5.0), txn("2025-01-10", 3.0))
        // Active bounded window clamps to today
        assertEquals(15, summaryDayCount(txns, "2025-01-01", "2025-01-31", "2025-01-15"))
        // Past bounded window uses full window
        assertEquals(31, summaryDayCount(txns, "2025-01-01", "2025-01-31", "2025-02-10"))
        // All time uses earliest..latest inclusive
        assertEquals(10, summaryDayCount(txns, "", "", "2026-12-26"))
        assertEquals(1, summaryDayCount(listOf(txn("2025-01-01", 2.0)), "", "", "2026-12-26"))
        assertEquals(1, summaryDayCount(emptyList(), "", "", "2026-12-26"))
    }

    @Test
    fun allTimeShortRangeReturnsDailyBarsWithThinnedLabels() {
        val txns = listOf(txn("2026-03-01", 4.0), txn("2026-03-20", 8.0))
        val bars = computeFor(txns, StatsPeriods.ALL, "", "")
        assertEquals(20, bars.size)
        assertEquals(0.5f, bars.first().barHeightPercent, 1e-5f)
        assertEquals(1.0f, bars.last().barHeightPercent, 1e-5f)
        assertEquals("3/1", bars.first().dayLabel)
        assertEquals("3/20", bars.last().dayLabel)
        assertTrue(bars.count { it.dayLabel.isNotEmpty() } in 2..7)
    }

    @Test
    fun allTimeSixMonthsAndMultiYearUseMonthlyBarsNormalizedByMonthMax() {
        val singleYear = listOf(
            txn("2026-01-02", 10.0),
            txn("2026-01-05", 10.0), // Jan total = 20 (day max = 10!)
            txn("2026-06-10", 5.0)
        )
        val bars = computeFor(singleYear, StatsPeriods.ALL, "", "")
        assertEquals(6, bars.size)
        assertEquals(20.0, bars[0].amountYuan, 1e-9)
        assertEquals(1.0f, bars[0].barHeightPercent, 1e-5f)
        assertEquals(0.25f, bars[5].barHeightPercent, 1e-5f)
        assertTrue(bars.all { it.barHeightPercent <= 1.0f })

        val multiYear = listOf(
            txn("2025-01-01", 4.0),
            txn("2026-06-15", 8.0)
        )
        val multiBars = computeFor(multiYear, StatsPeriods.ALL, "", "")
        assertEquals(18, multiBars.size)
        assertEquals("2025-01", multiBars.first().popupTitle)
        assertEquals("2026-06", multiBars.last().popupTitle)
        assertTrue(multiBars.all { it.isMonth && it.barHeightPercent <= 1.0f })
    }

    @Test
    fun customLongRangeNormalizesByMonthlyMax() {
        val txns = listOf(
            txn("2025-01-02", 6.0),
            txn("2025-01-03", 6.0), // Jan total = 12 (day max = 6)
            txn("2025-04-10", 3.0)
        )
        val bars = computeFor(txns, StatsPeriods.CUSTOM, "2025-01-01", "2025-04-30")
        assertEquals(4, bars.size)
        assertEquals(1.0f, bars[0].barHeightPercent, 1e-5f)
        assertEquals(0.25f, bars[3].barHeightPercent, 1e-5f)
    }

    @Test
    fun allTimeOverTwentyFourMonthsUsesYearlyBars() {
        val txns = listOf(
            txn("2023-05-01", 10.0),
            txn("2026-02-01", 20.0)
        )
        val bars = computeFor(txns, StatsPeriods.ALL, "", "")
        assertEquals(listOf("2023", "2024", "2025", "2026"), bars.map { it.dayLabel })
        assertEquals(0.5f, bars[0].barHeightPercent, 1e-5f)
        assertEquals(1.0f, bars[3].barHeightPercent, 1e-5f)
        assertEquals("2023-01-01", bars[0].date)
        assertEquals("2026", bars[3].popupTitle)
    }

    @Test
    fun allTimeWithOnlyTopUpsReturnsEmpty() {
        val txns = listOf(
            txn("2026-01-01", 100.0, typeHex = "02", amountText = "+¥100.00"),
            txn("2026-02-01", 50.0, typeHex = "06", amountText = "+¥50.00")
        )
        assertTrue(computeFor(txns, StatsPeriods.ALL, "", "").isEmpty())
        assertTrue(computeFor(emptyList(), StatsPeriods.ALL, "", "").isEmpty())
    }

    private fun computeFor(txns: List<UiTransaction>, period: String, start: String, end: String) =
        computeDailySpendingForPeriod(
            uiTxns = txns,
            period = period,
            winStart = start,
            winEnd = end,
            today = "2026-12-26",
            weekdayLabel = { it.substring(5) },
            dayOfMonthLabel = { "${it}日" },
            shortMonthLabel = { "${it}月" },
            yearMonthPopupLabel = { y, m -> "%04d-%02d".format(Locale.US, y, m) }
        )

    private fun txn(
        date: String,
        amount: Double,
        typeHex: String = "06",
        amountText: String = "-¥%.2f".format(Locale.US, amount)
    ) = UiTransaction(
        id = 1,
        seq = 1,
        typeHex = typeHex,
        amountYuan = amount,
        amountText = amountText,
        transitType = "地铁",
        terminal = "",
        stationName = "体育西路",
        cityName = "广州",
        lineName = "1号线",
        date = date,
        time = "08:00:00",
        displayDateTime = "$date 08:00:00",
        balanceAfterYuan = null,
        balanceAfterText = null,
        icon = "",
        iconBgColor = 0L
    )
}
