package com.example.nfctransit.data

import com.example.nfctransit.ApduUtil
import com.example.nfctransit.BerTlv
import com.example.nfctransit.CardProfiles
import com.example.nfctransit.model.CanonicalTransaction
import com.example.nfctransit.model.MonthAccumSpec
import com.example.nfctransit.model.RawHexBlock
import com.example.nfctransit.model.TransitDirection
import java.security.MessageDigest
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 交易解码器（纯函数）：从原始 hex 记录解码交易。
 * 读卡时（decodeCard）与启动渲染（decodeArchive）共用同一解析路径，避免两套解析不一致。
 *
 * 解析逻辑迁移自 TransitCardReader：SFI 0x1E 建 终端→站点 映射表、0x18 主交易解析、
 * LNT 无年份字段的年份推断（统计月份锚点 + 记录连续性）、1E/18 按时间戳合并去重、
 * 充值/空槽过滤、城市码与站点名解析（TransitData）。
 */
object RecordDecoder {

    /** 读卡时带槽位的原始记录；recNo 是卡内物理循环槽位，LNT 年份推断按 recNo 顺序处理 */
    data class ZoneRecord(
        val sfi: Int,
        val recNo: Int,
        val protocol: String,  // 由 selectedAid 推出的协议标签（LNT/TU/CU/SZT/TFT…）— 双协议卡区分钱包
        val hex: String,
        val logFormat: String? = null,
        val selectedAid: String = ""  // 读出该记录的应用 AID
    )

    /**
     * 归档行的解码输入：仓库按 app_id 关联出应用 AID（解码协议由 AID 推出），
     * EC 日志行附带所属应用该文件的 DOL（raw_records rec_no=0）。
     */
    data class ArchivedRecord(
        val sfi: Int,
        val selectedAid: String,
        val hex: String,
        val resolvedDate: String,
        val logFormat: String? = null
    )

    /** EC 日志文件的 DOL：rec_no=0 保存 GET DATA 9F4F/DF4F 响应，按 (AID, SFI) 索引。 */
    fun ecLogFormats(records: List<RawRecord>): Map<Pair<String, Int>, String> =
        records.filter { it.selectedAid.equals(CardProfiles.TU_EC_AID, true) && it.recNo == 0 }
            .associate { (it.selectedAid.uppercase() to it.sfi) to it.hex }

    /** EC recNo=0 retains GET DATA log format, rather than a transaction. */
    fun transactionRecords(cardType: String, records: List<RawRecord>): List<ZoneRecord> {
        // 未知卡只有原始数据；八达通交易记录加密不可读，卡内仅余额块
        if (cardType == CardProfiles.UNKNOWN.cardType || cardType == CardProfiles.OCTOPUS.cardType) return emptyList()
        // 交易 SFI 按记录所属应用确定
        val formats = ecLogFormats(records)
        return records.mapNotNull { raw ->
            if (CardProfiles.isUnknownApp(raw.selectedAid)) {
                null  // 未知应用的文件只在原始数据块展示
            } else if (raw.selectedAid.equals(CardProfiles.TU_EC_AID, true)) {
                if (raw.recNo == 0) return@mapNotNull null
                if (raw.sfi == 0x1E) return@mapNotNull ZoneRecord(raw.sfi, raw.recNo, "TU", raw.hex, selectedAid = raw.selectedAid)
                val format = formats[raw.selectedAid.uppercase() to raw.sfi] ?: return@mapNotNull null
                ZoneRecord(raw.sfi, raw.recNo, "TU", raw.hex, format, raw.selectedAid)
            } else {
                if (raw.sfi in CardProfiles.transactionSfisForAid(raw.selectedAid) && raw.sfi !in setOf(0x0B, 0x0C)) {
                    ZoneRecord(raw.sfi, raw.recNo, raw.protocol, raw.hex, selectedAid = raw.selectedAid)
                } else null
            }
        }
    }

    /** 站点解析条目（站点/线路/方向/ID/命中设备码）。 */
    private data class StationRef(
        val station: String,
        val line: String,
        val transitType: String,
        val direction: TransitDirection? = null,
        /** 命中 reader_device 的原始 Type，用于与 LNT type/subtype 进行语义兼容判断。 */
        val mappingTransitType: String? = null,
        val lineColor: String? = null,
        val lineId: Long? = null,
        val stationId: Long? = null,
        val cityCode: String? = null,
        val deviceCode: String? = null,
        val spRule: String? = null
    )

    /** 设备映射与 LNT type/subtype 的类型兼容类别；仅闸机轨道交通有进出站方向。 */
    private enum class TransitCategory { GATED_RAIL, BUS, CONVENIENCE }

    /** LNT 0x18 原始交易类型覆盖；type/subtype 均按记录中的十六进制字节比较。 */
    private data class LntType(
        val transitType: String,
        val category: TransitCategory,
        val direction: TransitDirection? = null
    )

    private fun resolveLntType(typeByte: Int, subtype: Int?, mappingTransitType: String?): LntType? {
        return when {
            // YCT 09/17、09/31 可用于公交：命中公交映射就按公交解释，不标出站。
            // 未命中时保留原有的地铁出站兜底；其它已命中类型仍由设备映射优先决定。
            typeByte == 0x09 && (subtype == 0x31 || subtype == 0x17) ->
                if (mappingCategory(mappingTransitType) == TransitCategory.BUS) {
                    LntType("公交", TransitCategory.BUS)
                } else {
                    LntType("地铁", TransitCategory.GATED_RAIL, TransitDirection.EXIT)
                }
            typeByte == 0x09 && subtype == 0x11 ->
                LntType("地铁", TransitCategory.GATED_RAIL, TransitDirection.ENTRY)
            typeByte == 0x06 && subtype == 0x17 ->
                LntType("便利店", TransitCategory.CONVENIENCE)
            else -> null
        }
    }

    private fun mappingCategory(type: String?): TransitCategory? = when (type) {
        "地铁", "城际" -> TransitCategory.GATED_RAIL
        "公交", "BRT", "bus" -> TransitCategory.BUS
        "便利店" -> TransitCategory.CONVENIENCE
        else -> null
    }

    internal fun lntFareUsesSeconds(terminal: String, mappingTransitType: String?, lastByte: Int): Boolean =
        terminal.length > 4 && terminal[4] != '0' && mappingTransitType != "地铁" &&
            lastByte != 0x17 && lastByte != 0x31

    /** TU 1E 终端映射及旅程；余额只保留在旅程自身。 */
    private class TuMap(
        val stationMap: Map<String, StationRef>,
        val journey: List<CanonicalTransaction>,
        /** 卡所在城市码（取时间戳最新的一条 0x1E 记录 [32..34)）；TU 0x18 记录城市码无效（其 [10..12) 是终端号前缀） */
        val cardCityCode: String? = null
    )

    /**
     * 解码结果：
     * display = 合并/排序后用于展示的交易；
     * archive = 全部交易区原始记录（0x1E 旅程 + 0x18/附加区，含各自解析日期/余额），
     *           用于落库归档——0x1E 即使与 0x18 合并展示也必须归档，否则渲染时无法重建终端映射/城市码。
     */
    data class DecodeResult(
        val display: List<CanonicalTransaction>,
        val archive: List<CanonicalTransaction>
    )

