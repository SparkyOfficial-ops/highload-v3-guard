package io.highloadguard.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class QueryIdTest {

    @Test
    fun `encodes and decodes shift and bit_number across 23 bits`() {
        val q = QueryId(shift = 42, bitNumber = 777)
        assertEquals((42 shl 10) or 777, q.rawValue)
        assertEquals(q, QueryId.fromRaw(q.rawValue))
    }

    @Test
    fun `rejects bit 1023 and shift 8192`() {
        assertThrows(IllegalArgumentException::class.java) { QueryId(0, 1023) }
        assertThrows(IllegalArgumentException::class.java) { QueryId(8192, 0) }
        assertThrows(IllegalArgumentException::class.java) { QueryId(-1, 0) }
        assertThrows(IllegalArgumentException::class.java) { QueryId(0, -1) }
    }

    @Test
    fun `advances bit_number then rolls shift and wraps around at end`() {
        assertEquals(QueryId(0, 1), QueryId(0, 0).next())
        assertEquals(QueryId(1, 0), QueryId(0, QueryId.MAX_BIT_NUMBER).next())
        assertEquals(QueryId(0, 0), QueryId(QueryId.MAX_SHIFT, QueryId.MAX_BIT_NUMBER).next())
    }

    @Test
    fun `orders by raw value and exposes exact total slot count`() {
        assertEquals(8192L * 1023L, QueryId.TOTAL_SLOTS)
        assertEquals(-1, QueryId(0, 10).compareTo(QueryId(1, 0)))
    }
}
