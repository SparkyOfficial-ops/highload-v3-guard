package io.highloadguard.store.pg

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PostgresConfigTest {

    @Test
    fun `validates jdbcUrl and pool size`() {
        assertThrows(IllegalArgumentException::class.java) {
            PostgresConfig("   ", "user", "pass")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PostgresConfig("jdbc:postgresql://localhost:5432/guard", "user", "pass", maxPoolSize = 0)
        }
        val cfg = PostgresConfig("jdbc:postgresql://localhost:5432/guard", "u", "p", maxPoolSize = 8)
        assertEquals(8, cfg.maxPoolSize)
    }
}