    /**
     * 读卡时解码：从本次读到的原始记录生成交易（含 LNT 年份推断与余额匹配）。
     * @param statsMonth LNT 统计月份 YYYYMM（SFI 08 rec1），年份锚点
     * @param lntIssueDate LNT 发卡日期 yyyyMMdd（见 [lntIssueDate]），推断年份的下界
     */
    fun decodeCard(
        cardType: String,
        records: List<ZoneRecord>,
        statsMonth: Int?,
        currentYear: Int,
        lntIssueDate: String? = null
    ): DecodeResult {
        return when (cardType) {
            "TU" -> {
                val tu = buildTuMap(records)
                val fare = parseFareRecords(records, "TU", tu, currentYear, null)
                val display = mergeForDisplay(mergeJourneyAndFare(tu.journey, fare)).sortedWith(
                    compareByDescending<CanonicalTransaction> { it.date + it.time }.thenByDescending { it.sequence }
                )
                DecodeResult(display, tu.journey + fare)
            }
            "YCT" -> {
                // 双协议卡：LNT 钱包 + TU 钱包（协议标签区分）
                val lntRecords = records.filter { it.protocol == "LNT" }
                val tuRecords = records.filter { it.protocol == "TU" }

                // LNT 交易（无年份，年份用统计月份/连续性推断）
                val lnt = if (lntRecords.isEmpty()) emptyList() else parseFareRecords(lntRecords, "LNT", TuMap(emptyMap(), emptyList()),
                    currentYear, statsMonth, lntIssueDate = lntIssueDate
                )

                // TU 钱包：1E 映射表 + 18 主交易 + 旅程合并
                val tu = buildTuMap(tuRecords)
                val tuFare = if (tuRecords.isEmpty()) emptyList() else parseFareRecords(tuRecords, "TU", tu, currentYear, null
                )
                val tuMerged = mergeJourneyAndFare(tu.journey, tuFare)

                val display = mergeForDisplay(lnt + tuMerged).sortedWith(
                    compareByDescending<CanonicalTransaction> { it.date + it.time }.thenByDescending { it.sequence }
                )
                DecodeResult(display, lnt + tu.journey + tuFare)
            }
            "CU", "MPASS" -> {
                val cuRecords = records.filter { it.protocol == CardProfiles.primaryProtocol(cardType) }
                val tuRecords = records.filter { it.protocol == "TU" }
                val cu = parseFareRecords(cuRecords, CardProfiles.primaryProtocol(cardType),
                    TuMap(emptyMap(), emptyList()), currentYear, null
                )
                val tu = buildTuMap(tuRecords)
                val tuFare = if (tuRecords.isEmpty()) emptyList() else parseFareRecords(tuRecords, "TU", tu, currentYear, null
                )
                val tuMerged = mergeJourneyAndFare(tu.journey, tuFare)
                val display = mergeForDisplay(cu + tuMerged).sortedWith(
                    compareByDescending<CanonicalTransaction> { it.date + it.time }.thenByDescending { it.sequence }
                )
                DecodeResult(display, cu + tu.journey + tuFare)
            }
            "SZT" -> {
                val sztRecords = records.filter { it.protocol == "SZT" }
                val tuRecords = records.filter { it.protocol == "TU" }
                val szt = parseFareRecords(sztRecords, "SZT", TuMap(emptyMap(), emptyList()),
                    currentYear, null
                )
                val tu = buildTuMap(tuRecords)
                val tuFare = if (tuRecords.isEmpty()) emptyList() else parseFareRecords(tuRecords, "TU", tu, currentYear, null
                )
                val tuMerged = mergeJourneyAndFare(tu.journey, tuFare)
                val display = mergeForDisplay(szt + tuMerged).sortedWith(
                    compareByDescending<CanonicalTransaction> { it.date + it.time }.thenByDescending { it.sequence }
                )
                DecodeResult(display, szt + tu.journey + tuFare)
            }
            else -> {
                // 通用（CU/TFT/SUXIN/SZTK）：18 + 附加区，按内容去重后按时间倒序
                val fare = parseFareRecords(records, CardProfiles.primaryProtocol(cardType), TuMap(emptyMap(), emptyList()), currentYear, null)
                val display = mergeForDisplay(fare).sortedWith(
                    compareByDescending<CanonicalTransaction> { it.date + it.time }.thenByDescending { it.sequence }
                )
                DecodeResult(display, fare)
            }
        }
    }

    /**
     * 启动渲染：从交易归档重建交易。
     * resolved_date 保留 LNT 推断年份；余额只取原始记录中实际存在的字段，
     * 不沿用旧版本归档时填充的余额。其余字段从 hex 解析。
     * @param lntIssueDate LNT 发卡日期 yyyyMMdd：早于它的已归档推断日期按年上调（修正旧版推断）
     */
    fun decodeArchive(
        cardType: String,
        rows: List<ArchivedRecord>,
        lntIssueDate: String? = null
    ): List<CanonicalTransaction> {
        if (rows.isEmpty()) return emptyList()
        // EC 日志缺少 DOL 时无法按字段解码，与读卡路径一致只作原始数据保留
        val decodable = rows.filter {
            !it.selectedAid.equals(CardProfiles.TU_EC_AID, true) || it.sfi == 0x1E || it.logFormat != null
        }
        val records = decodable.map {
            ZoneRecord(it.sfi, 0, CardProfiles.protocolForAid(it.selectedAid), it.hex, it.logFormat, it.selectedAid)
        }
        val storedDate = decodable.associate { contentHash(it.hex) to it.resolvedDate }      // 归档：contentHash → 日期

        val base = when (cardType) {
            "TU" -> {
                val tu = buildTuMap(records)
                val fare = parseFareRecords(records, "TU", tu, 0, null, storedDate)
                mergeJourneyAndFare(tu.journey, fare)
            }
            "YCT" -> {
                val lntRecords = records.filter { it.protocol == "LNT" }
                val tuRecords = records.filter { it.protocol == "TU" }
                val lnt = if (lntRecords.isEmpty()) emptyList() else parseFareRecords(lntRecords, "LNT", TuMap(emptyMap(), emptyList()), 0, null, storedDate,
                    lntIssueDate
                )
                val tu = buildTuMap(tuRecords)
                val tuFare = if (tuRecords.isEmpty()) emptyList() else parseFareRecords(tuRecords, "TU", tu, 0, null, storedDate
                )
                lnt + mergeJourneyAndFare(tu.journey, tuFare)
            }
            "CU", "MPASS" -> {
                val cuRecords = records.filter { it.protocol == CardProfiles.primaryProtocol(cardType) }
                val tuRecords = records.filter { it.protocol == "TU" }
                val cu = parseFareRecords(cuRecords, CardProfiles.primaryProtocol(cardType),
                    TuMap(emptyMap(), emptyList()), 0, null, storedDate
                )
                val tu = buildTuMap(tuRecords)
                val tuFare = if (tuRecords.isEmpty()) emptyList() else parseFareRecords(tuRecords, "TU", tu, 0, null, storedDate
                )
                cu + mergeJourneyAndFare(tu.journey, tuFare)
            }
            "SZT" -> {
                val sztRecords = records.filter { it.protocol == "SZT" }
                val tuRecords = records.filter { it.protocol == "TU" }
                val szt = parseFareRecords(sztRecords, "SZT", TuMap(emptyMap(), emptyList()), 0, null,
                    storedDate
                )
                val tu = buildTuMap(tuRecords)
                val tuFare = if (tuRecords.isEmpty()) emptyList() else parseFareRecords(tuRecords, "TU", tu, 0, null, storedDate
                )
                szt + mergeJourneyAndFare(tu.journey, tuFare)
            }
            else -> parseFareRecords(records, CardProfiles.primaryProtocol(cardType), TuMap(emptyMap(), emptyList()), 0, null, storedDate
            )
        }
        return mergeForDisplay(base).sortedWith(compareByDescending<CanonicalTransaction> { it.date + it.time }.thenByDescending { it.sequence })
    }

