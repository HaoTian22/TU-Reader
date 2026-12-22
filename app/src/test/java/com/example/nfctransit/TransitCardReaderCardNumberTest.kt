package com.example.nfctransit

import org.junit.Assert.assertEquals
import org.junit.Test

class TransitCardReaderCardNumberTest {

    @Test
    fun cuCardNumberUsesEightHexBytesFromOffset12() {
        val data = ByteArray(12) + ApduUtil.hexToBytes("0123456789ABCDEF")

        assertEquals("81985529216486895", parseCuCardNumber(data))
    }

    @Test
    fun cuCardNumberRemainsPositiveWhenHighestBitIsSet() {
        val data = ByteArray(12) + ApduUtil.hexToBytes("FFFFFFFFFFFFFFFF")

        assertEquals("18446744073709551615", parseCuCardNumber(data))
    }
}
