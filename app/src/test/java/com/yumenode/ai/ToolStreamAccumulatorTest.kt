package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ensamblado de los `delta.tool_calls` que emite el camino chat del binding. */
class ToolStreamAccumulatorTest {

    private fun chunk(delta: String, finish: String? = null) =
        """{"choices":[{"index":0,"delta":$delta,"finish_reason":${finish?.let { "\"$it\"" } ?: "null"}}]}"""

    @Test fun text_only_stream_accumulates_content() {
        val a = ToolStreamAccumulator()
        assertEquals("Hola", a.feed(chunk("""{"content":"Hola"}""")))
        assertEquals(" mundo", a.feed(chunk("""{"content":" mundo"}""")))
        assertEquals("Hola mundo", a.content.toString())
        assertTrue(a.calls().isEmpty())
    }

    @Test fun tool_call_arguments_arrive_in_pieces() {
        val a = ToolStreamAccumulator()
        a.feed(chunk("""{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"get_weather","arguments":""}}]}"""))
        a.feed(chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"{\"city\":"}}]}"""))
        a.feed(chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"\"Toluca\"}"}}]}"""))
        a.feed(chunk("""{}""", finish = "tool_calls"))

        val calls = a.calls()
        assertEquals(1, calls.size)
        assertEquals("get_weather", calls[0].name)
        assertEquals("""{"city":"Toluca"}""", calls[0].arguments)
        assertEquals("call_1", calls[0].id)
        assertEquals("tool_calls", a.finishReason)
    }

    @Test fun two_calls_are_kept_apart_by_index() {
        val a = ToolStreamAccumulator()
        a.feed(chunk("""{"tool_calls":[{"index":0,"id":"a","function":{"name":"uno","arguments":"{"}}]}"""))
        a.feed(chunk("""{"tool_calls":[{"index":1,"id":"b","function":{"name":"dos","arguments":"{"}}]}"""))
        a.feed(chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}"""))
        a.feed(chunk("""{"tool_calls":[{"index":1,"function":{"arguments":"}"}}]}"""))

        val calls = a.calls()
        assertEquals(listOf("uno", "dos"), calls.map { it.name })
        assertEquals(listOf("{}", "{}"), calls.map { it.arguments })
        assertEquals(listOf("a", "b"), calls.map { it.id })
    }

    @Test fun malformed_chunk_does_not_break_the_stream() {
        val a = ToolStreamAccumulator()
        assertEquals("", a.feed("no es json"))
        assertEquals("", a.feed("""{"choices":[]}"""))
        assertEquals("ok", a.feed(chunk("""{"content":"ok"}""")))
    }

    @Test fun missing_id_and_arguments_get_safe_defaults() {
        val a = ToolStreamAccumulator()
        a.feed(chunk("""{"tool_calls":[{"index":0,"function":{"name":"ping"}}]}"""))
        val c = a.calls().single()
        assertTrue(c.id.startsWith("call_"))
        assertEquals("ping", c.name)
        assertEquals("{}", c.arguments)
    }

    @Test fun finish_reason_is_null_until_the_end() {
        val a = ToolStreamAccumulator()
        a.feed(chunk("""{"content":"x"}"""))
        assertNull(a.finishReason)
    }
}