    /** 多个 canonical 的协议并集（优先用 protocols 集合，空则回退单 protocol），去重保持顺序 */
    fun unionProtocols(vararg ts: CanonicalTransaction): Set<String> {
        val set = LinkedHashSet<String>()
        for (t in ts) {
            if (t.protocols.isNotEmpty()) set.addAll(t.protocols)
            else if (t.protocol.isNotBlank()) set.add(t.protocol)
        }
        return set
    }

    /**
     * 同一内容（content_hash）在不同协议/扇区的变体合并为一条展示，协议取并集：
     * 双协议卡同一条内容在 LNT 0x18 / TU 0x1E 等各存一行，渲染时合并显示。
     */
    fun mergeByIdentity(list: List<CanonicalTransaction>): List<CanonicalTransaction> {
        if (list.size <= 1) return list
        val byId = LinkedHashMap<String, MutableList<CanonicalTransaction>>()
        for (t in list) byId.getOrPut(t.identity) { mutableListOf() }.add(t)
        if (byId.size == list.size) return list
        return byId.values.map { group ->
            if (group.size == 1) group[0]
            else group.reduce(::mergeDisplayVariants)
        }
    }

    /** 展示层合并：同内容或跨应用写入的同一笔交易只保留一条。 */
    fun mergeForDisplay(list: List<CanonicalTransaction>): List<CanonicalTransaction> {
        if (list.size <= 1) return list
        val byKey = LinkedHashMap<DisplayKey, CanonicalTransaction>()
        for (transaction in mergeByIdentity(list)) {
            val exactKey = displayKey(transaction)
            val exact = byKey[exactKey]
            if (exact != null) {
                byKey[exactKey] = mergeDisplayVariants(exact, transaction)
                continue
            }

            byKey[exactKey] = transaction
        }
        return byKey.values.toList()
    }

    private fun displayKey(transaction: CanonicalTransaction) = DisplayKey(
        date = transaction.date,
        time = transaction.time,
        amountFen = transaction.amountFen,
        terminal = transaction.terminal,
        typeHex = transaction.typeHex
    )

    private fun mergeDisplayVariants(
        first: CanonicalTransaction,
        second: CanonicalTransaction
    ): CanonicalTransaction {
        // TU 钱包一侧优先（1E 只存在于 TU 钱包；含 TU 的合并记录纠错标 TU，展示须与其匹配一致），
        // 同为 TU 时带 1E 旅程者优先
        val secondPreferred = compareBy<CanonicalTransaction>({ it.protocol == "TU" }, { it.journeyHex != null })
            .compare(second, first) > 0
        val (preferred, other) = if (secondPreferred) second to first else first to second
        // 展示字段取自 preferred，其记录在前；两侧可能共享同一条记录（如同一 1E 旅程），去重
        return preferred.copy(
            sources = (preferred.sources + other.sources).distinct(),
            protocols = unionProtocols(first, second)
        )
    }

    private data class DisplayKey(
        val date: String,
        val time: String,
        val amountFen: Long?,
        val terminal: String,
        val typeHex: String
    )

    internal fun tuDirectionForType(typeByte: Int, transitType: String? = null): TransitDirection? = when (typeByte) {
        0x01, 0x03 -> TransitDirection.ENTRY
        0x02, 0x04 -> TransitDirection.EXIT
        0x06 -> TransitDirection.ENTRY.takeIf { transitType == "地铁" }
        else -> null
    }

    /** 合肥地铁部分闸机写入的 1E：城市码 3610 且时间戳世纪字节为 0x19。 */
    private fun isHefeiMetroClockRecord(data: ByteArray): Boolean =
        data.size >= 34 && data[25] == 0x19.toByte() && data[32] == 0x36.toByte() && data[33] == 0x10.toByte()

    /**
     * TU 1E 时间戳（yyyyMMddHHmmss）。合肥地铁异常记录把「2000-01-01 00:00 北京时间起的秒数」
     * 当作 Unix 时间格式化写卡，表现为 19xx 年且时钟偏 8 小时，这里加回固定偏移，与 0x18 时间一致。
     * 非法 BCD 保留原值。
     */
    internal fun tuJourneyTimestamp(data: ByteArray): String {
        if (data.size < 32) return ""
        val raw = ApduUtil.bcdToString(data.copyOfRange(25, 32))
        if (!isHefeiMetroClockRecord(data) || raw.length != 14 || !raw.all { it.isDigit() }) return raw
        // 只做墙上时钟平移，用 UTC 计算以避开设备时区与夏令时。
        val format = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        return try {
            format.format(Date(format.parse(raw)!!.time + HEFEI_METRO_CLOCK_OFFSET_MS))
        } catch (_: ParseException) {
            raw
        }
    }

    private const val HEFEI_METRO_CLOCK_OFFSET_MS = 946_656_000_000L
    private const val TU_JOURNEY_AMOUNT_LIMIT_FEN = 100_000L

    /**
     * TU 1E 交易金额（分，byte 17–20 大端）。
     * 部分终端（如东莞公交雄帝 EMP5210A）误按小端序写入（如 `2C 01 00 00` = ¥3.00）：
     * 大端值超出 ±¥1000（±100000 分）时尝试反转字节序，反转后落在合理范围内则采用，否则保留原值。
     */
    internal fun tuJourneyAmount(data: ByteArray): Long {
        if (data.size < 21) return 0L
        val raw = data.copyOfRange(17, 21)
        val be = ApduUtil.hexToLong(raw)
        if (be in -TU_JOURNEY_AMOUNT_LIMIT_FEN..TU_JOURNEY_AMOUNT_LIMIT_FEN) return be
        val le = ApduUtil.hexToLong(raw.reversedArray())
        return if (le in -TU_JOURNEY_AMOUNT_LIMIT_FEN..TU_JOURNEY_AMOUNT_LIMIT_FEN) le else be
    }

    /** TU 钱包 0x18 记录按完整时间戳（yyyyMMddHHmmss，byte 16–22）分组，供 1E 求解时配对。 */
    private fun tuFaresByTimestamp(records: List<ZoneRecord>): Map<String, List<ByteArray>> =
        records.asSequence()
            .filter { it.sfi == 0x18 && it.protocol == "TU" && it.logFormat == null }
            .map { ApduUtil.hexToBytes(it.hex) }
            .filter { it.size >= 23 && !it.all { b -> b.toInt() == 0 } }
            .groupBy { ApduUtil.bcdToString(it.copyOfRange(16, 23)) }

