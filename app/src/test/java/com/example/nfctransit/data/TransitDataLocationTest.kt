package com.example.nfctransit.data

import com.example.nfctransit.data.db.StationResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringReader

class TransitDataLocationTest {
    @Test
    fun versionCheckDoesNotReadThePolygonPayload() {
        val file = File("src/main/assets/data/city_boundaries.json")
        val header = file.reader().use { it.readTextPrefix() }
        val version = TransitData.readBoundaryVersion(StringReader(header))
        assertTrue(version.isNotBlank() && version != "0")
        assertEquals(version, file.reader().use(TransitData::readBoundaryVersion))
        assertEquals("0", TransitData.readBoundaryVersion(StringReader("""{"cities":[]}""")))
    }

    private fun java.io.Reader.readTextPrefix(): String {
        val buffer = CharArray(256)
        return String(buffer, 0, read(buffer))
    }

    @Test
    fun boundsPreserveDisjointPolygonsAndRejectTheGap() {
        fun square(x: Double) = listOf(
            listOf(x, 0.0), listOf(x + 1, 0.0), listOf(x + 1, 1.0), listOf(x, 1.0)
        )
        val boundary = TransitData.IndexedBoundary(CityBoundary(polygons = listOf(square(-3.0), square(2.0))))
        assertTrue(boundary.contains(-2.5, 0.5))
        assertTrue(boundary.contains(2.5, 0.5))
        assertFalse(boundary.contains(0.0, 0.5))
        assertFalse(boundary.contains(2.5, 2.0))
        assertFalse(TransitData.IndexedBoundary(CityBoundary()).contains(0.0, 0.0))
    }

    @Test
    fun stationWithoutCoordinatesUsesSourceCityAndSelectedLine() {
        val loaded = TransitData::class.java.getDeclaredField("loaded").apply { isAccessible = true }
        val devices = TransitData::class.java.getDeclaredField("byDeviceCode").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val index = devices.get(TransitData) as MutableMap<String, MutableList<StationResolution>>
        val wasLoaded = loaded.getBoolean(TransitData)
        val code = "010030085684"
        val previous = index[code]
        val foshan = StationResolution(
            cityId = 1, cityCode = "5880", cityName = "佛山", cityNameEn = "Foshan",
            lineId = 64, lineName = "2号线", lineNameEn = "Line 2", lineColor = null,
            stationId = 6995, stationName = "新站点", stationNameEn = null,
            standard = "YCT", transitType = "地铁", deviceCode = code
        )
        try {
            loaded.setBoolean(TransitData, true)
            index[code] = mutableListOf(foshan, foshan.copy(lineId = 68, cityCode = "5810"))
            val actual = TransitData.actualLocation(foshan.stationId, code, "0100", foshan.lineId, "YCT")
            assertEquals("5880", actual.cityCode)
            assertEquals(LocationSource.PARENT_DIRECTORY, actual.source)
            assertFalse(actual.routeEligible)
            val ambiguous = TransitData.actualLocation(foshan.stationId, code, "0100", standard = "YCT")
            assertEquals("0100", ambiguous.cityCode)
            assertEquals(LocationSource.DECLARED_CITY_FALLBACK, ambiguous.source)
        } finally {
            if (previous == null) index.remove(code) else index[code] = previous
            loaded.setBoolean(TransitData, wasLoaded)
        }
    }
}
