package com.example.nfctransit.data

import android.content.Context
import android.util.Log
import com.example.nfctransit.ApduUtil
import com.example.nfctransit.data.db.AppDatabase
import com.example.nfctransit.data.db.StationResolution
import com.example.nfctransit.util.AppLanguage
import com.google.gson.Gson
import com.google.gson.stream.JsonReader
import java.io.Reader
import java.util.Locale
import kotlinx.coroutines.runBlocking

/**
 * 交通卡数据门面。
 *
 * 底层由 Room SQLite（预置 assets/data/transit.db，tools/update_transit_db.py 生成）提供；
 * 首次访问时把全部站点解析结果载入内存索引（约 2.7 万行），读卡链路为纯内存查询。
 *
 * 站点/线路在应用内以数据库 ID（stationId / lineId）传递，名称按界面语言（AppLanguage）即时解析，
 * 避免持久化/页面间直接传名字导致渲染错乱，也便于切换语言时直接转换。
 */
object TransitData {

    private const val ROOT = "data"

    // 深圳通 SZT（非 TU，不经规则求解）终端号匹配的标记；TU 交易的标记一律为命中的规则 id
    private const val SP_RULE_SHENZHEN = "(SP Rule: shenzhen)"
    private const val TU_TERMINAL_SERIES = "4131"

    /** 一条站点解析结果（名称已按界面语言回退；ID 用于跨页面传递与切换语言时重新解析） */
    data class StationEntry(
        val code: String,       // device_code（城市码 + Code 拼接）
        val type: String,       // CSV 的 Type 列（地铁/公交/BRT/train/bike）
        val line: String,       // 线路名（如 "1号线" / "Line 1"）
        val station: String,    // 站名
        val lineColor: String? = null,  // 线路颜色（"#RRGGBB"，空白时 UI 保持灰色）
        val lineId: Long? = null,
        val stationId: Long? = null,
        val cityCode: String? = null,    // 命中设备所在城市码（广佛跨城匹配时用于显示佛山）
        val spRule: String? = null       // 特殊匹配规则标记（广佛跨城/深圳），详情页 Match 行展示
    )

    private data class CityInfo(val zh: String, val en: String?)

    @Volatile
    private var appContext: Context? = null

    private val cityInfos = mutableMapOf<String, CityInfo>()             // 城市码 -> 中英文名
    private val protocolCityCodes = mutableMapOf<Pair<String, String>, String>()

    internal fun cityProtocol(standard: String): String = when (standard.uppercase(Locale.ROOT)) {
        "LNT", "YCT" -> "YCT"
        "SZT", "SUXIN", "SZTK", "TFT", "CU" -> "CU"
        else -> standard.uppercase(Locale.ROOT)
    }

    /** 深圳 TU 的终端号与 CU 共用 cu.csv；编号前缀仍为 5180，实际城市为 5840。 */
    private fun acceptsMapping(standard: String, resolution: StationResolution): Boolean {
        val protocol = cityProtocol(standard)
        val mappingProtocol = cityProtocol(resolution.standard)
        return protocol == mappingProtocol ||
            (protocol == "TU" && mappingProtocol == "CU" && resolution.deviceCode.startsWith("5180"))
    }

    internal fun tuCandidates(
        candidates: List<StationResolution>,
        family: TuTransitFamily?
    ): List<StationResolution> = unambiguousCandidates(candidates.filter { acceptsMapping("TU", it) }, family)
    // 边界与数据库更新无关。缓存命中时只读取 JSON 头部的版本号。
    private const val BOUNDARY_PATH = "$ROOT/city_boundaries.json"
    private val boundaryVersion by lazy {
        try {
            appContext!!.assets.open(BOUNDARY_PATH).reader().use(::readBoundaryVersion)
        } catch (e: Exception) {
            Log.w("TransitData", "City boundary version unavailable", e)
            "0"
        }
    }
    private val cityBoundaries by lazy {
        try {
            appContext!!.assets.open(BOUNDARY_PATH).reader().use { reader ->
                Gson().fromJson(reader, CityBoundaryAsset::class.java).cities
                    .filter { it.cityCode.isNotBlank() && it.cityName.isNotBlank() }
                    .map { IndexedBoundary(it) }
            }
        } catch (e: Exception) {
            Log.w("TransitData", "City boundary asset unavailable", e)
            emptyList()
        }
    }

    private val byDeviceCode = mutableMapOf<String, MutableList<StationResolution>>() // 同编号保留所有类型
    // TU 0x18 兜底：去掉城市前缀后的完整 12 位终端号，仅保留协议允许且全库唯一的映射。
    private val byTuFullTerminal = mutableMapOf<String, StationResolution>()
    // 非 TU 0x18：协议 -> (完整 12 位终端号 -> 该协议内全库唯一映射)。终端号前 4 位未必是城市前缀
    // （深圳通保留段 0000…），纠错表单以"城市前缀 + 完整 Terminal"登记时前缀分桶永远找不到。
    private val byFullTerminal = mutableMapOf<String, Map<String, StationResolution>>()
    private val byStationId = mutableMapOf<Long, StationResolution>()    // station_id -> 解析结果
    private val byLineStationId = mutableMapOf<Pair<Long, Long>, StationResolution>() // (line_id, station_id) -> 解析结果
    // 原始编号前缀 -> 该前缀下全部设备映射，与设备实际城市 city_id 无关；
    // 最长重叠/终端前缀匹配只扫本桶，避免 DB 增大后每次 O(全部设备)
    private val resolutionsByCity = mutableMapOf<String, MutableList<StationResolution>>()
    private val candidatesByCityAndFamily = mutableMapOf<Pair<String, TuTransitFamily?>, List<StationResolution>>()
    // 城市码（city_id）-> 含该城市 TU 设备的前缀桶；前缀不等于城市（佛山设备也在 5810/2900 前缀），按城市查找时用
    private val tuPrefixesByCity = mutableMapOf<String, MutableSet<String>>()
    // "线路 站点" 组合串 -> 解析结果（中/英各一），用于修复旧版本按空格误拆线路/站名的持久化数据
    private val byCombinedZh = mutableMapOf<String, StationResolution>()
    private val byCombinedEn = mutableMapOf<String, StationResolution>()
    // 站名 -> 解析结果（中/英各一；同名站多线路时优先带线路者），用于给旧数据补回 ID
    private val byStationNameZh = mutableMapOf<String, StationResolution>()
    private val byStationNameEn = mutableMapOf<String, StationResolution>()
    // 规范化站名 -> 全部同名候选。地图轨迹会按站名查坐标，必须走索引，不能逐笔扫描全部站点。
    private val byNormalizedStationName = mutableMapOf<String, MutableList<StationResolution>>()
    private val lineColorsByCityAndName = mutableMapOf<Pair<Long, String>, String>()