    /** 与 [mergeJourneyAndFare] 同口径：同一时间戳中终端号相同者优先，否则取第一条。 */
    private fun pairedTuFare(candidates: List<ByteArray>?, terminal: String): ByteArray? =
        candidates?.firstOrNull { ApduUtil.bytesToHex(it.copyOfRange(10, 16)) == terminal } ?: candidates?.firstOrNull()

    /**
     * 从 SFI 0x1E 循环记录建立终端→站点映射表及旅程交易（进站/出站事件）。
     * 空槽（整条全 0）跳过。返回按物理 recNo 顺序处理后的结果。
     */
    private fun buildTuMap(records: List<ZoneRecord>): TuMap {
        val stationMap = mutableMapOf<String, StationRef>()
        val journey = mutableListOf<CanonicalTransaction>()
        var latestTs = ""
        var latestCity = ""
        val faresByTimestamp = tuFaresByTimestamp(records)
        for (rec in records.filter { it.sfi == 0x1E && it.logFormat == null }.distinctBy { it.hex }.sortedBy { it.recNo }) {
            val data = ApduUtil.hexToBytes(rec.hex)
            if (data.size < 22) continue
            if (data.all { it.toInt() == 0 }) continue  // 空槽

            val terminal = ApduUtil.bytesToHex(data.copyOfRange(3, 9))  // 终端号可含 FF 填充，按 hex 保留
            val cityCode = if (data.size >= 34) ApduUtil.bcdToString(data.copyOfRange(32, 34)) else ""
            // 原始代码切片 [10..17)：line+station+city+类型等连续片段，直接交给匹配层做最长重叠匹配，
            // 避免硬拆 line/station 位宽差异（如 16180101602009 → bus 618 / metro 01001B00 → 坝头）。
            // 用 bytesToHex 而非 bcdToString：站点码可含 hex 字母（东莞 1号线 0x1F=东城南、0x1B=坝头），
            // bcdToString 会把 0x1F 半字节展开成 "115"（append(15)），破坏重叠匹配，hex 站全部退化到大类。
            val rawCode = if (data.size >= 17) ApduUtil.bytesToHex(data.copyOfRange(10, 17)) else ""

            // TU 1E：byte 0 是记录类型，byte 9 是交通 subtype。
            // subtype 01 为轨道，02/13 为公交，先约束设备映射候选；未知 subtype 不限制匹配。
            val subtype = data[9].toInt() and 0xFF
            val timestamp = tuJourneyTimestamp(data)
            // 求解查找计划：1E + 同一时间戳的 TU 0x18（line_rules.json 规则可按两条原始记录取条件）
            val fare = pairedTuFare(faresByTimestamp[timestamp], terminal)
            val plan = if (cityCode.isNotEmpty()) TransitData.tuPlan(data, fare) else null
            val expectedFamily = when {
                // 合肥地铁闸机时钟异常的记录 subtype 为 00，以时钟特征判定为轨道。
                isHefeiMetroClockRecord(data) -> TransitData.TuTransitFamily.RAIL
                else -> plan?.family ?: TransitData.tuTransitFamilyForSubtype(subtype)
            }
            val ruleCity = plan?.city
            val lookupCity = ruleCity ?: cityCode
            val entry = plan?.let { TransitData.resolveTuPlan(it, terminal, rawCode, expectedFamily) }
            // 未命中映射时，subtype=轨道 仍需 line 与 station 各自非全 0 才兜底为地铁
            // （01000000 / 00001011 → 公交）。用原始 hex 片段，避免 bcd 展开 hex 字母造成错位。
            val railFallback = expectedFamily == TransitData.TuTransitFamily.RAIL &&
                rawCode.take(4).any { it != '0' } && rawCode.drop(4).take(4).any { it != '0' }
            val fallbackStation = if (railFallback) "轨道交通" else "公共交通"
            val fallbackTransitType = if (railFallback) "地铁" else "公交"
            // 深圳两位运营商前缀不是具体线路。仅当线路规则确实命中时，让它优先于运营商；
            // 完整终端、线路码例外及站点仍以数据库为准。
            val mappedRef = entry?.takeUnless {
                plan != null && it.code?.startsWith("5180") == true && it.code.orEmpty().length <= 6 &&
                    it.stationId == null && expectedFamily == TransitData.TuTransitFamily.BUS &&
                    TransitData.tuRuleMatch(data, plan, fare) != null
            }
            val resolvedType = mappedRef?.type ?: fallbackTransitType
            // 方向判断使用数据库原始类型或 subtype 兜底类型，不受显示语言影响。
            val direction = tuDirectionForType(data[0].toInt() and 0xFF, resolvedType)
            // 映射未命中具体线路/站点的公交记录，按 line_rules.json 城市规则兜底（仅显示，见 TuLineRules）。
            // 已命中站点（即使该行无线路名，如厦门 BRT 39302102 开禾路口）以库为准，不再用规则覆盖线路；
            // 与 TransactionMapper.resolveDisplayNames 的「无库 ID 才重算」口径一致。
            val ruleMatch = if (mappedRef?.line.isNullOrEmpty() &&
                mappedRef?.lineId == null && mappedRef?.stationId == null &&
                TransitData.matchesTuTransitFamily(resolvedType, TransitData.TuTransitFamily.BUS)
            ) plan?.let { TransitData.tuRuleMatch(data, it, fare) } else null
            val ruleLine = ruleMatch?.line
            val ref = StationRef(
                // 规则命中时与数据库「仅线路」行一致：站名位显示线路号（见 TransitData.toEntry）。
                station = mappedRef?.station ?: ruleLine ?: fallbackStation,
                line = mappedRef?.line?.takeIf { it.isNotEmpty() } ?: ruleLine ?: "",
                transitType = resolvedType,
                direction = direction,
                mappingTransitType = mappedRef?.type,
                lineColor = mappedRef?.lineColor,
                lineId = mappedRef?.lineId,
                stationId = mappedRef?.stationId,
                cityCode = mappedRef?.cityCode ?: ruleCity,
                deviceCode = mappedRef?.code,
                spRule = mappedRef?.spRule ?: TuLineRules.label(plan, ruleMatch)
            )
            val balanceFen = if (data.size >= 25) ApduUtil.hexToLong(data.copyOfRange(21, 25)) else null
            val amountFen = tuJourneyAmount(data)

            stationMap[terminal] = ref
            // 卡所在城市：取时间戳最新记录的城市码（TU 0x18 记录自身城市码无效）
            if (timestamp > latestTs) {
                latestTs = timestamp
                if (lookupCity.isNotEmpty()) latestCity = lookupCity
            }
            if (timestamp.length >= 14) {
                journey.add(
                    buildTransaction(
                        sfi = 0x1E, protocol = rec.protocol, hex = rec.hex, selectedAid = rec.selectedAid,
                        sequence = 0, amountFen = amountFen, typeHex = ApduUtil.bytesToHex(byteArrayOf(data[0])),
                        terminal = terminal,
                        stationName = ref.station, direction = ref.direction,
                        lineName = ref.line, lineColor = ref.lineColor,
                        lineId = ref.lineId, stationId = ref.stationId,
                        transitType = ref.transitType,
                        cityCode = ref.cityCode ?: cityCode.ifEmpty { null },
                        rawCityCode = cityCode,
                        date = timestamp.substring(0, 8), time = timestamp.substring(8, 14),
                        balanceAfterFen = balanceFen,
                        deviceCode = ref.deviceCode,
                        spRule = ref.spRule
                    )
                )
            }
        }
        return TuMap(stationMap, journey, latestCity.ifEmpty { null })
    }

