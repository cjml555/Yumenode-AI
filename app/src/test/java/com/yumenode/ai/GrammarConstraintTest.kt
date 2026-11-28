package com.yumenode.ai

import net.ladenthin.llama.parameters.InferenceParameters
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decodificación restringida: fija CUÁL es el campo que viaja al motor.
 *
 * El binding (java-llama.cpp 6.0.0) construye la petición del servidor embebido
 * con un mapa de campos; el lado nativo sólo reconoce `json_schema` y descarta
 * `grammar` sin error. Por eso `withGrammar(schemaToGbnf(...))` no restringía
 * nada y el modelo se salía del schema (verificado en dispositivo con enum,
 * pattern y minimum=maximum). Este test lo deja escrito para que nadie lo
 * vuelva a "arreglar" pasando GBNF a mano.
 */
class GrammarConstraintTest {

    private val schema = """{"type":"object","properties":{"x":{"enum":["KRAKEN","PULPO"]}},"required":["x"]}"""

    @Test fun json_schema_is_the_field_the_engine_reads() {
        // toJson() sí expone el contenido (toString() ofusca los valores).
        val wire = InferenceParameters.empty().withJsonSchema(schema).toJson()
        assertTrue("la petición debe llevar el campo json_schema: $wire", wire.contains("json_schema"))
        assertTrue("el schema viaja tal cual: $wire", wire.contains("KRAKEN"))
        assertFalse("no debe inventarse un campo grammar: $wire", wire.contains("grammar"))
    }

    @Test fun grammar_field_is_the_one_that_gets_dropped() {
        // Caracterización de la trampa: withGrammar existe y compila, pero su
        // campo es justo el que el nativo ignora. Si algún día el binding lo
        // soporta, este test fallará y habrá que revisar la decisión.
        val wire = InferenceParameters.empty().withGrammar("root ::= \"x\"").toJson()
        assertTrue(wire, wire.contains("grammar"))
        assertFalse(wire, wire.contains("json_schema"))
    }

    @Test fun tool_envelope_schema_offers_call_or_answer() {
        val tools = listOf(
            ToolCalling.Tool("get_weather", "clima", org.json.JSONObject("""{"type":"object"}""")),
        )
        val s = ToolCalling.responseSchema(tools, forced = null)
        assertTrue(s, s.contains("get_weather"))
        assertTrue("debe permitir responder sin herramienta", s.contains("answer"))
        val forced = ToolCalling.responseSchema(tools, forced = "get_weather")
        assertTrue(forced, forced.contains("\"required\""))
    }

    @Test fun json_object_mode_becomes_a_permissive_object_schema() {
        val req = org.json.JSONObject("""{"response_format":{"type":"json_object"}}""")
        assertTrue(ToolCalling.responseFormatSchema(req)!!.contains("\"object\""))
    }
}