    private val lookupParentheticalRegex = Regex("[（(].*?[）)]")
    private val lookupBracketedRegex = Regex("[\\[【].*?[\\]】]")
    private val lookupSeparatorRegex = Regex("[\\s·•_\\-]")

    // 交通联合卡 IIN -> 卡名/发卡机构码（来自 assets/data/TU/cardname-tu.csv）
    private val iinNames = mutableMapOf<String, String>()
    private val iinIssuers = mutableMapOf<String, String>()

    @Volatile
    private var loaded = false
    private val loadLock = Any()

    fun init(context: Context) {
        appContext = context.applicationContext
        loadCardNames()
    }

    /** 预热站名索引：启动时后台调用，避免首次读卡/首屏渲染时在主线程一次性加载 2.7 万行 */
    fun warmup() {
        ensureLoaded()
    }

    /** 卡号（PAN，来自应用序列号）-> 卡名。IIN = PAN 前 8 位，按最长前缀匹配。 */
    fun cardName(iin: String): String? {
        var best: String? = null
        var bestLen = -1
        for ((key, name) in iinNames) {
            if (iin.startsWith(key) && key.length > bestLen) {
                bestLen = key.length
                best = name
            }
        }
        return best
    }

    /** 发卡机构码（Issuer）按 IIN 最长前缀匹配。 */
    fun cardIssuerCode(iin: String): String? {
        var best: String? = null
        var bestLen = -1
        for ((key, issuer) in iinIssuers) {
            if (iin.startsWith(key) && key.length > bestLen) {
                bestLen = key.length
                best = issuer
            }
        }
        return best
    }

    /** 城市码 -> 显示名（如 "广州 (Guangzhou)"），英文缺失时仅中文，未知时返回 "城市码:xxxx" */
    fun cityName(cityCode: String, standard: String = "TU"): String {
        ensureLoaded()
        val info = cityInfos[canonicalCityCode(cityCode, standard)] ?: return "城市码:$cityCode"
        return if (info.en.isNullOrEmpty()) info.zh else "${info.zh} (${info.en})"
    }

    /** 当前数据库中可供反馈选择的城市。 */
    fun cityOptions(): List<CityOption> {
        ensureLoaded()
        return cityInfos.entries
            .map { (code, info) -> CityOption(code, info.zh, info.en) }
            .sortedBy { it.displayName }
    }

    /**
     * 纠错表单的默认城市，与 TransitOverrideImporter 未指定城市时的回退顺序一致：
     * 已有设备行 (device_code, transit_type) 的 city → 协议城市码 → 标准城市码。不在 city 表中时返回 null。
     */
    fun overrideCityCode(standard: String?, prefix: String, code: String, type: String): String? {
        ensureLoaded()
        byDeviceCode[prefix + code].orEmpty()
            .firstOrNull { it.transitType == type }
            ?.let { return it.cityCode }
        val canonical = standard?.let { canonicalCityCode(prefix, it) } ?: prefix
        return canonical.takeIf { it in cityInfos } ?: prefix.takeIf { it in cityInfos }
    }

    fun locationDataVersion(): String = if (appContext == null) "0" else boundaryVersion

    internal fun readBoundaryVersion(reader: Reader): String {
        val json = JsonReader(reader)
        json.beginObject()
        while (json.hasNext()) {
            if (json.nextName() == "version") return json.nextString().ifBlank { "0" }
            json.skipValue()
        }
        return "0"
    }

    /** 根据站点 GEO、设备 city_id 和卡内声明城市生成实际地点。 */
    fun actualLocation(
        stationId: Long?,
        deviceCode: String?,
        declaredCityCode: String?,
        lineId: Long? = null,
        standard: String = "TU",
        institutionCity: String? = null
    ): ActualLocation {
        ensureLoaded()
        val resolution = stationId?.let { byStationId[it] }
        val longitude = resolution?.longitude
        val latitude = resolution?.latitude
        if (longitude != null && latitude != null && longitude.isFinite() && latitude.isFinite()) {
            cityBoundaries.firstOrNull { it.contains(longitude, latitude) }?.city?.let { boundary ->
                val code = cityInfos.entries.firstOrNull { it.value.zh == boundary.cityName }?.key
                    ?: boundary.cityCode
                return ActualLocation(code, boundary.cityName, LocationSource.STATION_GEO)
            }
        }
        val candidates = deviceCode?.let { byDeviceCode[it] }.orEmpty()
            .filter { acceptsMapping(standard, it) }
            .filter { stationId == null || it.stationId == stationId }
            .filter { lineId == null || it.lineId == lineId }
        val deviceCity = candidates.map { it.cityCode }.distinct().singleOrNull()
        if (!deviceCity.isNullOrBlank()) {
            return ActualLocation(deviceCity, cityInfos[deviceCity]?.zh ?: deviceCity, LocationSource.PARENT_DIRECTORY)
        }
        val fallback = declaredCityCode?.takeIf { it.isNotBlank() }?.let { canonicalCityCode(it, standard, institutionCity) }
        return ActualLocation(fallback, fallback?.let { cityInfos[it]?.zh ?: it }.orEmpty(), LocationSource.DECLARED_CITY_FALLBACK)
    }

    // 保留原始城市顺序与射线判定，仅跳过外接矩形以外的点。
    internal class IndexedBoundary(val city: CityBoundary) {
        private var west = Double.POSITIVE_INFINITY
        private var east = Double.NEGATIVE_INFINITY
        private var south = Double.POSITIVE_INFINITY
        private var north = Double.NEGATIVE_INFINITY

        init {
            for (polygon in city.polygons) for (point in polygon) {
                if (point.size < 2) continue
                west = minOf(west, point[0])
                east = maxOf(east, point[0])
                south = minOf(south, point[1])
                north = maxOf(north, point[1])
            }
        }

        fun contains(lon: Double, lat: Double): Boolean =
            lon >= west && lon <= east && lat >= south && lat <= north &&
                city.polygons.any { pointInPolygon(lon, lat, it) }
    }

    private fun pointInPolygon(lon: Double, lat: Double, polygon: List<List<Double>>): Boolean {
        if (polygon.size < 3) return false
        var inside = false
        var j = polygon.lastIndex
        for (i in polygon.indices) {
            val current = polygon[i]
            val previous = polygon[j]
            if (current.size < 2 || previous.size < 2) {
                j = i
                continue
            }
            val xi = current[0]
            val yi = current[1]
            val xj = previous[0]
            val yj = previous[1]
            val crosses = (yi > lat) != (yj > lat) &&
                lon < (xj - xi) * (lat - yi) / (yj - yi) + xi
            if (crosses) inside = !inside
            j = i
        }
        return inside
    }