    /**
     * 解析 18（+附加区）主交易记录。字段布局、站点解析与日期规则只看记录所属应用的协议，不看卡型
     * （双钱包卡上 TU 钱包的记录与单协议 TU 卡完全一样处理）。
     * @param protocol 记录所属应用的协议标签（LNT/TU/CU/SZT/MPASS/TFT…）
     * @param lntStatsMonth  LNT 统计月份 YYYYMM（见 [inferLntYears]）
     * @param storedDateByHash 归档：contentHash → 已解析日期（yyyyMMdd），覆盖 hex 内日期（decodeArchive 用）
     * @param lntIssueDate LNT 发卡日期 yyyyMMdd：交易不可能早于发卡，推断年份不得低于它。
     */
    private fun parseFareRecords(
        records: List<ZoneRecord>,
        protocol: String,
        tu: TuMap,
        currentYear: Int,
        lntStatsMonth: Int?,
        storedDateByHash: Map<String, String>? = null,
        lntIssueDate: String? = null
    ): List<CanonicalTransaction> {
        val isLnt = protocol == "LNT"
        val hasSubtype18 = isLnt
        val today = todayDate()
        // LNT content sequence counters are independent across transaction types; only recNo is chronological.
        val orderedRecords = records.sortedBy { it.recNo }
        val lntYears = if (isLnt) {
            inferLntYears(orderedRecords.map(::lntFareMmdd), lntStatsMonth, currentYear, lntIssueDate, today)
        } else emptyList()
        val results = mutableListOf<CanonicalTransaction>()

        for ((index, rec) in orderedRecords.withIndex()) {
            if (rec.logFormat != null) {
                parseEcLog(rec, tu)?.let(results::add)
                continue
            }
            if (rec.sfi == 0x1E) continue  // 旅程记录由 buildTuMap 处理
            if (rec.sfi in setOf(0x0B, 0x0C)) continue
            val data = ApduUtil.hexToBytes(rec.hex)
            if (data.size < 0x17) continue
            if (data.all { it.toInt() == 0 }) continue  // 空槽

            val seq = ApduUtil.hexToLong(data.copyOfRange(0, 2)).toInt()
            val amountFen = ApduUtil.hexToLong(data.copyOfRange(if (rec.protocol == "TU" || protocol == "TU") 5 else 6, 9)) *
                CardProfiles.centsPerUnit(protocol)
            val typeHex = ApduUtil.bytesToHex(byteArrayOf(data[9]))
            val typeByte = data[9].toInt() and 0xFF
            val terminal = ApduUtil.bytesToHex(data.copyOfRange(10, 16))  // 终端号可含 FF 填充，按 hex 保留
            val posHex = ApduUtil.bytesToHex(data.copyOfRange(10, 16))
            val isSubtype18 = rec.sfi == 0x18 && hasSubtype18

            // CU 有完整日期，直接重读 hex，修复旧解码器错误推断年份留下的归档日期。
            // LNT 仍优先使用归档中保存的推断年份。
            val hash = contentHash(rec.hex)
            val stored = storedDateByHash?.get(hash)?.takeUnless { protocol == "CU" || protocol == "MPASS" }
            val date = stored?.let { if (isLnt || isSubtype18) floorToIssueDate(it, lntIssueDate) else it } ?: run {
                if (isLnt || isSubtype18) {
                    val mmdd = ApduUtil.bcdToString(data.copyOfRange(18, 20))
                    val year = lntYears.getOrNull(index) ?: boundYearNotAfterToday(currentYear, mmdd, today)
                    year.toString().padStart(4, '0') + mmdd
                } else {
                    ApduUtil.bcdToString(data.copyOfRange(16, 20))
                }
            }

            // 0x18 记录城市码：其 [10..12) 实为终端号前缀（如 4131…），对 TU 卡无效；
            // 站点解析兜底仍用它（与旧实现一致），但展示用 1E 卡所在城市码
            // 澳门通终端号不含城市前缀（如 000000020228），交易城市固定为澳门 0446。
            val cityCode18 = if (protocol == "MPASS") MACAU_CITY_CODE
                else String.format("%04d", bcdNibble(data[11]) + bcdNibble(data[10]) * 100)
            val displayCityCode = if (protocol == "TU") (tu.cardCityCode ?: cityCode18) else cityCode18

            val posIsRecharge = posHex == "20151031095400" || posHex == "00000000000000"
            // 设备映射是站点、城市和交通类型的权威来源。LNT type/subtype 只能在
            // 未命中映射时兜底类型，或在与命中设备类型严格兼容时提供进出站方向。
            // 映射命中充值类设备（如深圳 APP 充值终端）也与充值一样没有站点/方向/城市；
            // 但充值终端同样办理退款且卡内无专用类型字节，因此不改写 typeHex——
            // 是否真正入账由展示层按原生 type "02" 判定（"+" 绿色并豁免消费统计，
            // 非 "02" 视为退款/扣款，显示 "-" 并计入消费）。
            val resolvedRef =
                if (posIsRecharge || typeHex == "02") null
                else resolveStation(protocol, cityCode18, posHex, terminal, tu, data.takeIf { rec.sfi == 0x18 })
            val isRecharge = resolvedRef == null ||
                resolvedRef.mappingTransitType?.contains("充值") == true
            val effectiveTypeHex = if (posIsRecharge) "02" else typeHex
            val ref = if (!isRecharge && resolvedRef != null) resolvedRef
                else StationRef("", "", "充值")
            val mappingMatched = !isRecharge && ref.deviceCode != null
            // LNT 外地消费恢复秒数；命中地铁设备（包括佛山）或末字节为 17/31 仍保留 subtype。
            // 使用映射原始类型判断，避免显示语言或 subtype 兜底影响字段含义。
            val lastByte = data[22].toInt() and 0xFF
            val lntSeconds = isLnt && isSubtype18 && lntFareUsesSeconds(terminal, ref.mappingTransitType, lastByte)
            val subtype = if (isSubtype18 && !lntSeconds) lastByte else null
            val time = if (isSubtype18 && !lntSeconds) {
                ApduUtil.bcdToString(data.copyOfRange(20, 22)) + "00"
            } else {
                ApduUtil.bcdToString(data.copyOfRange(20, 23))
            }
            val lntType = if (isLnt && isSubtype18) {
                resolveLntType(typeByte, subtype, ref.mappingTransitType.takeIf { mappingMatched })
            } else null
            val lntDirection = lntType?.direction
            val direction = when {
                isRecharge -> null
                mappingMatched -> lntDirection?.takeIf {
                    mappingCategory(ref.mappingTransitType) == lntType?.category
                }
                else -> lntDirection
            }
            val transitType = if (mappingMatched) ref.transitType else lntType?.transitType ?: ref.transitType

            // 站点命中后优先使用设备所属城市；未命中时再沿用记录/钱包城市码。
            val cityForTx = when {
                isRecharge -> null
                ref.cityCode != null -> ref.cityCode
                isLnt && ref.deviceCode == null -> null
                else -> displayCityCode
            }

            // LNT 未命中设备映射时，18 的终端号前缀不是可靠城市码，city/rawCity 都必须保持为空。
            val rawCityCodeForTx = when {
                isRecharge -> null
                protocol == "LNT" && !mappingMatched -> null
                else -> cityCode18
            }

            // EP fare records contain no balance. Only a matching journey may supply it during merge.
            // Ignore old archive balance values too: earlier versions filled these from other events.
            val balanceAfterFen: Long? = null

            results.add(
                buildTransaction(
                    sfi = rec.sfi, protocol = rec.protocol, hex = rec.hex,
                    selectedAid = rec.selectedAid,
                    sequence = seq, amountFen = amountFen, typeHex = effectiveTypeHex,
                    terminal = terminal,
                    stationName = ref.station, direction = direction,
                    lineName = ref.line, lineColor = ref.lineColor,
                    lineId = ref.lineId, stationId = ref.stationId,
                    transitType = transitType,
                    cityCode = cityForTx,
                    rawCityCode = rawCityCodeForTx,
                    date = date, time = time,
                    balanceAfterFen = balanceAfterFen,
                    deviceCode = ref.deviceCode,
                    spRule = ref.spRule
                )
            )
        }
        return results
    }

