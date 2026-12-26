package com.example.nfctransit.ui

import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import com.example.nfctransit.ApduUtil
import com.example.nfctransit.OctopusReader
import com.example.nfctransit.data.RawRecord
import com.example.nfctransit.data.RecordDecoder
import com.example.nfctransit.data.TransitData
import com.example.nfctransit.data.toSfiHex

object RawHexFormatter {
    const val DIM = Palette.NIGHT_INK_3
    const val RAW = Palette.NIGHT_ACCENT
    const val TYPE = 0xFFFFC96B.toInt()
    const val RECORD = 0xFF7EE787.toInt()
    const val TERMINAL = 0xFF79C0FF.toInt()
    const val TIMESTAMP = 0xFFD2A8FF.toInt()
    const val SUBTYPE = 0xFFF79A9A.toInt()
    const val AMOUNT = 0xFFFF6B6B.toInt()
    const val LINE = 0xFFE6EE9C.toInt()
    const val BALANCE = 0xFF56D4A0.toInt()
    const val AREA = 0xFF4DD0E1.toInt()
    const val INSTITUTION = 0xFFFF9E5E.toInt()
    const val CARD_NUMBER = 0xFFB39DDB.toInt()
    const val ISSUE_DATE = 0xFF80CBC4.toInt()
    const val VALID_UNTIL = 0xFFFFB74D.toInt()
    const val ORIGINAL_FARE = 0xFFBA68C8.toInt()
    const val SELECT_AID = 0xFF00BFA5.toInt()
    const val SELECT_LABEL = 0xFFFFD54F.toInt()
    const val SELECT_TEMPLATE = 0xFFCE93D8.toInt()
    const val SELECT_FCI = 0xFF90CAF9.toInt()
    const val SELECT_RECORD = 0xFF81D4FA.toInt()
    const val SELECT_SCRIPT = 0xFFFF8A65.toInt()
    const val SELECT_SCRIPT_2 = 0xFFA5D6A7.toInt()
    const val SELECT_DISCRETIONARY = 0xFFB0BEC5.toInt()
    const val SELECT_DF = 0xFF80DEEA.toInt()
    const val SELECT_PRIORITY = 0xFFE57373.toInt()
    const val SELECT_SFI = 0xFF9575CD.toInt()
    const val SELECT_ISSUER = 0xFFFFAB91.toInt()
    const val SELECT_PREFERRED = 0xFFA1887F.toInt()
    const val SELECT_PDOL = 0xFF4DB6AC.toInt()
    const val SELECT_LOG = 0xFF64B5F6.toInt()
    const val SELECT_THIRD = 0xFFDCE775.toInt()
    const val SELECT_UNKNOWN = 0xFFBDBDBD.toInt()
    const val LEGEND_TEXT = Palette.NIGHT_INK_3

    private val selectTagNames = mapOf(
        "4F" to "Application Identifier",
        "50" to "Application Label",
        "61" to "Application Template",
        "6F" to "FCI Template",
        "70" to "Record Template",
        "71" to "Issuer Script Template",
        "72" to "Issuer Script Template 2",
        "73" to "Directory Discretionary Template",
        "84" to "Dedicated File Name",
        "87" to "Application Priority",
        "88" to "Short File Identifier",
        "9F11" to "Issuer Code Table Index",
        "9F12" to "Preferred Name",
        "9F38" to "Processing Options Data Object List",
        "9F4D" to "Log Entry",
        "9F6E" to "Third Party Data"
    )

    private fun selectColor(tag: String): Int = when (tag) {
        "4F" -> SELECT_AID
        "50" -> SELECT_LABEL
        "61" -> SELECT_TEMPLATE
        "6F" -> SELECT_FCI
        "70" -> SELECT_RECORD
        "71" -> SELECT_SCRIPT
        "72" -> SELECT_SCRIPT_2
        "73" -> SELECT_DISCRETIONARY
        "84" -> SELECT_DF
        "87" -> SELECT_PRIORITY
        "88" -> SELECT_SFI
        "9F11" -> SELECT_ISSUER
        "9F12" -> SELECT_PREFERRED
        "9F38" -> SELECT_PDOL
        "9F4D" -> SELECT_LOG
        "9F6E" -> SELECT_THIRD
        else -> SELECT_UNKNOWN
    }

