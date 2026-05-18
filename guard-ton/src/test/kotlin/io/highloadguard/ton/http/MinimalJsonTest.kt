package io.highloadguard.ton.http

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MinimalJsonTest {

    @Test
    fun `parses nested objects, arrays, escapes, booleans, nulls, and numbers`() {
        val raw = """{"ok":true,"n":-42,"arr":[1,"hi\n\"there\"",null,false],"nested":{"u":"\u0041"}}"""
        val obj = MinimalJson.asObject(MinimalJson.parse(raw))!!
        assertEquals(true, obj["ok"])
        assertEquals(-42L, obj["n"])

        val arr = MinimalJson.asArray(obj["arr"])!!
        assertEquals(1L, arr[0])
        assertEquals("hi\n\"there\"", arr[1])
        assertNull(arr[2])
        assertEquals(false, arr[3])

        val nested = MinimalJson.asObject(obj["nested"])!!
        assertEquals("A", nested["u"])
    }
}