    private fun parseEcLog(rec: ZoneRecord, tu: TuMap): CanonicalTransaction? {
        val formatHex = rec.logFormat ?: return null
        val formatTags = BerTlv.values(ApduUtil.hexToBytes(formatHex))
        val format = formatTags[0x9F4F] ?: formatTags[0xDF4F] ?: return null
        val fields = BerTlv.dol(format) ?: return null
        val data = ApduUtil.hexToBytes(rec.hex)
        if (data.all { it.toInt() == 0 } || fields.sumOf { it.length } != data.size) return null
        val values = fields.associate { it.tag to data.copyOfRange(it.offset, it.offset + it.length) }
        val shortDate = values[0x9A]?.takeIf { it.size == 3 }?.let(BerTlv::bcd) ?: return null
        val date = "20$shortDate"
        val time = values[0x9F21]?.takeIf { it.size == 3 }?.let(BerTlv::bcd) ?: return null
        if (runCatching { java.time.LocalDate.of(date.take(4).toInt(), date.substring(4, 6).toInt(), date.takeLast(2).toInt()) }.isFailure) return null
        if (time.take(2).toInt() > 23 || time.substring(2, 4).toInt() > 59 || time.takeLast(2).toInt() > 59) return null
        val amount = values[0x9F02]?.takeIf { it.size == 6 }?.let(BerTlv::bcd)?.toLongOrNull() ?: return null
        // Amounts are displayable in yuan only for CNY. Unrecognized currencies remain in raw data.
        if (values[0x5F2A]?.let(ApduUtil::bytesToHex)?.let { it != "0156" } == true) return null
        val rawTerminal = values[0x9F1C]
        val terminal = rawTerminal?.let { bytes ->
            val ascii = bytes.toString(Charsets.US_ASCII).trimEnd('\u0000', ' ')
            if (ascii.isNotEmpty() && ascii.all { it.code in 32..126 }) ascii else BerTlv.bcd(bytes).orEmpty()
        }.orEmpty()
        val recharge = formatTags.containsKey(0xDF4F) || values[0x9C]?.singleOrNull()?.toInt() == 0x60
        val ref = if (recharge || terminal.isEmpty()) UNMATCHED_STATION
            else resolveStation("TU", "", terminal, terminal, tu)
        val balance = values[0x9F79]?.takeIf { it.size == 6 }?.let(BerTlv::bcd)?.toLongOrNull()
        return buildTransaction(
            rec.sfi, "TU", rec.hex, values[0x9F36]?.let(ApduUtil::hexToLong)?.toInt() ?: 0,
            amount, if (recharge) "02" else "06", terminal,
            if (recharge) "" else ref.station, null, ref.line, ref.lineColor, ref.lineId, ref.stationId,
            if (recharge) "充值" else ref.transitType, if (recharge) null else ref.cityCode,
            date = date, time = time, balanceAfterFen = balance, deviceCode = ref.deviceCode, spRule = ref.spRule,
            selectedAid = rec.selectedAid, logFormat = formatHex
        )
    }

    private fun buildTransaction(
        sfi: Int,
        protocol: String,
        hex: String,
        sequence: Int,
        amountFen: Long,
        typeHex: String,
        terminal: String,
        stationName: String,
        direction: TransitDirection?,
        lineName: String,
        lineColor: String?,
        lineId: Long?,
        stationId: Long?,
        transitType: String,
        cityCode: String?,
        rawCityCode: String? = null,
        date: String,
        time: String,
        balanceAfterFen: Long?,
        deviceCode: String? = null,
        spRule: String? = null,
        selectedAid: String = "",
        logFormat: String? = null
    ): CanonicalTransaction {
        return CanonicalTransaction(
            sources = listOf(RawHexBlock(sfi, protocol, hex, selectedAid.ifEmpty { null }, logFormat)),
            identity = contentHash(hex),
            sequence = sequence,
            amountFen = amountFen,
            balanceAfterFen = balanceAfterFen,
            typeHex = typeHex,
            terminal = terminal,
            cityCode = cityCode,
            rawCityCode = rawCityCode,
            lineId = lineId,
            stationId = stationId,
            stationName = stationName,
            direction = direction,
            lineName = lineName,
            lineColor = lineColor,
            transitType = transitType,
            date = date,
            time = time,
            sfi = sfi,
            protocol = protocol,
            hex = hex,
            deviceCode = deviceCode,
            spRule = spRule
        )
    }

    /**
     * TU 1E（旅程）与主交易按完整时间戳一对一合并；同终端候选优先。
     * 两区可能记录不同终端编号，因此终端号不是合并的必要条件。
     *  - 同一时间戳两条都有 → 取主交易金额/类型/序号 + 1E 的站点/线路/方向/余额
     *  - 只有 18 → 原样
     *  - 只有 1E → 保留为旅程交易（金额可能为 0）
     */
    internal fun mergeJourneyAndFare(
        journey: List<CanonicalTransaction>,
        fare: List<CanonicalTransaction>
    ): List<CanonicalTransaction> {
        if (journey.isEmpty()) return fare
        val usedJourney = mutableSetOf<Int>()
        val out = mutableListOf<CanonicalTransaction>()
        for (f in fare) {
            val candidates = journey.indices.filter { index ->
                index !in usedJourney && journey[index].date == f.date && journey[index].time == f.time
            }
            val matchedIndex = candidates.firstOrNull { f.terminal.isNotEmpty() && journey[it].terminal == f.terminal }
                ?: candidates.firstOrNull()
            if (matchedIndex == null) {
                out.add(f)
                continue
            }
            usedJourney.add(matchedIndex)
            val j = journey[matchedIndex]
            out.add(f.copy(
                stationName = j.stationName, direction = j.direction, lineName = j.lineName,
                lineColor = j.lineColor, lineId = j.lineId, stationId = j.stationId,
                transitType = j.transitType, cityCode = j.cityCode ?: f.cityCode,
                rawCityCode = j.rawCityCode ?: f.rawCityCode,
                balanceAfterFen = j.balanceAfterFen ?: f.balanceAfterFen,
                sources = f.sources + j.sources, deviceCode = j.deviceCode, spRule = j.spRule
            ))
        }
        journey.forEachIndexed { index, j -> if (index !in usedJourney) out.add(j) }
        return out
    }

