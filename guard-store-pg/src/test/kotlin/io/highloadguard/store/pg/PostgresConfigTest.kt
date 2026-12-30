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
        assertThrows(IllegalArgumentException::class.java) {
            PostgresConfig("jdbc:postgresql://localhost:5432/guard", "user", "pass", schemaName = "bad; DROP TABLE x")
        }
        val cfg = PostgresConfig("jdbc:postgresql://localhost:5432/guard", "u", "p", maxPoolSize = 8, schemaName = "ton_guard")
        assertEquals(8, cfg.maxPoolSize)
        assertEquals("ton_guard", cfg.schemaName)
    }
}
