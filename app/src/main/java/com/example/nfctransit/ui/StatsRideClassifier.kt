package com.example.nfctransit.ui

import com.example.nfctransit.model.TransitDirection
import com.example.nfctransit.model.UiTransaction
import java.util.Calendar
import java.util.IdentityHashMap

internal enum class StatsRideRole {
    EXCLUDED,         // 充值、0 元票务处理、0 元零售消费
    ENTRY_ONLY,       // 0 元进站（含协议明确 ENTRY 与启发式配对推断的进站）
    RETAIL_SPENDING,  // 付费零售消费（消费/便利店）：计入自定义图表，不计入乘车次数/线路/车站
    COMPLETED_RIDE    // 完成的乘车（含付费出行、明确 0 元 EXIT、单刷 0 元出行、启发式配对 0 元出站）
}

internal class StatsClassification(
    private val roles: IdentityHashMap<UiTransaction, StatsRideRole>
) {
    fun roleOf(tx: UiTransaction): StatsRideRole = roles[tx] ?: StatsRideRole.EXCLUDED

    fun countsAsRide(tx: UiTransaction): Boolean = roleOf(tx) == StatsRideRole.COMPLETED_RIDE

    fun countsInCustomChart(tx: UiTransaction): Boolean = when (roleOf(tx)) {
        StatsRideRole.COMPLETED_RIDE, StatsRideRole.RETAIL_SPENDING -> true
        else -> false
    }

    fun countsAsStationVisit(tx: UiTransaction): Boolean = when (roleOf(tx)) {
        StatsRideRole.COMPLETED_RIDE, StatsRideRole.ENTRY_ONLY -> true
        else -> false
    }

    internal fun copyRolesInto(target: IdentityHashMap<UiTransaction, StatsRideRole>) {
        target.putAll(roles)
    }
}

/** 多卡总览分类：逐卡独立分类后再合并，避免卡 A 的 0 元进站与卡 B 的出站误配对 */
internal fun classifyMultiCardTransactionsForStats(
    txnsByCard: Collection<List<UiTransaction>>
): StatsClassification {
    val merged = IdentityHashMap<UiTransaction, StatsRideRole>()
    for (cardTxns in txnsByCard) {
        classifyTransactionsForStats(cardTxns).copyRolesInto(merged)
    }
    return StatsClassification(merged)
}

private const val MAX_GATED_TRIP_MS = 4 * 60 * 60 * 1000L
private const val MIN_SAME_STATION_TRIP_MS = 10 * 60 * 1000L
private val RETAIL_TYPES = setOf("消费", "便利店")

private class TimedTx(
    val tx: UiTransaction,
    val timeMs: Long,
    val originalIndex: Int
)

/**
 * 统计层乘车角色分类：不修改 UiTransaction.direction，也不落库。
 * 应在按周期裁剪前对整卡完整交易列表调用，以保留跨周期的进出站配对上下文。
 */