    /** 解析站点名称与交通类型（TU 用 1E 映射表，其余按 城市码+位置码/终端号 查 DB） */
    private fun resolveStation(
        protocol: String,
        cityCode: String,
        posHex: String,
        terminal: String,
        tu: TuMap,
        fare: ByteArray? = null
    ): StationRef {
        if (protocol == "TU") {
            tu.stationMap[terminal]?.let { return it }
            for ((key, value) in tu.stationMap) {
                if (terminal.endsWith(key) || key.endsWith(terminal)) return value
            }
            // 无 1E 对应的 0x18：规则只按 0x18 字段命中时，按其目标桶做终端号匹配
            if (fare != null) {
                TransitData.tuPlan(null, fare)?.let { plan ->
                    TransitData.resolveTuPlan(plan, terminal, null, plan.family)?.let { return it.toStationRef() }
                }
            }
            val fallback = TransitData.resolveByStandard("TU", cityCode, posHex, terminal)
            if (fallback != null) return fallback.toStationRef()
            return UNMATCHED_STATION
        }
        val entry = TransitData.resolveByStandard(protocol, cityCode, posHex, terminal)
        if (entry != null) return entry.toStationRef()
        return UNMATCHED_STATION
    }

    private const val MACAU_CITY_CODE = "0446"

    /** 映射表与其他规则均未命中：统一按公共交通兜底（站名位与类型一致） */
    private val UNMATCHED_STATION = StationRef("公共交通", "", "公共交通")

    private fun TransitData.StationEntry.toStationRef(): StationRef {
        return StationRef(
            station = station,
            line = line,
            transitType = type,
            mappingTransitType = type,
            lineColor = lineColor,
            lineId = lineId,
            stationId = stationId,
            cityCode = cityCode,
            deviceCode = code,
            spRule = spRule
        )
    }

    private fun todayDate(): String {
        val calendar = Calendar.getInstance()
        return String.format(
            "%04d%02d%02d",
            calendar.get(Calendar.YEAR),
            calendar.get(Calendar.MONTH) + 1,
            calendar.get(Calendar.DAY_OF_MONTH)
        )
    }

    /**
     * LNT 年份按归档先后校正。chronological：尚未归档的交易，按写卡先后（旧→新）；
     * notBefore：归档中 row_id 最大（最后落库，即已知最新）的 LNT 日期。
     * 新记录必晚于已归档记录：取不早于前一条、不晚于今天的最早年份；无下界或矛盾时保留原推断。
     * lntIssueDate：旧版推断可能把归档日期放在发卡前，下界先按发卡日期上调年份。
     */
    fun alignLntYears(
        chronological: List<CanonicalTransaction>,
        notBefore: String?,
        today: String = todayDate(),
        lntIssueDate: String? = null
    ): List<CanonicalTransaction> {
        var prev = notBefore?.takeIf { it.length == 8 }?.let { floorToIssueDate(it, lntIssueDate) }
            ?: return chronological
        return chronological.map { t ->
            if (t.protocol != "LNT" || t.date.length != 8) return@map t
            val mmdd = t.date.substring(4)
            var year = prev.take(4).toInt()
            if (year.toString().padStart(4, '0') + mmdd < prev) year++
            val date = year.toString().padStart(4, '0') + mmdd
            if (date > today) return@map t  // 与下界矛盾（如归档日期本身有误），保留原推断
            prev = date
            if (date == t.date) t else t.copy(date = date)
        }
    }

    /** LNT 发卡日期 yyyyMMdd（PAY.APPY 0x15 [23..27)）；缺失或非法为 null。 */
    fun lntIssueDate(records: List<RawRecord>): String? =
        CardMetadataParser.parse("LNT", records).issueDate?.replace("-", "")

    /** 与 parseFareRecords 相同的交易槽过滤；返回合法 MMDD，非交易槽/空槽/非法日期为 null。 */
    private fun lntFareMmdd(rec: ZoneRecord): String? {
        if (rec.logFormat != null || rec.sfi == 0x1E || rec.sfi in setOf(0x0B, 0x0C)) return null
        val data = ApduUtil.hexToBytes(rec.hex)
        if (data.size < 0x17 || data.all { it.toInt() == 0 }) return null
        val mmdd = ApduUtil.bcdToString(data.copyOfRange(18, 20))
        val month = mmdd.take(2).toIntOrNull()
        val day = mmdd.takeLast(2).toIntOrNull()
        return mmdd.takeIf { mmdd.length == 4 && month in 1..12 && day in 1..31 }
    }

    /**
     * LNT 交易年份推断（交易只有 MMDD）。mmdds 按写卡先后从新到旧排列，null 项不参与。
     *  1. 相对年份：更旧的记录 MMDD 反而更晚 ⇒ 跨了一个年界。
     *  2. 统计月份（0x08 #1）= 最近一笔广州交易所在月份；外地交易不刷新它，因此它不是最新交易的上界，
     *     而是记录序列必须经过的一点：取使至少一条记录落在统计月份的年份（从最新的匹配记录起试）。
     *  3. 没有记录能落在统计月份（该笔广州交易已被循环槽挤出）⇒ 可见记录全晚于统计月份，取满足此条件的最早年份。
     *  4. 无统计月份或以上都不满足边界：最新记录不晚于今天的最晚年份。
     * 边界：最新记录不晚于今天；最旧记录不早于发卡日期（与今天冲突时以今天为准）。
     */
    internal fun inferLntYears(
        mmdds: List<String?>,
        statsMonth: Int?,
        currentYear: Int,
        issueDate: String?,
        today: String
    ): List<Int?> {
        val rel = arrayOfNulls<Int>(mmdds.size)
        var wraps = 0
        var newer: String? = null
        mmdds.forEachIndexed { i, mmdd ->
            if (mmdd == null) return@forEachIndexed
            if (newer != null && mmdd > newer!!) wraps--
            rel[i] = wraps
            newer = mmdd
        }
        val valid = mmdds.indices.filter { rel[it] != null }
        if (valid.isEmpty()) return List(mmdds.size) { null }
        val newest = valid.first()
        val oldest = valid.last()
        fun date(i: Int, base: Int) = (base + rel[i]!!).toString().padStart(4, '0') + mmdds[i]
        fun notAfterToday(base: Int) = date(newest, base) <= today
        fun inBounds(base: Int) = notAfterToday(base) && (issueDate == null || date(oldest, base) >= issueDate)

        var todayBase = currentYear
        while (todayBase > 0 && !notAfterToday(todayBase)) todayBase--

        val statsBase = statsMonth?.takeIf { it % 100 in 1..12 }?.let { sm ->
            val month = String.format("%02d", sm % 100)
            valid.filter { mmdds[it]!!.startsWith(month) }
                .map { sm / 100 - rel[it]!! }.distinct()
                .firstOrNull(::inBounds)
                ?: run {
                    var base = sm / 100 - rel[oldest]!!
                    if (date(oldest, base).take(6).toInt() <= sm) base++
                    while (issueDate != null && date(oldest, base) < issueDate) base++
                    base.takeIf(::notAfterToday)
                }
        }
        val base = statsBase ?: run {
            var b = todayBase
            while (issueDate != null && date(oldest, b) < issueDate) b++
            if (notAfterToday(b)) b else todayBase
        }
        return mmdds.indices.map { i -> rel[i]?.let { base + it } }
    }

