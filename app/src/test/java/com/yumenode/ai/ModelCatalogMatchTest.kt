package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Nombres al estilo Ollama → clave del catálogo, sin adivinar cuando hay varias. */
class ModelCatalogMatchTest {

    private val catalogo = listOf(
        "qwen-3-1.7b-litert.litertlm" to "qwen-3-1.7b-litert.litertlm",
        "qwen-3-4b-litert.litertlm" to "qwen-3-4b-litert.litertlm",
        "qwen2.5-coder-0.5b-instruct-q4_k_m.gguf" to "qwen2.5-coder-0.5b-instruct-q4_k_m.gguf",
        "gemma-2-2b-it-q4_k_m.gguf" to "gemma-2-2b-it-q4_k_m.gguf",
    )

    @Test
    fun la_clave_exacta_gana() {
        assertEquals("qwen-3-1.7b-litert.litertlm",
            ModelCatalogMatch.mejor("qwen-3-1.7b-litert", catalogo))
    }

    @Test
    fun acepta_el_nombre_del_archivo() {
        assertEquals("gemma-2-2b-it-q4_k_m.gguf",
            ModelCatalogMatch.mejor("gemma-2-2b-it-q4_k_m.gguf", catalogo))
        assertEquals("gemma-2-2b-it-q4_k_m.gguf",
            ModelCatalogMatch.mejor("gemma_2_2b_it_q4_k_m", catalogo))
    }

    @Test
    fun la_talla_desempata() {
        // "qwen3:1.7b" corta en ':' pero la talla sirve de pista
        assertEquals("qwen-3-1.7b-litert.litertlm",
            ModelCatalogMatch.mejor("qwen3:1.7b", catalogo))
    }

    @Test
    fun con_varias_candidatas_no_elige() {
        // "qwen3" a secas encaja con dos: no se adivina
        assertNull(ModelCatalogMatch.mejor("qwen3", catalogo))
    }

    @Test
    fun lo_desconocido_devuelve_null() {
        assertNull(ModelCatalogMatch.mejor("llama3:8b", catalogo))
        assertNull(ModelCatalogMatch.mejor("   ", catalogo))
    }
}