    /** SELECT 响应中的 BER-TLV 字段，位置均以字节为单位。 */
    fun fieldsForSelectResponse(hex: String): List<FieldSpec> {
        val bytes = runCatching { ApduUtil.hexToBytes(hex) }.getOrNull() ?: return emptyList()
        if (bytes.isEmpty()) return emptyList()
        val fields = mutableListOf<FieldSpec>()
        parseSelectTlv(bytes, 0, bytes.size, fields)
        return fields
    }

    private fun parseSelectTlv(
        bytes: ByteArray,
        start: Int,
        limit: Int,
        fields: MutableList<FieldSpec>
    ) {
        var cursor = start
        while (cursor < limit) {
            val tagStart = cursor
            val firstTagByte = bytes[cursor].toInt() and 0xFF
            cursor++
            if ((firstTagByte and 0x1F) == 0x1F) {
                while (cursor < limit) {
                    val tagByte = bytes[cursor++].toInt() and 0xFF
                    if ((tagByte and 0x80) == 0) break
                }
            }
            if (cursor > limit) return
            val tag = bytes.copyOfRange(tagStart, cursor).joinToString("") {
                "%02X".format(it.toInt() and 0xFF)
            }
            if (cursor >= limit) return
            val lengthByte = bytes[cursor++].toInt() and 0xFF
            val length = when {
                lengthByte < 0x80 -> lengthByte
                lengthByte == 0x81 && cursor < limit -> bytes[cursor++].toInt() and 0xFF
                lengthByte == 0x82 && cursor + 1 < limit -> {
                    val value = ((bytes[cursor].toInt() and 0xFF) shl 8) or
                        (bytes[cursor + 1].toInt() and 0xFF)
                    cursor += 2
                    value
                }
                else -> return
            }
            val valueStart = cursor
            val valueEnd = valueStart + length
            if (valueEnd > limit) return
            val label = selectTagNames[tag] ?: "TLV $tag"
            fields += FieldSpec(label, tagStart, valueEnd, "TLV", selectColor(tag))
            if ((firstTagByte and 0x20) != 0 || tag in setOf("6F", "61", "70", "71", "72", "73", "A5")) {
                parseSelectTlv(bytes, valueStart, valueEnd, fields)
            }
            cursor = valueEnd
        }
    }

    data class FieldSpec(
        val label: String,
        val start: Int,
        val end: Int,
        val method: String,
        val color: Int
    )

