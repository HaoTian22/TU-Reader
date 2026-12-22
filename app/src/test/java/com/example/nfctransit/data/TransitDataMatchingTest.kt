package com.example.nfctransit.data

import com.example.nfctransit.data.db.StationResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransitDataMatchingTest {
    @Test
    fun multiTargetPlanPicksMorePreciseCityAndPrefersFirstOnTie() {
        val loaded = TransitData::class.java.getDeclaredField("loaded").apply { isAccessible = true }
        val cachedField = TransitData::class.java.getDeclaredField("candidatesByCityAndFamily").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val cached = cachedField.get(TransitData) as MutableMap<Pair<String, TransitData.TuTransitFamily?>, List<StationResolution>>
        val oldCached = cached.toMap()
        val wasLoaded = loaded.getBoolean(TransitData)
        // 广佛双城计划：同一 raw 码在两桶各有候选；更长的重叠胜出，同等时取第一个目标（广州）
        val gzLine = resolution("0101", "地铁", "广州线路", null).copy(cityCode = "5810", deviceCode = "58100101")
        val fsStation = resolution("010105", "地铁", "佛山线路", "佛山站点").copy(cityCode = "5880", deviceCode = "5880010105")
        val fsLine = fsStation.copy(deviceCode = "58800101", stationName = null, stationId = null)
        val plan = TuLineRules.Plan("5810", null, null,
            listOf(TuLineRules.Target("5810"), TuLineRules.Target("5880")), listOf("guangzhou-foshan"))
        try {
            loaded.setBoolean(TransitData, true)
            cached["5810" to null] = listOf(gzLine)
            cached["5880" to null] = listOf(fsStation)
            val precise = TransitData.resolveTuPlan(plan, "", "01010500000000", null)
            assertEquals("5880010105", precise?.code)
            assertEquals("(SP Rule: guangzhou-foshan)", precise?.spRule)
            cached["5880" to null] = listOf(fsLine)
            assertEquals("58100101", TransitData.resolveTuPlan(plan, "", "01010500000000", null)?.code)
        } finally {
            cached.clear(); cached.putAll(oldCached)
            loaded.setBoolean(TransitData, wasLoaded)
        }
    }

    @Test
    fun cityTargetSearchesEveryPrefixHoldingThatCitysDevicesOnly() {
        val loaded = TransitData::class.java.getDeclaredField("loaded").apply { isAccessible = true }
        val cachedField = TransitData::class.java.getDeclaredField("candidatesByCityAndFamily").apply { isAccessible = true }
        val prefixesField = TransitData::class.java.getDeclaredField("tuPrefixesByCity").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val cached = cachedField.get(TransitData) as MutableMap<Pair<String, TransitData.TuTransitFamily?>, List<StationResolution>>
        @Suppress("UNCHECKED_CAST")
        val prefixes = prefixesField.get(TransitData) as MutableMap<String, MutableSet<String>>
        val oldCached = cached.toMap()
        val oldPrefixes = prefixes.toMap()
        val wasLoaded = loaded.getBoolean(TransitData)
        // 库中济宁有 TU 设备落在 3000 前缀（前缀 ≠ 城市）；同桶另有他城设备，按城市查时不得命中
        val jiningInOtherPrefix = resolution("026B", "公交", "济宁线路", null).copy(cityCode = "4610", deviceCode = "3000026B")
        val otherCityLonger = jiningInOtherPrefix.copy(cityCode = "3000", deviceCode = "3000026B01", lineName = "他城线路")
        val jiningOwnPrefix = jiningInOtherPrefix.copy(deviceCode = "461002", lineName = "济宁短码")
        val byCity = TuLineRules.Plan("3630", "4610", null, listOf(TuLineRules.Target("4610", byCity = true)), emptyList())
        val byPrefix = TuLineRules.Plan("3630", "4610", null, listOf(TuLineRules.Target("4610")), emptyList())
        try {
            loaded.setBoolean(TransitData, true)
            cached["3000" to null] = listOf(jiningInOtherPrefix, otherCityLonger)
            cached["4610" to null] = listOf(jiningOwnPrefix)
            prefixes["4610"] = mutableSetOf("3000", "4610")
            val hit = TransitData.resolveTuPlan(byCity, "", "026B0101000000", null)
            assertEquals("3000026B", hit?.code)
            assertEquals("4610", hit?.cityCode)
            // 按前缀只查 4610 桶：只能命中较短的本前缀设备
            assertEquals("461002", TransitData.resolveTuPlan(byPrefix, "", "026B0101000000", null)?.code)
        } finally {
            cached.clear(); cached.putAll(oldCached)
            prefixes.clear(); prefixes.putAll(oldPrefixes)
            loaded.setBoolean(TransitData, wasLoaded)
        }
    }

    @Test
    fun tuDoesNotUseCuMappingsOutsideShenzhen() {
        val jiaxing = resolution("0123", "公交", "1路", null).copy(
            cityCode = "3350", cityName = "嘉兴", standard = "CU", deviceCode = "31400123")
        assertEquals(emptyList<StationResolution>(), TransitData.tuCandidates(listOf(jiaxing), null))
    }

    @Test
    fun ningboSharedCodesResolveBySubtypeInEitherLoadOrder() {
        val cases = listOf(
            Triple("0110", "11", "鼓楼"),
            Triple("0120", "12", "东环南路"),
            Triple("0250", "25", "三官堂"),
            Triple("0340", "34", "儿童公园")
        )
        for ((code, busLine, station) in cases) {
            val bus = resolution(code, "公交", busLine, null)
            val metro = resolution(code, "地铁", "${code.take(2).toInt()}号线", station)
            for (candidates in listOf(listOf(bus, metro), listOf(metro, bus))) {
                val rawCode = "${code}0406000000"
                val railMatch = match(candidates, rawCode, TransitData.TuTransitFamily.RAIL)
                assertEquals(station, railMatch?.stationName)
                assertEquals("3320$code", railMatch?.deviceCode)
                val busMatch = match(candidates, rawCode, TransitData.TuTransitFamily.BUS)
                assertEquals(busLine, busMatch?.lineName)
                assertEquals("公交", busMatch?.transitType)
            }
        }
    }

    @Test
    fun unknownSubtypeFallsBackInsteadOfChoosingAConflictingCode() {
        val candidates = listOf(
            resolution("0120", "公交", "12", null),
            resolution("0120", "地铁", "1号线", "东环南路"),
            resolution("01", "地铁", "1号线", null)
        )
        assertEquals("332001", match(candidates, "01200406000000", null)?.deviceCode)
        assertEquals("332001", match(candidates.reversed(), "01200406000000", null)?.deviceCode)
    }

    @Test
    fun preciseKnownTypeBeatsLineFallback() {
        val candidates = listOf(
            resolution("01", "地铁", "1号线", null),
            resolution("0120", "地铁", "1号线", "东环南路"),
            resolution("0120", "公交", "12", null)
        )
        assertEquals("东环南路", match(candidates, "01200406000000", TransitData.TuTransitFamily.RAIL)?.stationName)
    }

    private fun match(
        candidates: List<StationResolution>,
        body: String,
        family: TransitData.TuTransitFamily?
    ) = TransitData.longestTuMatch("3320", body, family, null, candidates = candidates)?.resolution

    @Test
    fun keyTargetMatchesSplitLineStationExactlyAndFallsBackToLineRow() {
        val loaded = TransitData::class.java.getDeclaredField("loaded").apply { isAccessible = true }
        val cachedField = TransitData::class.java.getDeclaredField("candidatesByCityAndFamily").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val cached = cachedField.get(TransitData) as MutableMap<Pair<String, TransitData.TuTransitFamily?>, List<StationResolution>>
        val oldCached = cached.toMap()
        val wasLoaded = loaded.getBoolean(TransitData)
        // 贵阳地铁实卡反馈：线路站点字段 05010117000000 = 1号线 中山西路（库码 0117）；最长重叠会同长命中 0101 窦官
        fun gy(code: String, station: String?) = resolution(code, "地铁", "1号线", station)
            .copy(cityCode = "7010", deviceCode = "7010$code", stationId = station?.let { it.length.toLong() })
        val rows = listOf(gy("01", null), gy("0101", "窦官"), gy("0117", "中山西路"))
        val rawCode = "05010117000000"
        fun plan(station: String, line: String) = TuLineRules.Plan("7010", null, null, listOf(
            TuLineRules.Target("7010", keySlices = listOf(22 until 24, 26 until 28), key = station),
            TuLineRules.Target("7010", fallbackBelow = 4, keySlices = listOf(22 until 24), key = line)
        ), listOf("guiyang-metro"))
        try {
            loaded.setBoolean(TransitData, true)
            cached["7010" to TransitData.TuTransitFamily.RAIL] = rows
            val hit = TransitData.resolveTuPlan(plan("0117", "01"), "", rawCode, TransitData.TuTransitFamily.RAIL)
            assertEquals("70100117", hit?.code)
            assertEquals("(SP Rule: guiyang-metro)", hit?.spRule)
            // 站点不在库：退到 2 位线路行，不按重叠猜站
            assertEquals("701001", TransitData.resolveTuPlan(plan("0199", "01"), "", rawCode,
                TransitData.TuTransitFamily.RAIL)?.code)
            // 切片不可得（key = null）：目标不查
            assertNull(TransitData.resolveTuPlan(plan("0117", "01").let {
                TuLineRules.Plan("7010", null, null, it.targets.map { t ->
                    TuLineRules.Target(t.code, fallbackBelow = t.fallbackBelow, keySlices = t.keySlices) }, it.ruleIds)
            }, "", rawCode, TransitData.TuTransitFamily.RAIL))
        } finally {
            cached.clear(); cached.putAll(oldCached)
            loaded.setBoolean(TransitData, wasLoaded)
        }
    }

    private fun resolution(code: String, type: String, line: String, station: String?) = StationResolution(
        cityId = 1, cityCode = "3320", cityName = "宁波", cityNameEn = "Ningbo",
        lineId = if (type == "公交") 12 else 1, lineName = line, lineNameEn = null,
        lineColor = null, stationId = if (station == null) null else 20,
        stationName = station, stationNameEn = null, standard = "TU", transitType = type,
        deviceCode = "3320$code"
    )
}
