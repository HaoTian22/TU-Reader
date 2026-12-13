package com.example.nfctransit.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TuLineRulesModTest {
    private fun parse(fields: String) = TuLineRules.parse(
        """{"format":2,"rules":[{"id":"sz","when":[{"target":"5180"},
            {"rec":"1E","nibbles":[20,24],$fields}],"then":{"line":"P2"}}]}"""
    )

    private fun records(field: String) = TuLineRules.Records("0".repeat(20) + field, null)

    @Test
    fun comparesDecimalRemainderOfHexSliceOnlyForShenzhen() {
        val rule = parse(""""eq":"7","mod":10,"radix":16""").rules.single()
        assertTrue(rule.matches(records("0011"), "5180"))
        assertFalse(rule.matches(records("0011"), "6020"))
        assertFalse(rule.matches(records("0027"), "5180"))
        assertFalse(rule.matches(records("00?7"), "5180"))
        assertFalse(rule.matches(records("007"), "5180"))
    }

    @Test
    fun defaultsToDecimalAndPreservesNegation() {
        val rule = parse(""""mod":10,"eq":"7","not":true""").rules.single()
        assertFalse(rule.matches(records("0027"), "5180"))
        assertTrue(rule.matches(records("000A"), "5180"))
        assertTrue(rule.matches(TuLineRules.Records(null, null), "5180"))
    }

    @Test
    fun invalidModuloConditionsDropTheRule() {
        val invalid = listOf("0", "-1", "1.5", "null", "\"10\"", "true").map { "\"mod\":$it,\"eq\":\"7\"" } +
            listOf("\"eq\":7", "\"eq\":\"10\"", "\"eq\":\"-1\"", "\"eq\":\"A\"", "\"range\":[1,7]",
                "\"eq\":\"7\",\"in\":[\"7\"]", "\"eq\":\"7\",\"radix\":16.5").map { "\"mod\":10,$it" }
        for (fields in invalid) {
            val set = parse(fields)
            assertTrue(fields, set.rules.isEmpty())
            assertEquals(fields, 1, set.dropped.size)
        }
    }
}