    fun fieldsFor(
        sfi: Int,
        size: Int,
        protocol: String,
        hex: String = "",
        logFormat: String? = null,
        recNo: Int? = null,
        octopusOffset: Long = OctopusReader.BALANCE_OFFSET
    ): List<FieldSpec> {
        if (logFormat != null) {
            val tags = com.example.nfctransit.BerTlv.values(ApduUtil.hexToBytes(logFormat))
            val dol = tags[0x9F4F] ?: tags[0xDF4F] ?: return emptyList()
            return com.example.nfctransit.BerTlv.dol(dol).orEmpty().map { field ->
                val (label, method, color) = when (field.tag) {
                    0x9A -> Triple("Date", "BCD", TIMESTAMP)
                    0x9F21 -> Triple("Time", "BCD", TIMESTAMP)
                    0x9F02 -> Triple("Amount", "BCD", AMOUNT)
                    0x9F79 -> Triple("Balance", "BCD", BALANCE)
                    0x9F1C -> Triple("Terminal", "ASCII", TERMINAL)
                    0x9F36 -> Triple("ATC", "hex", RECORD)
                    0x9C -> Triple("Type", "hex", TYPE)
                    0x5F2A -> Triple("Currency", "BCD", AREA)
                    else -> Triple("Tag ${field.tag.toString(16).uppercase()}", "", RAW)
                }
                FieldSpec(label, field.offset, field.offset + field.length, method, color)
            }.filter { it.end <= size }
        }
        // 月统计（优惠来源）：岭南通 PAY.TICL SFI 0x08 rec1 与 TU SFI 0x19 rec1 同一格式，
        // 布局同 DiscountRegistry.walletMonthStats（TripReader 读取 0x08 #1 一致）；其余记录格式未知不标注。
        if (recNo == 1 && ((sfi == 0x08 && protocol == "LNT") || (sfi == 0x19 && protocol == "TU")) && size >= 14) {
            return listOf(
                FieldSpec("Record Identifier", 0, 1, "hex", RECORD),
                FieldSpec("Record Length", 1, 2, "hex", RECORD),
                FieldSpec("Stats Year", 3, 4, "BCD+2000", TIMESTAMP),
                FieldSpec("Stats Month", 4, 5, "BCD", TIMESTAMP),
                FieldSpec("Trip Count", 7, 8, "hex", TYPE),
                FieldSpec("Month Total (fen)", 12, 14, "hex", AMOUNT)
            )
        }
        // TU 管理信息：与 CardMetadataParser 读取的字段一致
        if (sfi == 0x17 && protocol == "TU" && size >= 11) {
            return listOf(
                FieldSpec("Country Code", 0, 4, "hex", AREA),
                FieldSpec("Province Code", 4, 6, "hex", AREA),
                FieldSpec("City Code", 6, 8, "hex", AREA),
                FieldSpec("Interoperability ID", 8, 10, "hex", SELECT_SFI),
                FieldSpec("Card Kind", 10, 11, "hex", SELECT_LABEL)
            )
        }
        if (sfi == 0x15 && protocol == "LNT" && size >= 32) {
            return listOf(
                FieldSpec("Card Number", 11, 16, "BCD", CARD_NUMBER),
                FieldSpec("Issue Date", 23, 27, "BCD", ISSUE_DATE),
                FieldSpec("Valid Until", 27, 31, "BCD", VALID_UNTIL),
                FieldSpec("Institution", 48, 52, "hex", INSTITUTION).takeIf { size >= 52 }
            ).filterNotNull()
        }
        if (sfi == 0x15 && protocol == "CU" && size >= 30) {
            return listOf(
                FieldSpec("Issuer Code", 0, 2, "BCD", INSTITUTION),
                FieldSpec("City / Project Code", 2, 4, "hex", AREA),
                FieldSpec("Multi-Algorithm Support", 4, 5, "BCD", SELECT_UNKNOWN),
                FieldSpec("Industry Code", 5, 6, "BCD", SELECT_UNKNOWN),
                FieldSpec("Reserved", 6, 8, "hex", SELECT_UNKNOWN),
                FieldSpec("Interoperability Enabled", 8, 9, "hex", SELECT_SFI),
                FieldSpec("Application Version", 9, 10, "hex", SELECT_LABEL),
                FieldSpec("Interoperability ID", 10, 12, "hex", SELECT_SFI),
                FieldSpec("Card Number", 12, 20, "HEX→dec", CARD_NUMBER),
                FieldSpec("Issue Date", 20, 24, "BCD", ISSUE_DATE),
                FieldSpec("Valid Until", 24, 28, "BCD", VALID_UNTIL),
                FieldSpec("Reserved", 28, 30, "hex", SELECT_UNKNOWN)
            )
        }
        if (sfi == 0x0117 && protocol == "OCTOPUS" && size >= 4) {
            return listOf(FieldSpec("Balance + ${OctopusReader.effectiveOffset(octopusOffset)} (0.1 HKD)", 0, 4, "hex", BALANCE))
        }
        if (sfi == 0x15 && protocol == "MPASS" && size >= 28) {
            return listOf(
                FieldSpec("Issuer Code", 0, 8, "hex", INSTITUTION),
                FieldSpec("Application Type", 8, 9, "hex", SELECT_LABEL),
                FieldSpec("Application Version", 9, 10, "hex", SELECT_LABEL),
                FieldSpec("Card Number", 16, 20, "hex", CARD_NUMBER),
                FieldSpec("Issue Date", 20, 24, "BCD", ISSUE_DATE),
                FieldSpec("Valid Until", 24, 28, "BCD", VALID_UNTIL)
            )
        }
        if (sfi == 0x15 && protocol == "SZT" && size >= 28) {
            return listOf(
                FieldSpec("Card Number", 16, 20, "HEX reverse→dec", CARD_NUMBER),
                FieldSpec("Issue Date", 20, 24, "BCD", ISSUE_DATE),
                FieldSpec("Valid Until", 24, 28, "BCD", VALID_UNTIL)
            )
        }
        if (sfi == 0x15 && size >= 28) {
            return listOf(
                FieldSpec("Card Number", 10, 20, "BCD", CARD_NUMBER),
                FieldSpec("Issue Date", 20, 24, "BCD", ISSUE_DATE),
                FieldSpec("Valid Until", 24, 28, "BCD", VALID_UNTIL)
            )
        }
        if (sfi == 0x1E && size >= 42) {
            return listOf(
                FieldSpec("Type", 0, 1, "hex", TYPE),
                FieldSpec("Terminal", 1, 9, "BCD", TERMINAL),
                FieldSpec("Subtype", 9, 10, "hex", SUBTYPE),
                FieldSpec("Line & Station", 10, 17, "", LINE),
                FieldSpec("Amount", 17, 21, "hex", AMOUNT),
                FieldSpec("Balance", 21, 25, "hex", BALANCE),
                FieldSpec("Timestamp", 25, 32, "BCD", TIMESTAMP),
                FieldSpec("Area", 32, 34, "BCD", AREA),
                FieldSpec("Institution", 34, 42, "hex", INSTITUTION)
            )
        }
        if (sfi == 0x17 && protocol == "CU" && size >= 3) {
            return listOf(
                FieldSpec("Record Identifier", 0, 1, "hex", RECORD),
                FieldSpec("Composite Data Length", 1, 2, "hex", RECORD),
                FieldSpec("Composite Lock Flag", 2, 3, "hex", SELECT_SFI),
                FieldSpec("Application Custom Data", 3, minOf(48, size), "custom", RAW)
            ).filter { it.start < it.end }
        }
        if (protocol == "MPASS" && sfi == 0x18 && size >= 23) {
            return listOf(
                FieldSpec("Record No.", 0, 2, "dec", RECORD),
                FieldSpec("Overdraft Limit", 2, 5, "hex", SELECT_UNKNOWN),
                FieldSpec("Amount (0.1 MOP)", 5, 9, "hex", AMOUNT),
                FieldSpec("Transaction Type", 9, 10, "hex", TYPE),
                FieldSpec("Terminal", 10, 16, "BCD", TERMINAL),
                FieldSpec("Date", 16, 20, "BCD", TIMESTAMP),
                FieldSpec("Time", 20, 23, "BCD", TIMESTAMP)
            )
        }
        if (protocol == "CU" && sfi in setOf(0x18, 0x10, 0x06, 0x1A) && size >= 23) {
            val typeLabel = when (sfi) {
                0x1A -> "Recharge Type"
                else -> "Transaction Type"
            }
            return listOf(
                FieldSpec("Record No.", 0, 2, "dec", RECORD),
                FieldSpec("Reserved", 2, 5, "hex", SELECT_UNKNOWN),
                FieldSpec("Amount", 6, 9, "hex", AMOUNT),
                FieldSpec(typeLabel, 9, 10, "hex", TYPE),
                FieldSpec("Terminal", 10, 16, "BCD", TERMINAL),
                FieldSpec("Date", 16, 20, "BCD", TIMESTAMP),
                FieldSpec("Time", 20, 23, "BCD", TIMESTAMP)
            )
        }
        if (sfi == 0x18 && size >= 23 && protocol == "LNT") {
            val data = runCatching { ApduUtil.hexToBytes(hex) }.getOrNull()
            val usesSeconds = if (data != null && data.size >= 23) {
                val terminal = ApduUtil.bcdToString(data.copyOfRange(10, 16))
                val posHex = ApduUtil.bytesToHex(data.copyOfRange(10, 16))
                val mappingType = if (terminal.length > 4 && terminal[4] != '0' && data[9] != 0x02.toByte()) {
                    TransitData.resolveByStandard("YCT", terminal.take(4), posHex, terminal)?.type
                } else null
                RecordDecoder.lntFareUsesSeconds(terminal, mappingType, data[22].toInt() and 0xFF)
            } else false
            return listOf(
                FieldSpec("Record No.", 0, 2, "dec", RECORD),
                FieldSpec("Amount", 6, 9, "hex", AMOUNT),
                FieldSpec("Type", 9, 10, "hex", TYPE),
                FieldSpec("Terminal", 10, 16, "BCD", TERMINAL),
                FieldSpec("Original Fare", 16, 18, "hex", ORIGINAL_FARE),
                FieldSpec("Timestamp", 18, 22, "BCD", TIMESTAMP),
                if (usesSeconds) FieldSpec("Seconds", 22, 23, "BCD", TIMESTAMP)
                else FieldSpec("Subtype", 22, 23, "hex", SUBTYPE)
            )
        }
        if (sfi == 0x18 && size >= 23) {
            return listOf(
                FieldSpec("Record No.", 0, 2, "dec", RECORD),
                FieldSpec("Amount", if (protocol == "TU") 5 else 6, 9, "hex", AMOUNT),
                FieldSpec("Type", 9, 10, "hex", TYPE),
                FieldSpec("Terminal", 10, 16, "BCD", TERMINAL),
                FieldSpec("Timestamp", 16, 23, "BCD", TIMESTAMP)
            )
        }
        return emptyList()
    }