    /** 中文城市名（UI 模型里的城市键）-> 当前界面语言的显示名；英文缺失或未知城市时原样返回 */
    fun cityLabel(cityZh: String): String {
        if (cityZh.isEmpty() || !useEnglish()) return cityZh
        ensureLoaded()
        return cityInfos.values.firstOrNull { it.zh == cityZh }?.en?.takeIf { it.isNotBlank() } ?: cityZh
    }

    /** 城市码 -> 中文城市名（如 "广州"），未知时返回原城市码 */
    fun cityZh(cityCode: String, standard: String = "TU", institutionCity: String? = null): String {
        ensureLoaded()
        return cityInfos[canonicalCityCode(cityCode, standard, institutionCity)]?.zh ?: cityCode
    }

    private fun canonicalCityCode(code: String, standard: String, institutionCity: String? = null): String {
        val protocol = cityProtocol(standard)
        return resolveCityCode(protocol, code, protocolCityCodes[protocol to code], code in cityInfos, institutionCity)
    }

    /**
     * 协议城市码 → 标准城市码。TU 例外代码同时是另一城市的标准代码时（冲突，如 TU 1730 既是吕梁标准码、
     * 又被太原设备使用）：[institutionCity] 为两者之一时取它（交易记录上由 line_rules.json 规则
     * 按机构码给出实际城市；发卡城市传代码本身以保留标准码），否则沿用库中映射。
     * 设备匹配按原始前缀分桶，两城设备始终同为候选，不受此影响。
     * CU 等协议的代码自成体系，与 TU 标准码同值不算冲突。
     */
    internal fun resolveCityCode(
        protocol: String,
        code: String,
        mapped: String?,
        codeIsStandard: Boolean,
        institutionCity: String?
    ): String {
        if (mapped == null || mapped == code) return code
        if (protocol != "TU" || !codeIsStandard) return mapped
        return institutionCity?.takeIf { it == code || it == mapped } ?: mapped
    }

    enum class TuTransitFamily { RAIL, BUS }

    /**
     * 按 [TuLineRules.Plan] 解析 TU 站点：哪些城市前缀桶、哪种查法由计划（line_rules.json 求解）决定，
     * 这里只负责在各目标桶内评分取优（广佛跨城、深圳 5840→5180、绍兴城际等都是 line_rules.json 规则）。
     *
     * 每个目标桶内（前缀分桶 + 最长重叠；线路+站点权重大于终端号，终端号仅兜底）：
     *   1. 最长重叠：只扫该前缀下的 reader_device，候选主体 = 深圳 5180 用终端号（其 [10..14) 非线路/站点，
     *      线路+站点编码在终端号里）、其余用 raw [10..17) hex 切片；按重叠长度、对齐、起始位置、非0字符长度取优
     *   2. 终端号匹配（杭州 TU / 广州 YCT 等终端号城市，至少 8 位）
     * 目标按前缀（卡上写的码）或按城市（city_id，跨前缀，只取该城市设备）。命中设备的城市一律取其 city_id。
     * 多目标：按序评分取优，同等时取靠前的目标；`fallbackBelow` 目标只在前面最佳重叠不足时查，命中即取代。
     * 命中标记：命中的规则 id（[TuLineRules.Plan.label]）。
     */
    internal fun resolveTuPlan(
        plan: TuLineRules.Plan,
        terminal: String,
        rawCode: String?,
        expectedFamily: TuTransitFamily?
    ): StationEntry? {
        ensureLoaded()
        var best: CityMatch? = null
        for (target in plan.targets) {
            val fallbackBelow = target.fallbackBelow
            if (fallbackBelow != null && (best?.matchedLength ?: 0) >= fallbackBelow) continue
            val family = target.family ?: expectedFamily
            var match: CityMatch? = null
            for ((prefix, pool) in targetBuckets(target, family)) {
                val m = when {
                    target.keyMode ->
                        keyMatch(prefix, pool ?: candidatesByCityAndFamily[prefix to family].orEmpty(), target.types, target.key)
                    target.stationPrefix ->
                        stationPrefixMatch(prefix, pool ?: candidatesByCityAndFamily[prefix to family].orEmpty(), target.types, rawCode)
                    else -> matchInCity(prefix, terminal, rawCode, family, pool)
                } ?: continue
                if (match == null || m.isBetterThan(match)) match = m
            }
            if (match == null) continue
            // 同等时保留靠前的目标；fallbackBelow 目标命中即取代
            if (fallbackBelow != null || best == null || match.isBetterThan(best)) best = match
        }
        return best?.resolution?.toEntry(plan.label)
    }

    /**
     * 目标要查的前缀桶及候选。按前缀：该桶全部设备（null = 桶的默认候选）；
     * 按城市：同码桶在前，再加含该城市 TU 设备的其他前缀桶，每桶只留 city_id 为该城市的设备。
     */
    private fun targetBuckets(
        target: TuLineRules.Target,
        family: TuTransitFamily?
    ): List<Pair<String, List<StationResolution>?>> {
        // 显式类型的精确键优先于 subtype 推断（上海轮渡也写公交 02）。先按类型筛选，
        // 避免同码公交与轮渡在预建的无类型索引里一起被去重；keyMatch 仍检查唯一性。
        val types = target.types
        if (target.keyMode && types != null && target.family == null) {
            val prefixes = if (target.byCity) setOf(target.code) + tuPrefixesByCity[target.code].orEmpty().sorted()
                else setOf(target.code)
            return prefixes.map { prefix ->
                prefix to resolutionsByCity[prefix].orEmpty().filter {
                    acceptsMapping("TU", it) && it.transitType in types && (!target.byCity || it.cityCode == target.code)
                }
            }
        }
        if (!target.byCity) return listOf(target.code to null)
        return (listOf(target.code) + tuPrefixesByCity[target.code].orEmpty().sorted()).distinct().mapNotNull { prefix ->
            candidatesByCityAndFamily[prefix to family].orEmpty()
                .filter { it.cityCode == target.code }
                .takeIf { it.isNotEmpty() }
                ?.let { prefix to it }
        }
    }