    /** 交易不可能早于发卡：year+mmdd 早于发卡日期时取不早于它的最早年份。 */
    private fun raiseYearToIssueDate(year: Int, mmdd: String, issueDate: String?): Int {
        val issue = issueDate?.takeIf { it.length == 8 } ?: return year
        val issueYear = issue.take(4).toIntOrNull() ?: return year
        if (year > issueYear) return year
        return if (mmdd >= issue.substring(4)) issueYear else issueYear + 1
    }

    private fun floorToIssueDate(date: String, issueDate: String?): String {
        if (date.length != 8) return date
        val year = date.take(4).toIntOrNull() ?: return date
        val raised = raiseYearToIssueDate(year, date.substring(4), issueDate)
        return if (raised == year) date else raised.toString().padStart(4, '0') + date.substring(4)
    }

    private fun boundYearNotAfterToday(year: Int, mmdd: String, today: String): Int {
        var boundedYear = year
        while (boundedYear > 0 && "${boundedYear.toString().padStart(4, '0')}$mmdd" > today) {
            boundedYear--
        }
        return boundedYear
    }

    /** BCD 半字节 → 十进制数（0x12 → 12） */
    private fun bcdNibble(b: Byte): Int {
        val v = b.toInt() and 0xFF
        return (v shr 4) * 10 + (v and 0x0F)
    }

    /** 内容哈希（SHA-256 hex），用于归档去重键 */
    fun contentHash(hex: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(ApduUtil.hexToBytes(hex))
            .joinToString("") { String.format("%02x", it) }
    }

    /**
     * 通用月累乘统计解析：按 [MonthAccumSpec] 配置的读卡位置与字段区域，从卡原始记录提取
     * (月份 YYYYMM, 当月累计金额分)。城市差异全部由配置表达（见 DiscountRegistry），
     * 本函数不含任何城市/卡型分支：
     *  - Fixed 定长记录式：候选 Source 按 recNo 精确匹配、协议标签/AID 过滤，固定偏移直取
     *  - Anchored 锚点扫描式：扫描匹配 Source 的全部记录字节流找锚点条目，取刷新日期最新
     */
    fun parseMonthAccumulation(records: List<RawRecord>, spec: MonthAccumSpec): MonthlyAccumulation? {
        val known = records.filterNot { CardProfiles.isUnknownApp(it.selectedAid) }
        return when (spec) {
            is MonthAccumSpec.Fixed -> parseFixedAccumulation(known, spec)
            is MonthAccumSpec.Anchored -> parseAnchoredAccumulation(known, spec)
        }
    }

    /** 从候选位置读取定长统计记录；BCD 月份非法时 month=null（金额仍返回，展示层判月丢弃） */
    private fun parseFixedAccumulation(records: List<RawRecord>, spec: MonthAccumSpec.Fixed): MonthlyAccumulation? {
        for (source in spec.sources) {
            val rec = records.firstOrNull { raw ->
                raw.sfi == source.sfi &&
                    raw.recNo == source.recNo &&
                    (source.protocol == null || source.protocol.equals(raw.protocol, ignoreCase = true)) &&
                    (source.aid == null || source.aid.equals(raw.selectedAid, ignoreCase = true))
            } ?: continue
            val data = ApduUtil.hexToBytes(rec.hex)
            if (data.size < spec.minDataSize) continue
            val year = 2000 + bcdNibble(data[spec.yearBcdOffset])
            val month = bcdNibble(data[spec.monthBcdOffset])
            val totalFen = ApduUtil.hexToLong(
                data.copyOfRange(spec.totalFenBeOffset, spec.totalFenBeOffset + spec.totalFenLength)
            )
            return MonthlyAccumulation(
                month = if (month in 1..12) year * 100 + month else null,
                totalFen = totalFen
            )
        }
        return null
    }

    /** 扫描候选位置的全部记录找锚点条目；多条命中（循环文件跨月残留）取刷新日期最新 */
    private fun parseAnchoredAccumulation(records: List<RawRecord>, spec: MonthAccumSpec.Anchored): MonthlyAccumulation? {
        var best: AnchorHit? = null
        for (source in spec.sources) {
            val matched = records.filter {
                it.sfi == source.sfi &&
                    (source.protocol == null || source.protocol.equals(it.protocol, ignoreCase = true))
            }
            for (rec in matched) {
                val data = ApduUtil.hexToBytes(rec.hex)
                // 锚点条目最短长度 = dateBcdOffset + 4B 日期；金额按 offset 独立校验边界
                for (f in 0..data.size - (spec.dateBcdOffset + 4)) {
                    if (data[f] != spec.anchorByte.toByte()) continue
                    val hit = anchoredAccumulationAt(data, f, spec) ?: continue
                    if (best == null || hit.dateYmd > best!!.dateYmd) best = hit
                }
            }
        }
        return best?.let { MonthlyAccumulation(it.month, it.fen) }
    }

    /** 锚点式解析的中间结果 */
    private data class AnchorHit(val dateYmd: String, val month: Int, val fen: Long)

    /** 校验 data[f] 起是否为锚点式月累乘条目并解析；不匹配返回 null。日期区域 = 4B BCD YYYYMMDD，金额 = 大端 u16 分 */
    private fun anchoredAccumulationAt(
        data: ByteArray,
        f: Int,
        spec: MonthAccumSpec.Anchored
    ): AnchorHit? {
        val d0 = f + spec.dateBcdOffset
        if (d0 < 0 || d0 + 4 > data.size) return null
        for (i in d0 until d0 + 4) if (!isBcdByte(data[i])) return null
        if (data[d0].toInt() != 0x20) return null  // 年份固定 20xx
        val year = bcdNibble(data[d0]) * 100 + bcdNibble(data[d0 + 1])
        val month = bcdNibble(data[d0 + 2])
        val day = bcdNibble(data[d0 + 3])
        if (month !in 1..12 || day !in 1..31) return null
        val a0 = f + spec.amountBeOffset
        if (a0 < 0 || a0 + 2 > data.size) return null
        val amountFen = ApduUtil.hexToLong(data.copyOfRange(a0, a0 + 2))
        // 金额合理性上限 ¥50,000/月，过滤纯巧合数据
        if (amountFen !in 1..5_000_000L) return null
        return AnchorHit(
            String.format("%04d%02d%02d", year, month, day),
            year * 100 + month,
            amountFen
        )
    }

    /** 字节两个 nibble 均为 BCD 数字（≤9），排除 A-F 的伪 BCD */
    private fun isBcdByte(b: Byte): Boolean {
        val v = b.toInt() and 0xFF
        return (v shr 4) <= 9 && (v and 0x0F) <= 9
    }
}

/**
 * 卡内"自然月累乘金额"统计的解析结果（两种读取配置共用，见 model/MonthAccumSpec）：
 * month = 统计/刷新月份 YYYYMM，非法时为 null（展示层按当前月份判效后丢弃）；
 * totalFen = 当月累计消费金额（分）。
 */
data class MonthlyAccumulation(
    val month: Int?,    // YYYYMM；BCD 月份非法 / 锚点条目缺失时 null
    val totalFen: Long  // 当月累计消费金额（分）
)
