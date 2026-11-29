package com.yumenode.ai

import com.yumenode.ai.ApiProtocols.Familia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Clasificación de rutas por familia y respeto de los interruptores de Ajustes. */
class ApiProtocolsTest {

    @Test
    fun cada_ruta_cae_en_su_familia() {
        assertEquals(Familia.OLLAMA, ApiProtocols.familia("/api/chat"))
        assertEquals(Familia.OLLAMA, ApiProtocols.familia("/api/tags"))
        assertEquals(Familia.ANTHROPIC, ApiProtocols.familia("/v1/messages"))
        assertEquals(Familia.ANTHROPIC, ApiProtocols.familia("/v1/messages/count_tokens"))
        assertEquals(Familia.RESPONSES, ApiProtocols.familia("/v1/responses"))
        assertEquals(Familia.LLAMACPP, ApiProtocols.familia("/infill"))
        assertEquals(Familia.LLAMACPP, ApiProtocols.familia("/tokenize"))
        assertEquals(Familia.OPENAI, ApiProtocols.familia("/v1/chat/completions"))
        assertEquals(Familia.OPENAI, ApiProtocols.familia("/v1/models"))
    }

    @Test
    fun con_todo_apagado_solo_queda_openai() {
        val soloOpenAi = ApiProtocols.permitido(
            "POST", "/v1/chat/completions", ollama = false, anthropic = false,
            responses = false, llamacpp = false,
        )
        assertTrue(soloOpenAi)
        assertFalse(ApiProtocols.permitido("POST", "/api/chat", false, false, false, false))
        assertFalse(ApiProtocols.permitido("POST", "/v1/messages", false, false, false, false))
        assertFalse(ApiProtocols.permitido("POST", "/v1/responses", false, false, false, false))
        assertFalse(ApiProtocols.permitido("POST", "/infill", false, false, false, false))
    }

    @Test
    fun el_latido_no_se_apaga_nunca() {
        assertTrue(ApiProtocols.permitido("GET", "/health", false, false, false, false))
        assertTrue(ApiProtocols.permitido("GET", "/", false, false, false, false))
    }

    @Test
    fun abrir_una_familia_no_abre_las_demas() {
        assertTrue(ApiProtocols.permitido("POST", "/api/chat", ollama = true, anthropic = false, responses = false, llamacpp = false))
        assertFalse(ApiProtocols.permitido("POST", "/v1/messages", ollama = true, anthropic = false, responses = false, llamacpp = false))
    }
}
