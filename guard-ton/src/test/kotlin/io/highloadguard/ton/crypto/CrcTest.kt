package io.highloadguard.ton.crypto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CrcTest {

    @Test
    fun `matches standard CRC16-CCITT and CRC32C check values`() {
        val sample = "123456789".toByteArray()
        assertEquals(0x31C3, Crc.crc16Ccitt(sample))
        assertEquals(0xE3069283.toInt(), Crc.crc32c(sample))
    }
}
