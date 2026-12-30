package io.highloadguard.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CliArgsParserTest {

    @Test
    fun `parses subcommand, positionals, key-value options, equals syntax, and flags`() {
        val parsed = CliArgsParser.parse(
            arrayOf("inspect-batch", "42", "--db=/tmp/a.db", "--wallet", "EQW", "--check-onchain")
        )
        assertEquals("inspect-batch", parsed.command)
        assertEquals(listOf("42"), parsed.positionals)
        assertEquals("/tmp/a.db", parsed.opt("db"))
        assertEquals("EQW", parsed.opt("wallet"))
        assertTrue(parsed.hasFlag("check-onchain"))
    }

    @Test
    fun `defaults to help on empty args`() {
        val parsed = CliArgsParser.parse(emptyArray())
        assertEquals("help", parsed.command)
    }

    @Test
    fun `keeps positional argument after known boolean flag`() {
        val parsed = CliArgsParser.parse(arrayOf("inspect-batch", "--raw-boc", "42", "--check-onchain"))
        assertEquals("inspect-batch", parsed.command)
        assertEquals(listOf("42"), parsed.positionals)
        assertTrue(parsed.hasFlag("raw-boc"))
        assertTrue(parsed.hasFlag("check-onchain"))
    }
}
