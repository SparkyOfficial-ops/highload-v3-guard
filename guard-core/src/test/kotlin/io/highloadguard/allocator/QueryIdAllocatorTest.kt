package io.highloadguard.allocator

import io.highloadguard.model.QueryId
import io.highloadguard.model.QueryIdCursor
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class QueryIdAllocatorTest {

    @Test
    fun `starts at zero when cursor is null and wraps within custom bounds`() {
        val policy = SlotWindowPolicy(
            contractTimeoutSeconds = 300,
            safetyMarginSeconds = 30,
            maxShift = 1,
            maxBitNumber = 2,
        )
        val allocator = DefaultQueryIdAllocator(policy)

        assertEquals(QueryId(0, 0), allocator.computeNext(null))
        assertEquals(QueryId(0, 2), allocator.computeNext(QueryIdCursor("EQTest", 0, 1, 0L)))
        assertEquals(QueryId(1, 0), allocator.computeNext(QueryIdCursor("EQTest", 0, 2, 0L)))
        assertEquals(QueryId(0, 0), allocator.computeNext(QueryIdCursor("EQTest", 1, 2, 0L)))
    }

    @Test
    fun `prevents slot reuse until released_at + timeout + safetyMargin`() {
        val policy = SlotWindowPolicy(contractTimeoutSeconds = 600, safetyMarginSeconds = 60)
        val allocator = DefaultQueryIdAllocator(policy)
        val releasedAt = 1_000_000L

        assertThrows(QueryIdExhaustedException::class.java) {
            allocator.verifyReusable("EQWallet", QueryId(0, 0), releasedAt, releasedAt + 660_000L)
        }

        assertDoesNotThrow {
            allocator.verifyReusable("EQWallet", QueryId(0, 0), releasedAt, releasedAt + 660_001L)
        }
    }
}
