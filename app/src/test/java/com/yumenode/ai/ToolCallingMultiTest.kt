package com.yumenode.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Varias llamadas en un mismo turno ("parallel tool calls"): se aceptan y se descartan las que no
 * están declaradas — una inventada no debe llegar al cliente como `tool_call`.
 */
class ToolCallingMultiTest {

    private fun herramienta(nombre: String) = ToolCalling.Tool(
        name = nombre,
        description = "",
        parameters = JSONObject().put("type", "object"),
    )

    private val tools = listOf(herramienta("get_weather"), herramienta("get_time"))

    @Test
    fun dos_llamadas_en_un_objeto() {
        val salida = """
            {"tool_calls":[
              {"tool":"get_weather","arguments":{"city":"Toluca"}},
              {"tool":"get_time","arguments":{"city":"Toluca"}}
            ]}
        """.trimIndent()
        val r = ToolCalling.parseOutput(salida)
        assertEquals(2, r.calls.size)
        assertEquals("get_weather", r.calls[0].name)
        assertEquals("{\"city\":\"Toluca\"}", r.calls[0].arguments)
        assertEquals("get_time", r.calls[1].name)
        // El atajo sigue apuntando a la primera.
        assertEquals("get_weather", r.call?.name)
    }

    @Test
    fun dos_llamadas_en_un_array_suelto() {
        val salida = """[{"tool":"get_weather","arguments":{"city":"X"}},{"tool":"get_time","arguments":{}}]"""
        assertEquals(2, ToolCalling.parseOutput(salida).calls.size)
    }

    @Test
    fun la_llamada_sencilla_sigue_funcionando() {
        val r = ToolCalling.parseOutput("""{"tool":"get_weather","arguments":{"city":"Toluca"}}""")
        assertEquals(1, r.calls.size)
        assertEquals("get_weather", r.call?.name)
    }

    @Test
    fun una_respuesta_normal_no_es_llamada() {
        val r = ToolCalling.parseOutput("""{"answer":"Hace sol en Toluca."}""")
        assertTrue(r.calls.isEmpty())
        assertNull(r.call)
        assertEquals("Hace sol en Toluca.", r.answer)
    }

    @Test
    fun se_descartan_las_no_declaradas() {
        val llamadas = listOf(
            ToolCalling.Call("get_weather", "{}"),
            ToolCalling.Call("borrar_todo", "{}"),
            ToolCalling.Call("get_time", "{}"),
        )
        val validas = ToolCalling.declaradas(llamadas, tools)
        assertEquals(2, validas.size)
        assertTrue(validas.none { it.name == "borrar_todo" })
    }

    @Test
    fun rescata_llamadas_de_un_json_truncado() {
        // El 1.7B cortó el JSON a medias al llegar a max_tokens: la primera llamada está completa
        // y la segunda no. Se rescata la completa en vez de descartar todo.
        val truncado = "{\"tool_calls\":[{\"tool\":\"get_weather\",\"arguments\":{\"city\":\"Toluca\"}}," +
            "\"{\"tool\":\"get_time\",\"arguments\":"
        val llamadas = ToolCalling.llamadasDe(truncado, tools)
        assertEquals(1, llamadas.size)
        assertEquals("get_weather", llamadas[0].name)
        assertEquals("{\"city\":\"Toluca\"}", llamadas[0].arguments)
    }

    @Test
    fun llamadas_de_descarta_las_inventadas() {
        val texto = """{"tool_calls":[{"tool":"get_weather","arguments":{"city":"X"}},
                        {"tool":"borrar_todo","arguments":{}}]}"""
        val llamadas = ToolCalling.llamadasDe(texto, tools)
        assertEquals(1, llamadas.size)
        assertEquals("get_weather", llamadas[0].name)
    }

    @Test
    fun la_gramatica_permite_varias_cuando_hay_varias_herramientas() {
        val schema = JSONObject(ToolCalling.responseSchema(tools))
        val props = schema.getJSONObject("properties")
        val arr = props.getJSONObject("tool_calls")
        assertEquals("array", arr.getString("type"))
        assertEquals(2, arr.getInt("maxItems"))
        val enum = arr.getJSONObject("items").getJSONObject("properties")
            .getJSONObject("tool").getJSONArray("enum")
        assertEquals("get_weather", enum.getString(0))
    }
}
