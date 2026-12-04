package com.example.nfctransit

import com.example.nfctransit.data.RecordDecoder
import org.junit.Assert.*
import org.junit.Test

/** 武汉通（澳门通联名，非交通联合）实卡数据：GitHub issue #47，2026-12-02 充值 ¥10，12-04 读到余额 000003E8。 */
class WuhanTongTest {
    private class FakeChannel(val reply: (String) -> ByteArray) : CardChannel {
        override var timeout = 3000
        override fun connect() {}
        override fun close() {}
        override fun transceive(command: ByteArray): ByteArray = reply(ApduUtil.bytesToHex(command))
    }

    private fun ok(hex: String) = ApduUtil.hexToBytes(hex + "9000")
    private val fail = ApduUtil.hexToBytes("6A82")
    private fun sel(aid: String) = ApduUtil.bytesToHex(ApduUtil.buildSelectByName(aid))

    private val ap = (1..5).map { "41503${it}2E5748435443" }  // AP1..AP5.WHCTC
    private val pse1 = "315041592E5359532E4444463031"
    private val pseFci = "6F15840E315041592E5359532E4444463031A503880101"
    private val fci = mapOf(
        ap[0] to "6F3384094150312E5748435443A5269F0801029F0C1F000200270000000001010000802711089862527820251211203512110186A0",
        ap[1] to "6F0B84094150322E5748435443",
        ap[2] to "6F3384094150332E5748435443A5269F0801029F0C1F000200270000000000010000802711089862527820251211202612110002DA",
        ap[3] to "6F0B84094150342E5748435443",
        ap[4] to "6F0B84094150352E5748435443"
    )
    private val directory = (1..5).map { "701361114F0941503${it}2E5748435443500450424F43" }
    private val mf05 = "000200202512110100000000016811082035121120251211080100"
    private val mf0a = "8986252785FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF"
    private val topUp = "0002000000000003E80210279900000320261202123728"

    /** 按当前选中的应用回复；每条命令推进 [msPerCommand] 毫秒的模拟时钟。 */
    private class Card(val msPerCommand: Long) { var now = 0L; var current = "" }

    private fun channel(card: Card) = FakeChannel { command ->
        card.now += card.msPerCommand
        when {
            command == "00A40000023F00" -> { card.current = "3F00"; ok(pseFci) }
            command == sel(pse1) -> { card.current = pse1; ok(pseFci) }
            fci.keys.any { command == sel(it) } -> {
                card.current = fci.keys.first { command == sel(it) }
                ok(fci.getValue(card.current))
            }
            command.startsWith("00A4") -> fail.also { card.current = "" }
            command == "805C000204" -> when (card.current) {
                ap[4] -> fail
                ap[0] -> ok("000003E8")
                else -> ok("00000000")
            }
            card.current == "3F00" || card.current == pse1 -> when (command) {
                ApduUtil.bytesToHex(ApduUtil.buildReadBinary(0x0A)) -> ok(mf0a)
                ApduUtil.bytesToHex(ApduUtil.buildReadBinary(0x05)) -> ok(mf05)
                else -> (1..5).firstOrNull { command == ApduUtil.bytesToHex(ApduUtil.buildReadRecord(0x01, it, 0)) }
                    ?.let { ok(directory[it - 1]) } ?: fail
            }
            card.current == ap[0] && command == ApduUtil.bytesToHex(ApduUtil.buildReadRecord(0x18, 1, 0x17)) -> ok(topUp)
            else -> fail
        }
    }

    @Test fun readsWuhanTongCardNumberValidityAndTransactions() {
        val card = Card(0)
        val result = TransitCardReader(channel(card)) { card.now }.read()
        assertEquals("WHT", result.matchedProfile?.cardType)
        assertEquals("8986252785", result.cardInfo?.cardNumber)
        assertEquals("20251211", result.cardInfo?.validFrom)
        assertEquals("20351211", result.cardInfo?.validTo)
        assertEquals(1000L, result.balanceFen)
        val wallet = result.appReads.single { it.selectedAid == CardProfiles.WHT_AID }
        assertEquals("8986252785", wallet.cardNumber)
        assertEquals(1000L, wallet.balanceFen)
        assertEquals("000003E8", wallet.balanceResp)
        // 卡号文件只入库一次（核心读取已收，MF 探测跳过）
        assertEquals(1, result.rawRecords.count { it.selectedAid == "3F00" && it.sfi == 0x0A })

        val records = RecordDecoder.transactionRecords("WHT", result.rawRecords)
        assertEquals(listOf(topUp), records.map { it.hex })
        val txn = RecordDecoder.decodeCard("WHT", records, null, 2026).display.single()
        assertEquals("20261202", txn.date)
        assertEquals("123728", txn.time)
        assertEquals("02", txn.typeHex)
        assertEquals(1000L, txn.amountFen)
    }

    @Test fun slowCardStillReachesEveryApplicationAndMf() {
        // 每条命令 20 ms：旧实现按顺序每应用 1.5 s，AP4/AP5/MF 会被 4 s 总预算饿死
        val card = Card(20)
        val result = TransitCardReader(channel(card)) { card.now }.read()
        assertEquals("WHT", result.matchedProfile?.cardType)
        for (aid in ap.drop(1)) {
            assertTrue("$aid selected", result.rawLog.any { it.startsWith("PROBE $aid BALANCE") })
        }
        assertTrue(result.rawRecords.any { it.selectedAid == "3F00" && it.sfi == 0x05 && it.hex == mf05 })
        // AMTJAVACARD 也在应用枚举中探测
        assertTrue(result.rawLog.any { it.startsWith("SELECT AID ${CardProfiles.MPASS_SIM_AID}") })
    }
}