    private fun CityMatch.isBetterThan(other: CityMatch): Boolean = isBetterTuCandidate(
        length = matchedLength, aligned = aligned, nonZeroLength = nonZeroLength, index = matchedIndex,
        bestLength = other.matchedLength, bestAligned = other.aligned,
        bestNonZeroLength = other.nonZeroLength, bestIndex = other.matchedIndex
    )

    /**
     * 站码前缀匹配：设备码去前缀后须为 raw 的 line+station 段（前 8 位）的前缀，取最长设备码。
     * 只在段开头匹配，避免短码在段内任意位置误命中（绍兴城际短码）。
     */
    private fun stationPrefixMatch(
        prefix: String,
        candidates: List<StationResolution>,
        types: Set<String>?,
        rawCode: String?
    ): CityMatch? {
        if (rawCode.isNullOrEmpty()) return null
        val stationCodePrefix = rawCode.take(TU_LINE_STATION_LENGTH)
        val hit = candidates
            .filter { (types == null || it.transitType in types) && stationCodePrefix.startsWith(it.deviceCode.drop(4)) }
            .maxByOrNull { it.deviceCode.length } ?: return null
        val pattern = hit.deviceCode.drop(4)
        return CityMatch(hit, prefix.length, pattern.length, true, pattern.count { it != '0' })
    }

    /**
     * 查找键精确匹配：设备码去前缀后须等于规则从记录切片拼出的键（线路、站点字段不相邻时用，如贵阳地铁）。
     * 同键多行（类型 / 站点不同）不猜测。
     */
    private fun keyMatch(
        prefix: String,
        candidates: List<StationResolution>,
        types: Set<String>?,
        key: String?
    ): CityMatch? {
        if (key.isNullOrEmpty()) return null
        val hit = candidates
            .filter { (types == null || it.transitType in types) && it.deviceCode.length > 4 && it.deviceCode.drop(4) == key }
            .distinctBy { Triple(it.lineId, it.stationId, it.transitType) }
            .singleOrNull() ?: return null
        return CityMatch(hit, prefix.length, key.length, true, key.count { it != '0' })
    }

    internal data class CityMatch(
        val resolution: StationResolution,
        val matchedIndex: Int,
        val matchedLength: Int,
        val aligned: Boolean,
        val nonZeroLength: Int,
        val spRule: String? = null
    )

    /** 连表取优：长度 → 末尾对齐 → 起始位置 → 非0字符长度。 */
    private fun pickBetter(a: CityMatch?, b: CityMatch?, preferCity: String): CityMatch? {
        if (a == null) return b
        if (b == null) return a
        if (isBetterTuCandidate(
                length = a.matchedLength,
                aligned = a.aligned,
                nonZeroLength = a.nonZeroLength,
                index = a.matchedIndex,
                bestLength = b.matchedLength,
                bestAligned = b.aligned,
                bestNonZeroLength = b.nonZeroLength,
                bestIndex = b.matchedIndex
            )
        ) return a
        if (isBetterTuCandidate(
                length = b.matchedLength,
                aligned = b.aligned,
                nonZeroLength = b.nonZeroLength,
                index = b.matchedIndex,
                bestLength = a.matchedLength,
                bestAligned = a.aligned,
                bestNonZeroLength = a.nonZeroLength,
                bestIndex = a.matchedIndex
            )
        ) return b
        return if (a.resolution.cityCode == preferCity) a else b
    }

    /** TU 1E 原始码中 line(4)+station(4) 段长度；轨道映射只能在此段内命中。 */
    private const val TU_LINE_STATION_LENGTH = 8

    /**
     * TU 纠错编号规范化：轨道类型只在 line+station 段（前 8 位）内匹配，
     * 更长的编号（如「报告」默认填入的 1E 第 10..17 字节）永远命中不了，截到 8 位。
     */
    fun normalizeTuOverrideCode(code: String, type: String?): String =
        if (code.length > TU_LINE_STATION_LENGTH && matchesTuTransitFamily(type, TuTransitFamily.RAIL)) {
            code.take(TU_LINE_STATION_LENGTH)
        } else code

    /** TU 匹配顺序固定为重叠长度、末尾对齐、起始位置、非0字符长度。 */
    private fun matchInCity(
        effectiveCity: String,
        terminal: String,
        rawCode: String?,
        expectedFamily: TuTransitFamily?,
        /** 限定候选（按城市查找时为该桶内该城市的设备）；null = 桶的全部候选 */
        pool: List<StationResolution>? = null
    ): CityMatch? {
        val isSZ = effectiveCity == "5180"
        val rawMatch = if (!rawCode.isNullOrEmpty() && (!isSZ || expectedFamily == TuTransitFamily.BUS)) {
            longestTuMatch(
                effectiveCity,
                rawCode,
                expectedFamily,
                null,
                candidates = pool,
                railWindow = TU_LINE_STATION_LENGTH
            )
        } else null
        val terminalMatch = if (isSZ && terminal.isNotEmpty()) {
            longestTuMatch(
                effectiveCity,
                terminal,
                expectedFamily,
                null,
                minLength = 1,
                requireTailAlignment = false,
                candidates = pool
            )
        } else null
        if (rawMatch != null || terminalMatch != null) {
            return when {
                rawMatch == null -> terminalMatch
                terminalMatch == null -> rawMatch
                else -> pickBetter(rawMatch, terminalMatch, effectiveCity)
            }
        }
        if (!isSZ && terminal.isNotEmpty()) {
            longestTuMatch(
                effectiveCity,
                terminal,
                expectedFamily,
                null,
                minLength = 8,
                requireTailAlignment = false,
                candidates = pool
            )?.let { return it }
        }
        return null
    }

    internal fun isBetterTuCandidate(
        length: Int,
        aligned: Boolean,
        nonZeroLength: Int,
        index: Int,
        bestLength: Int,
        bestAligned: Boolean,
        bestNonZeroLength: Int,
        bestIndex: Int
    ): Boolean = when {
        length != bestLength -> length > bestLength
        aligned != bestAligned -> aligned
        index != bestIndex -> index < bestIndex
        else -> nonZeroLength > bestNonZeroLength
    }

    /**
     * 数据库设备码按两位 BCD 单元的末端对齐：模式末位必须落在字节边界。
     * 保留原始字段后续内容，避免把 `306901000` 等仍带有效编码的数据误判为填充。
     *
     * 返回最靠右的有效模式在 [body] 中的起点；无末端对齐匹配时返回 -1。
     */
    internal fun tuTailAlignedPatternIndex(pattern: String, body: String): Int {
        var index = body.lastIndexOf(pattern)
        while (index >= 0) {
            if ((index + pattern.length) % 2 == 0) return index
            index = body.lastIndexOf(pattern, index - 1)
        }
        return -1
    }