internal fun classifyTransactionsForStats(txns: List<UiTransaction>): StatsClassification {
    val roles = IdentityHashMap<UiTransaction, StatsRideRole>(txns.size)
    val gatedGroups = mutableMapOf<Pair<String, String>, MutableList<TimedTx>>()

    txns.forEachIndexed { index, tx ->
        val role = when {
            isRecharge(tx) || tx.ticketProcessing -> StatsRideRole.EXCLUDED
            tx.transitType in RETAIL_TYPES ->
                if (tx.amountYuan > 0) StatsRideRole.RETAIL_SPENDING else StatsRideRole.EXCLUDED
            tx.amountYuan > 0 -> StatsRideRole.COMPLETED_RIDE
            tx.direction == TransitDirection.ENTRY -> StatsRideRole.ENTRY_ONLY
            tx.direction == TransitDirection.EXIT -> StatsRideRole.COMPLETED_RIDE
            gatedGroupOf(tx.transitType) == null -> StatsRideRole.COMPLETED_RIDE
            else -> StatsRideRole.ENTRY_ONLY
        }
        roles[tx] = role

        if (role != StatsRideRole.EXCLUDED && role != StatsRideRole.RETAIL_SPENDING) {
            val group = gatedGroupOf(tx.transitType)
            val timeMs = if (group != null) parseTimestampMs(tx.date, tx.time) else null
            if (group != null && timeMs != null) {
                gatedGroups.getOrPut(tx.cityName to group) { mutableListOf() }
                    .add(TimedTx(tx, timeMs, index))
            }
        }
    }

    for (group in gatedGroups.values) {
        group.sortWith(compareBy({ it.timeMs }, { it.tx.seq }, { -it.originalIndex }))
        val consumed = BooleanArray(group.size)

        // Pass 1：先让付费出站和协议明确出站认领紧邻的前一条 0 元进站，避免漏刷出站后错位配对
        for (i in group.indices) {
            val cur = group[i]
            if (cur.tx.amountYuan > 0 || cur.tx.direction == TransitDirection.EXIT) {
                consumed[i] = true
                if (i > 0 && !consumed[i - 1]) {
                    val prev = group[i - 1]
                    if (prev.tx.amountYuan == 0.0 && prev.tx.direction != TransitDirection.EXIT) {
                        val delta = cur.timeMs - prev.timeMs
                        if (delta in 1..MAX_GATED_TRIP_MS) {
                            consumed[i - 1] = true
                        }
                    }
                }
            }
        }

        // Pass 2：配对剩余相邻的 0 元记录（如上海地铁虚拟换乘第二段 0 元出站）
        var i = 0
        while (i < group.size - 1) {
            if (!consumed[i] && !consumed[i + 1]) {
                val a = group[i]
                val b = group[i + 1]
                if (a.tx.amountYuan == 0.0 && a.tx.direction != TransitDirection.EXIT &&
                    b.tx.amountYuan == 0.0 && b.tx.direction == null
                ) {
                    val delta = b.timeMs - a.timeMs
                    if (delta in 1..MAX_GATED_TRIP_MS &&
                        (!isSameKnownStation(a.tx, b.tx) || delta >= MIN_SAME_STATION_TRIP_MS)
                    ) {
                        consumed[i] = true
                        consumed[i + 1] = true
                        roles[b.tx] = StatsRideRole.COMPLETED_RIDE
                        i += 2
                        continue
                    }
                }
            }
            i++
        }
    }

    return StatsClassification(roles)
}

private fun isRecharge(tx: UiTransaction): Boolean =
    tx.typeHex == "02" || tx.amountText.startsWith("+") || tx.transitType == "充值" || tx.amountYuan < 0

private fun gatedGroupOf(transitType: String): String? = when (transitType) {
    "地铁", "轻轨", "单轨", "快轨", "磁浮" -> "RAIL"
    "有轨电车" -> "TRAM"
    "城际", "市域铁路", "铁路" -> "INTERCITY"
    else -> null
}

private fun parseTimestampMs(date: String, time: String): Long? {
    if (date.length != 10 || date[4] != '-' || date[7] != '-') return null
    val year = date.substring(0, 4).toIntOrNull() ?: return null
    val month = date.substring(5, 7).toIntOrNull() ?: return null
    val day = date.substring(8, 10).toIntOrNull() ?: return null
    if (time.length < 5 || time[2] != ':') return null
    val hour = time.substring(0, 2).toIntOrNull() ?: return null
    val minute = time.substring(3, 5).toIntOrNull() ?: return null
    val second = if (time.length >= 8 && time[5] == ':') {
        time.substring(6, 8).toIntOrNull() ?: return null
    } else if (time.length == 5) {
        0
    } else {
        return null
    }
    return try {
        val cal = Calendar.getInstance().apply {
            isLenient = false
            clear()
            set(year, month - 1, day, hour, minute, second)
            set(Calendar.MILLISECOND, 0)
        }
        cal.timeInMillis
    } catch (_: Exception) {
        null
    }
}

private fun isSameKnownStation(a: UiTransaction, b: UiTransaction): Boolean {
    if (a.stationId != null && b.stationId != null) return a.stationId == b.stationId
    val nameA = normalizeKnownStation(a.stationName) ?: return false
    val nameB = normalizeKnownStation(b.stationName) ?: return false
    return nameA == nameB
}

private fun normalizeKnownStation(raw: String): String? {
    val name = raw.trim()
    if (name.isEmpty() || name == "未知" ||
        name.startsWith("轨道交通") || name.startsWith("公共交通") || name.startsWith("广州公交")
    ) return null
    return name
}
