package io.highloadguard.ton.crypto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TonAddressTest {

    @Test
    fun `round-trips raw and user-friendly TON addresses with CRC16 check`() {
        val raw = "0:" + "ab".repeat(32)
        val parsed = TonAddress.parse(raw)
        assertEquals(0, parsed.workchain)
        assertEquals(raw, parsed.toRawString())

        val eq = parsed.toUserFriendly(bounceable = true)
        val uq = parsed.toUserFriendly(bounceable = false)
        val testBounceable = parsed.toUserFriendly(bounceable = true, testOnly = true, urlSafe = false)
        assertTrue(eq.startsWith("EQ"))
        assertTrue(uq.startsWith("UQ"))
        assertTrue(testBounceable.startsWith("kQ"))
        assertEquals(parsed, TonAddress.parse(eq))
        assertEquals(parsed, TonAddress.parse(uq))
        assertEquals(parsed, TonAddress.parse(testBounceable))
    }

    @Test
    fun `rejects corrupted checksum or invalid format`() {
        val valid = TonAddress.parse("0:" + "12".repeat(32)).toUserFriendly()
        val tampered = valid.dropLast(1) + if (valid.last() == 'A') 'B' else 'A'
        assertTrue(TonAddress.isValid(valid))
        assertFalse(TonAddress.isValid(tampered))
        assertFalse(TonAddress.isValid("not-an-address"))
        assertFalse(TonAddress.isValid("0:1234"))
    }
}