    internal fun longestTuMatch(
        prefix: String,
        body: String,
        expectedFamily: TuTransitFamily?,
        spRule: String?,
        minLength: Int = 1,
        requireTailAlignment: Boolean = true,
        candidates: List<StationResolution>? = null,
        railWindow: Int? = null
    ): CityMatch? {
        var best: StationResolution? = null
        var bestIndex = Int.MAX_VALUE
        var bestLength = 0
        var bestAligned = false
        var bestNonZeroLength = 0
        val eligible = candidates?.let { unambiguousCandidates(it, expectedFamily) }
            ?: candidatesByCityAndFamily[prefix to expectedFamily].orEmpty()
        for (resolution in eligible) {
            // 轨道映射只允许命中 line+station 段（body 前 railWindow 位），公交仍可在整段内匹配。
            val searchBody = if (railWindow != null && matchesTuTransitFamily(resolution.transitType, TuTransitFamily.RAIL)) {
                body.take(railWindow)
            } else body
            val dev = resolution.deviceCode
            val patterns = if (dev.startsWith(prefix)) {
                listOf(dev, dev.removePrefix(prefix)).distinct()
            } else {
                listOf(dev)
            }
            for (pattern in patterns) {
                if (pattern.length < minLength) continue
                val bodyIndex = if (requireTailAlignment) {
                    tuTailAlignedPatternIndex(pattern, searchBody)
                } else {
                    searchBody.indexOf(pattern)
                }
                if (bodyIndex < 0) continue
                val index = prefix.length + bodyIndex
                val aligned = requireTailAlignment || bodyIndex % 2 == 0
                val nonZeroLength = pattern.count { it != '0' }
                val better = isBetterTuCandidate(
                    length = pattern.length,
                    aligned = aligned,
                    nonZeroLength = nonZeroLength,
                    index = index,
                    bestLength = bestLength,
                    bestAligned = bestAligned,
                    bestNonZeroLength = bestNonZeroLength,
                    bestIndex = bestIndex
                )
                if (better) {
                    best = resolution
                    bestIndex = index
                    bestLength = pattern.length
                    bestAligned = aligned
                    bestNonZeroLength = nonZeroLength
                }
            }
        }
        return best?.let {
            CityMatch(
                resolution = it,
                matchedIndex = bestIndex,
                matchedLength = bestLength,
                aligned = bestAligned,
                nonZeroLength = bestNonZeroLength,
                spRule = spRule
            )
        }
    }

    internal fun matchesTuTransitFamily(
        type: String?,
        expectedFamily: TuTransitFamily
    ): Boolean {
        val normalized = type?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (expectedFamily) {
            TuTransitFamily.BUS -> normalized.contains("公交") || normalized.contains("brt") ||
                normalized.contains("bus") || normalized.contains("有轨电车") ||
                normalized.contains("tram")
            TuTransitFamily.RAIL -> normalized.contains("地铁") || normalized.contains("城际") ||
                normalized.contains("轨") || normalized.contains("metro") ||
                normalized.contains("subway") || normalized.contains("tram") ||
                normalized.contains("rail") || normalized == "train" ||
                normalized.contains("磁浮") || normalized.contains("maglev")
        }
    }

    /** subtype 先过滤类型；剩下仍重码的候选不按加载顺序猜测，继续使用较短的明确映射。 */
    internal fun unambiguousCandidates(
        candidates: List<StationResolution>,
        expectedFamily: TuTransitFamily? = null
    ): List<StationResolution> = candidates
        .filter { expectedFamily == null || matchesTuTransitFamily(it.transitType, expectedFamily) }
        .groupBy { it.deviceCode }
        .values
        .filter { rows -> rows.all { it.transitType == rows.first().transitType } }
        .flatten()

    /** 终端前缀不是城市码；完整终端号跨城市/类型重码时不猜测，深圳 CU 共享规则仍适用。 */
    internal fun uniqueTuFullTerminals(candidates: List<StationResolution>): Map<String, StationResolution> =
        uniqueFullTerminals("TU", candidates.filter { it.deviceCode.all { char -> char in '0'..'9' } })

    /** 4 位前缀 + 12 位终端号的映射，按去前缀后的完整终端号索引；同号多行（跨城/跨类型）不猜测。 */
    internal fun uniqueFullTerminals(standard: String, candidates: List<StationResolution>): Map<String, StationResolution> =
        candidates.filter { acceptsMapping(standard, it) && it.deviceCode.length == 16 }
            .groupBy { it.deviceCode.drop(4) }
            .mapNotNull { (terminal, rows) -> rows.singleOrNull()?.let { terminal to it } }
            .toMap()

    /** 根据 TU subtype 决定设备映射允许的交通类型；未知 subtype 不限制候选。 */
    internal fun tuTransitFamilyForSubtype(subtype: Int): TuTransitFamily? = when (subtype) {
        0x01 -> TuTransitFamily.RAIL
        0x02, 0x13 -> TuTransitFamily.BUS
        else -> null
    }

    /**
     * 前缀分桶 + 最长重叠：只扫 prefix 前缀下的 reader_device，找候选串（prefix+body）里重叠最长的
     * device_code（整码或去前缀码作为候选子串，取最大）。不硬拆 line+station，自然覆盖 4 位 vs 3 位
     * 线路码（1618+0101 → 6180101 → bus 618）与站点 hex 填充（01001B00 → 01001B → 坝头），以及
     * 终端号形态设备（device_code = prefix + 完整终端号，杭州）。同长优先字节对齐：真实站码按字节存
     * （候选串偶数下标 = BCD 字节边界），跨字节伪重叠（如 00131335 里的 0131 与真实站码 1335）同长时不误取。
     * 返回命中设备与重叠长度；无命中返回 null。
     */
    private fun longestOverlap(prefix: String, body: String, standard: String): Pair<StationResolution, Int>? {
        val candidate = prefix + body
        var best: StationResolution? = null
        var bestLen = 0   // 从 0 起，只接受真实重叠（ov>0），避免无重叠时误取第一个设备
        var bestAligned = false
        for (r in unambiguousCandidates(resolutionsByCity[prefix].orEmpty()
            .filter { acceptsMapping(standard, it) })) {
            val dev = r.deviceCode
            if (!dev.startsWith(prefix)) continue
            val devCode = dev.removePrefix(prefix)
            if (devCode.isEmpty()) continue
            val ov = when {
                candidate.contains(dev) -> dev.length            // 整码是候选子串（metro 坝头 602001001B）
                candidate.contains(devCode) -> devCode.length    // 去前缀码是子串（bus 618 / 杭州终端号）
                else -> 0
            }
            if (ov == 0) continue
            // 重叠必须真正压在记录数据（body）一侧：整段都落在城市前缀内的假重叠
            // （如 6510 前缀尾部 "10" 命中 651010）会被当成有效命中，必须过滤。
            // 字节对齐也按 body 坐标判断：body 起始偏移 0，真实站码在偶数偏移；
            // 城市码恒为 4 位（偶数），对 body 内真实匹配等价于旧的全串奇偶判断。
            val idx = candidate.indexOf(devCode)
            if (idx + ov <= prefix.length) continue
            val aligned = idx >= prefix.length && (idx - prefix.length) % 2 == 0
            if (ov > bestLen || (ov == bestLen && aligned && !bestAligned)) {
                bestLen = ov; bestAligned = aligned; best = r
            }
        }
        return best?.let { it to bestLen }
    }