    fun colorizeHex(hex: String, fields: List<FieldSpec>): SpannableString {
        val sp = SpannableString(hex)
        val byteCount = hex.count { !it.isWhitespace() } / 2
        if (byteCount == 0) return sp
        val byteStartChar = IntArray(byteCount + 1)
        var byteIdx = 0
        var charIdx = 0
        while (byteIdx < byteCount) {
            while (charIdx < hex.length && hex[charIdx].isWhitespace()) charIdx++
            byteStartChar[byteIdx] = charIdx
            charIdx += 2
            byteIdx++
        }
        byteStartChar[byteCount] = hex.length
        for (field in fields) {
            val start = field.start.coerceIn(0, byteCount)
            val end = field.end.coerceIn(start, byteCount)
            if (start < end) {
                sp.setSpan(
                    ForegroundColorSpan(field.color),
                    byteStartChar[start],
                    byteStartChar[end],
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return sp
    }

    fun header(record: RawRecord): String {
        val protocol = record.protocol.ifBlank {
            record.selectedAid.takeIf { com.example.nfctransit.CardProfiles.isUnknownApp(it) } ?: "GEN"
        }
        val app = record.selectedAid.takeIf { it.isNotBlank() }?.let(::appLabel)
        val shown = TransitLabels.protocol(protocol)
        val source = if (app == null || app == protocol) shown else "$shown ($app)"
        return "SFI ${record.sfi.toSfiHex()}  $source  Rec ${record.recNo}"
    }

    /** 交易详情原始块标题：SFI + 协议（所属应用）；无协议/应用时只显示 SFI。 */
    fun blockTitle(sfi: Int, protocol: String, selectedAid: String?): String {
        val app = selectedAid?.takeIf { it.isNotBlank() }?.let(::appLabel)
        val source = when {
            protocol.isBlank() -> app
            app == null || app == protocol -> TransitLabels.protocol(protocol)
            else -> "${TransitLabels.protocol(protocol)} ($app)"
        }
        return if (source == null) "SFI ${sfi.toSfiHex()}" else "SFI ${sfi.toSfiHex()}  $source"
    }

    /** 记录所属应用：AID 本身是可读 ASCII（如 PAY.TICL）时显示名称，否则显示 AID。 */
    fun appLabel(aid: String): String {
        val bytes = runCatching { ApduUtil.hexToBytes(aid) }.getOrNull()
        return bytes?.takeIf { it.isNotEmpty() && it.all { b -> b.toInt() in 0x20..0x7E } }
            ?.toString(Charsets.US_ASCII) ?: aid
    }

    fun rangeText(start: Int, end: Int): String =
        if (end - start == 1) "$start" else "$start-${end - 1}"

    fun hexRange(hex: String, start: Int, end: Int): String {
        val compact = hex.filterNot { it.isWhitespace() }
        val from = (start * 2).coerceIn(0, compact.length)
        val to = (end * 2).coerceIn(from, compact.length)
        return compact.substring(from, to)
    }

    fun copyText(records: List<RawRecord>, octopusOffset: Long = OctopusReader.BALANCE_OFFSET): String {
        val out = StringBuilder()
        for (record in records) {
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(header(record)).append('\n').append(record.hex)
            val fields = fieldsFor(
                record.sfi, runCatching { ApduUtil.hexToBytes(record.hex).size }.getOrDefault(0), record.protocol, record.hex,
                recNo = record.recNo,
                octopusOffset = octopusOffset
            )
            for (field in fields) {
                val method = field.method.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
                out.append('\n').append("[${field.label} ${rangeText(field.start, field.end)}$method] ")
                    .append(hexRange(record.hex, field.start, field.end))
            }
        }
        return out.toString()
    }
}
