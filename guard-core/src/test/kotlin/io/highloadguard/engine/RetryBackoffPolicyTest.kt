package io.highloadguard.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RetryBackoffPolicyTest {

    @Test
    fun `scales exponentially up to maxBackoffMs and respects server Retry-After hint`() {
        val policy = RetryBackoffPolicy(minBackoffMs = 500L, maxBackoffMs = 10_000L, multiplier = 2.0)

        assertEquals(500L, policy.delayForAttempt(1))
        assertEquals(1_000L, policy.delayForAttempt(2))
        assertEquals(2_000L, policy.delayForAttempt(3))
        assertEquals(10_000L, policy.delayForAttempt(10))

        assertEquals(4_000L, policy.delayForAttempt(1, serverHintMs = 4_000L))
        assertEquals(10_000L, policy.delayForAttempt(1, serverHintMs = 60_000L))
    }

    @Test
    fun `rejects invalid bounds`() {
        assertThrows(IllegalArgumentException::class.java) { RetryBackoffPolicy(minBackoffMs = 0L) }
        assertThrows(IllegalArgumentException::class.java) { RetryBackoffPolicy(minBackoffMs = 5_000L, maxBackoffMs = 1_000L) }
    }
}