    /**
     * 按数据库 ID 解析线路/站名（跟随界面语言）。
     * lineId 为 null（终端号城市无线路）时退化为按 stationId 解析站名。
     */
    fun entryOf(lineId: Long?, stationId: Long): StationEntry? {
        ensureLoaded()
        val r = lineId?.let { byLineStationId[it to stationId] } ?: byStationId[stationId] ?: return null
        return r.toEntry()
    }

    /**
     * 按 ID 解析完整站点解析结果（含中英文原始名），供全文搜索建立索引；
     * 与 entryOf 不同：不做显示语言回退，直接返回双语数据。无命中返回 null。
     */
    fun resolutionFor(lineId: Long?, stationId: Long?): StationResolution? {
        ensureLoaded()
        if (stationId == null) return null
        return lineId?.let { byLineStationId[it to stationId] } ?: byStationId[stationId]
    }

    /** 站点 WGS84 坐标 (lng, lat)；坐标缺失（未采集）或站点未知返回 null。
     *  站点坐标属于 station 表，与线路无关，按 stationId 直接查。 */
    fun coordsOf(stationId: Long?): Pair<Double, Double>? {
        if (stationId == null) return null
        ensureLoaded()
        val r = byStationId[stationId] ?: return null
        val lon = r.longitude ?: return null
        val lat = r.latitude ?: return null
        return lon to lat
    }

    /**
     * 按交易记录中的站名反查本地坐标缓存。站名是主键语义，城市和线路只用于消歧；
     * 这样即使历史记录携带了错误 stationId，也不会直接把相邻站坐标用于路线请求。
     */
    fun coordsByStationName(
        stationName: String,
        cityName: String = "",
        lineName: String = "",
        cityCode: String? = null
    ): Pair<Double, Double>? {
        ensureLoaded()
        val wantedStation = normalizeLookupName(stationName)
        if (wantedStation.isEmpty()) return null
        val stationMatches = byNormalizedStationName[wantedStation]
            .orEmpty()
            .filter { it.longitude != null && it.latitude != null }
        if (stationMatches.isEmpty()) return null

        val cityCodeMatches = cityCode?.let { code ->
            stationMatches.filter { it.cityCode == code }
        }.orEmpty().ifEmpty { stationMatches }
        val wantedCity = normalizeLookupName(cityName)
        val cityMatches = cityCodeMatches.filter { resolution ->
            wantedCity.isNotEmpty() && sequenceOf(resolution.cityName, resolution.cityNameEn)
                .filterNotNull()
                .any { candidate ->
                    val normalized = normalizeLookupName(candidate)
                    normalized == wantedCity || wantedCity.contains(normalized) || normalized.contains(wantedCity)
                }
        }.ifEmpty { stationMatches }

        val wantedLine = normalizeLookupLine(lineName)
        val best = cityMatches.maxWithOrNull(
            compareBy<StationResolution> { resolution ->
                val candidate = normalizeLookupLine(resolution.lineName ?: resolution.lineNameEn.orEmpty())
                if (wantedLine.isNotEmpty() && candidate.isNotEmpty() &&
                    (candidate == wantedLine || candidate.contains(wantedLine) || wantedLine.contains(candidate))
                ) 1 else 0
            }.thenBy { if (it.lineId != null) 1 else 0 }
        ) ?: return null
        return best.longitude!! to best.latitude!!
    }

