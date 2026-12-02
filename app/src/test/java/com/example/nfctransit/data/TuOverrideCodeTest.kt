package com.example.nfctransit.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Issue #48：「报告」默认填 1E 第 10..17 字节（14 位），轨道只在前 8 位内匹配。样本来自该 issue（济南地铁）。 */
class TuOverrideCodeTest {
    @Test
    fun railCodeTruncatedToLineStation() {
        assertEquals("08001200", TransitData.normalizeTuOverrideCode("08001200910000", "地铁"))
    }

    @Test
    fun busCodeKeptWhole() {
        assertEquals("08001200910000", TransitData.normalizeTuOverrideCode("08001200910000", "公交"))
    }

    @Test
    fun shortRailCodeUnchanged() {
        assertEquals("0800", TransitData.normalizeTuOverrideCode("0800", "地铁"))
    }
}