    private fun normalizeLookupName(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace(lookupParentheticalRegex, "")
        .replace(lookupBracketedRegex, "")
        .replace(lookupSeparatorRegex, "")
        .removeSuffix("↑")
        .removeSuffix("↓")
        .removeSuffix("站")

    private fun normalizeLookupLine(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace(lookupParentheticalRegex, "")
        .replace("轨道交通", "")
        .replace("地铁", "")
        .replace(lookupSeparatorRegex, "")

    /** 腾讯路线返回线路名后的颜色补全；按起点站所属城市限制，避免不同城市同名“1号线”串色。 */
    fun lineColorOf(originStationId: Long?, lineName: String): String? {
        if (originStationId == null || lineName.isBlank()) return null
        ensureLoaded()
        val cityId = byStationId[originStationId]?.cityId ?: return null
        val normalized = normalizeLookupLine(lineName)
        lineColorsByCityAndName[cityId to normalized]?.let { return it }
        return lineColorsByCityAndName.entries
            .asSequence()
            .filter { it.key.first == cityId }
            .filter { (key, _) ->
                val candidate = key.second
                minOf(candidate.length, normalized.length) >= 2 &&
                    (candidate.contains(normalized) || normalized.contains(candidate))
            }
            .maxByOrNull { it.key.second.length }
            ?.value
    }

    /**
     * 非 TU 卡种（YCT/SZT/CU/苏州/天府通）的站点解析（简化：前缀分桶 + 最长重叠）。
     *
     * 0x18 记录 [10..16)：部分协议前 4 位为城市/网络前缀（广州 YCT 0100、深圳 5180…），
     * TU 也可能整段都是终端号，不含城市码。
     * 按前缀分桶到该前缀下全部 reader_device，对整段 code（= prefix + 剩余）做最长重叠（同长优先
     * 字节对齐）；未知前缀在该规则下无命中。
     * TU 前缀匹配未命中时，再按完整 12 位终端号匹配全库唯一映射，城市取命中设备所属城市。
     *
     * @param standard 卡种标识（"TU"/"CU"/"YCT"/"SZT"/"SUXIN"/"SZTK"/"TFT"）；SZT 启用深圳 Terminal 特殊匹配
     * @param cityCode 交易城市码（与 code 前 4 位同源，保留签名兼容）
     * @param code     记录 [10..16) 的 hex 串（12 位，含前缀/终端字段）
     * @param terminal 记录 [10..16) 的 BCD 串（与 code 同字节，保留签名兼容）
     */
    fun resolveByStandard(
        standard: String,
        cityCode: String,
        code: String,
        terminal: String
    ): StationEntry? {
        ensureLoaded()
        // 完整终端号精确命中比任何前缀分桶重叠都具体（纠错常以"城市前缀 + 完整 Terminal"登记），优先采用
        if (standard != "TU") {
            byFullTerminal[cityProtocol(standard)]?.get(code)?.let {
                return it.toEntry(if (standard == "SZT") SP_RULE_SHENZHEN else null)
            }
        }
        if (standard == "SZT") {
            resolveShenzhenTerminal(code, terminal)?.let { return it }
        }

        val prefix = if (code.length >= 4) code.substring(0, 4) else code
        val body = if (code.length > 4) code.substring(4) else code
        if (body.isEmpty()) return null
        longestOverlap(prefix, body, standard)?.first?.let { return it.toEntry() }
        if (standard == "TU") {
            byTuFullTerminal[code]?.let { return it.toEntry() }
            // 非 4131 号段的 TU 0x18 终端号是当地 CU 体系设备（如上海地铁 2000…）：
            // TU 映射未命中时按 CU 映射做同城最长重叠（与下方 CU→TU 4131 回落对称）。
            if (!code.startsWith(TU_TERMINAL_SERIES)) {
                longestOverlap(prefix, body, "CU")?.first?.let { return it.toEntry() }
            }
            return null
        }
        // 双钱包卡会把同一笔 TU 交易同时写进 CU 钱包 0x18；TU 一侧轮换掉后只剩 CU 副本。
        // 4131 是 TU 终端号系列（CU 设备无此号段），CU 未命中时只按完整 12 位终端号精确匹配 TU，不做前缀重叠。
        if (standard == "CU" && code.startsWith(TU_TERMINAL_SERIES)) return byTuFullTerminal[code]?.toEntry()
        return null
    }

    /**
     * 深圳通 SZT 的 0x18 记录：Terminal 前 4 位是保留字段，后续连续内容包含线路/站点码。
     * 交给同城最长重叠匹配，避免跳过中间字节后把后面的终端序号误当成站点码。
     */
    private fun resolveShenzhenTerminal(code: String, terminal: String): StationEntry? {
        val body = when {
            code.length > 4 -> code.substring(4)
            terminal.length > 4 -> terminal.substring(4)
            else -> ""
        }
        if (body.isEmpty()) return null
        return longestOverlap("5180", body, "CU")?.first?.toEntry(SP_RULE_SHENZHEN)
    }

    /**
     * 旧版本持久化数据修复：按 "线路 站点" 组合串（中或英）反查解析结果，
     * 用于恢复丢失的 lineId/stationId，并修正按空格误拆导致线路/站名错位的数据。
     */
    fun resolveByCombined(combined: String): StationEntry? {
        ensureLoaded()
        val clean = combined.replace(Regex(" [↑↓]$"), "").trim()
        if (clean.isEmpty()) return null
        val r = byCombinedZh[clean] ?: byCombinedEn[clean] ?: return null
        return r.toEntry()
    }

    /** 旧版本持久化数据修复：按站名（中或英）反查解析结果，用于补回丢失的 stationId */
    fun resolveByStationName(name: String): StationEntry? {
        ensureLoaded()
        val clean = name.replace(Regex(" [↑↓]$"), "").trim()
        if (clean.isEmpty()) return null
        val r = byStationNameZh[clean] ?: byStationNameEn[clean] ?: return null
        return r.toEntry()
    }

    /** CSV Type 列 -> 界面交通类型标签（跟随显示语言）：已知类型给译名，未知类型透传数据库原始串 */
    fun transitTypeLabel(type: String?): String {
        if (type.isNullOrEmpty()) return ""
        if (!useEnglish()) return type
        return when (type) {
            "地铁" -> "Metro"
            "BRT", "公交", "bus" -> "Bus"
            "有轨电车" -> "Tram"
            "城际" -> "Intercity"
            "单轨" -> "Monorail"
            "轻轨" -> "Light Rail"
            "快轨" -> "Express Rail"
            "铁路" -> "Railway"
            "磁浮" -> "Maglev"
            "train" -> "Rail"
            "bike", "自行车" -> "Bike"
            "轮渡" -> "Ferry"
            "出租车" -> "Taxi"
            "购物" -> "Retail"
            "加油站" -> "Gas Station"
            "停车场" -> "Parking"
            "高速公路" -> "Toll Road"
            "定制公交" -> "Customized Bus"
            "地铁服务中心" -> "Metro Service Center"
            "交通卡服务站" -> "Card Service Center"
            "充值" -> "Recharge"
            "自助充值" -> "Self-service Recharge"
            "网上充值" -> "Online Recharge"
            else -> type
        }
    }

    /** 站点/线路名跟随界面语言：中文界面用中文名，其他语言优先英文名 */
    private fun useEnglish(): Boolean = !AppLanguage.isChinese()

    /** TU 交易的查找计划（line_rules.json 求解）；先载入规则。见 [TuLineRules.solve]。 */
    internal fun tuPlan(journey: ByteArray?, fare: ByteArray?): TuLineRules.Plan? {
        ensureLoaded()
        return TuLineRules.solve(journey, fare)
    }

    /** TU 1E 记录按 line_rules.json 推算的公交线路号及命中标记；无规则或不命中返回 null。 */
    internal fun tuRuleMatch(record: ByteArray, plan: TuLineRules.Plan? = null, fare: ByteArray? = null): TuLineRules.Match? {
        ensureLoaded()
        return if (plan != null) TuLineRules.match(plan, record, fare) else TuLineRules.match(record, fare)
    }

    /** DB 解析结果 -> 对外 StationEntry，线路/站点名按显示语言回退，并携带 ID。
     *  空站名/空线路名的大类 fallback 设备 → 站名回退到线路名或交通类型（空串也要兜底，不能用 ?: 只对 null 生效） */
    private fun StationResolution.toEntry(spRule: String? = null): StationEntry {
        val useEn = useEnglish()
        val line = if (useEn) lineNameEn ?: lineName else lineName ?: lineNameEn
        val station = sequenceOf(
            if (useEn) stationNameEn ?: stationName else stationName,
            line,
            transitType
        ).firstOrNull { !it.isNullOrEmpty() } ?: ""
        return StationEntry(
            code = deviceCode,
            type = transitType,
            line = line ?: "",
            station = station,
            lineColor = lineColor,
            lineId = lineId,
            stationId = stationId,
            cityCode = cityCode,
            spRule = spRule
        )
    }

    /** 在线更新站名映射表后清空内存索引并从新库重新载入（调用方需先完成 DB 文件替换；城市边界资产保留） */
    fun reload() {
        synchronized(loadLock) {
            cityInfos.clear()
            protocolCityCodes.clear()
            byDeviceCode.clear()
            byTuFullTerminal.clear()
            byFullTerminal.clear()
            byStationId.clear()
            byLineStationId.clear()
            byCombinedZh.clear()
            byCombinedEn.clear()
            byStationNameZh.clear()
            byStationNameEn.clear()
            byNormalizedStationName.clear()
            lineColorsByCityAndName.clear()
            resolutionsByCity.clear()
            candidatesByCityAndFamily.clear()
            tuPrefixesByCity.clear()
            loaded = false
            ensureLoaded()
        }
    }

    /** 首次访问时一次性载入 DB 数据（双检锁；失败则保持空索引，读卡链路降级为"未知"） */
    private fun ensureLoaded() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return@ensureLoaded
            try {
                val ctx = appContext ?: return@ensureLoaded
                // 线路规则与 transit.db 同周期载入（reload 时一并刷新，独立文件不受库加载失败影响）
                try {
                    LineRulesStore.load(ctx)
                } catch (e: Exception) {
                    Log.w("TransitData", "line_rules load failed", e)
                }
                runBlocking {
                    val dao = AppDatabase.get(ctx).transitDao()
                    val cities = dao.getAllCities()
                    for (c in cities) {
                        cityInfos[c.cityCode] = CityInfo(c.cityName, c.cityNameEn)
                    }
                    val cityCodesById = cities.associate { it.cityId to it.cityCode }
                    for (mapping in dao.getProtocolCityCodes()) {
                        cityCodesById[mapping.cityId]?.let { code ->
                            protocolCityCodes[mapping.protocol to mapping.code] = code
                        }
                    }
                    val resolutions = dao.getAllResolutions()
                    byTuFullTerminal.putAll(uniqueTuFullTerminals(resolutions))
                    for (protocol in resolutions.mapTo(mutableSetOf()) { cityProtocol(it.standard) } - "TU") {
                        byFullTerminal[protocol] = uniqueFullTerminals(protocol, resolutions)
                    }
                    val indexedLines = hashSetOf<Long>()
                    val normalizedNames = hashMapOf<String, String>()
                    for (r in resolutions) {
                        byDeviceCode.getOrPut(r.deviceCode, ::mutableListOf).add(r)
                        r.stationId?.let { byStationId[it] = r }
                        r.lineId?.let { lid -> r.stationId?.let { byLineStationId[lid to it] = r } }
                        if (!r.lineColor.isNullOrBlank() && r.lineId != null && indexedLines.add(r.lineId)) {
                            r.lineName?.takeIf { it.isNotBlank() }?.let { name ->
                                lineColorsByCityAndName.putIfAbsent(r.cityId to normalizeLookupLine(name), r.lineColor)
                            }
                            r.lineNameEn?.takeIf { it.isNotBlank() }?.let { name ->
                                lineColorsByCityAndName.putIfAbsent(r.cityId to normalizeLookupLine(name), r.lineColor)
                            }
                        }
                        byCombinedZh["${r.lineName ?: ""} ${r.stationName ?: ""}".trim()] = r
                        byCombinedEn[
                            "${r.lineNameEn ?: r.lineName ?: ""} ${r.stationNameEn ?: r.stationName ?: ""}".trim()
                        ] = r
                        // 同名站多线路时优先保留带线路的一例（旧数据无线路时也能反查）
                        if (!r.stationName.isNullOrEmpty()) {
                            byStationNameZh.putIfAbsent(r.stationName, r)
                        }
                        if (!r.stationNameEn.isNullOrEmpty()) {
                            byStationNameEn.putIfAbsent(r.stationNameEn, r)
                        }
                        // 反查只使用带坐标的行。同站多终端复用规范化结果，保留候选顺序。
                        if (r.longitude != null && r.latitude != null) {
                            val zh = r.stationName?.let { normalizedNames.getOrPut(it) { normalizeLookupName(it) } }
                            val en = r.stationNameEn?.let { normalizedNames.getOrPut(it) { normalizeLookupName(it) } }
                            if (!zh.isNullOrEmpty()) byNormalizedStationName.getOrPut(zh, ::mutableListOf).add(r)
                            if (!en.isNullOrEmpty() && en != zh) byNormalizedStationName.getOrPut(en, ::mutableListOf).add(r)
                        }
                        resolutionsByCity.getOrPut(r.deviceCode.take(4), ::mutableListOf).add(r)
                        if (acceptsMapping("TU", r)) {
                            tuPrefixesByCity.getOrPut(r.cityCode, ::mutableSetOf).add(r.deviceCode.take(4))
                        }
                    }
                    for ((city, candidates) in resolutionsByCity) {
                        for (family in listOf(null, TuTransitFamily.RAIL, TuTransitFamily.BUS)) {
                            candidatesByCityAndFamily[city to family] = tuCandidates(candidates, family)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("TransitData", "DB load failed", e)
            } finally {
                loaded = true
            }
        }
    }

    /** 加载 IIN -> 卡名映射（cardname-tu.csv），Name 列非空的才入库 */
    private fun loadCardNames() {
        val ctx = appContext ?: return
        for (row in readCsv("$ROOT/TU/cardname-tu.csv")) {
            if (row.size < 2) continue
            val iin = row[0].trim()
            val issuer = row[1].trim()
            val name = row.getOrNull(2)?.trim().orEmpty()
            if (iin.isEmpty() || iin == "IIN") continue
            if (issuer.isNotEmpty()) iinIssuers[iin] = issuer
            if (name.isNotEmpty()) iinNames[iin] = name
        }
    }

    private fun readCsv(path: String): List<List<String>> {
        val ctx = appContext ?: return emptyList()
        return try {
            ctx.assets.open(path).bufferedReader().use { reader ->
                reader.lineSequence().mapNotNull { line ->
                    if (line.isBlank()) null else splitCsv(line)
                }.toList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 简单 CSV 行切分：逗号分隔，处理带引号的字段与转义引号 */
    private fun splitCsv(line: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuote = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> {
                    if (inQuote && i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"'); i++
                    } else {
                        inQuote = !inQuote
                    }
                }
                c == ',' && !inQuote -> {
                    out.add(sb.toString()); sb.setLength(0)
                }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

}
