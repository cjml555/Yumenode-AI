package com.yumenode.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** El proyector visual se empareja por familia y talla; nunca a ciegas. */
class ModelPresetsMmprojTest {

    @Test
    fun empareja_la_misma_familia_y_talla() {
        assertTrue(ModelPresets.coincideMmproj(
            "qwen2-vl-2b-instruct-q4_k_m.gguf",
            "mmproj-qwen2-vl-2b-f16.gguf",
        ))
    }

    @Test
    fun no_cruza_tallas() {
        assertFalse(ModelPresets.coincideMmproj(
            "qwen2-vl-7b-instruct-q4_k_m.gguf",
            "mmproj-qwen2-vl-2b-f16.gguf",
        ))
    }

    @Test
    fun no_cruza_familias() {
        assertFalse(ModelPresets.coincideMmproj(
            "qwen2.5-0.5b-instruct-q4_k_m.gguf",
            "mmproj-qwen2-vl-2b-f16.gguf",
        ))
        assertFalse(ModelPresets.coincideMmproj(
            "gemma-2-2b-it-q4_k_m.gguf",
            "mmproj-qwen2-vl-2b-f16.gguf",
        ))
    }

    @Test
    fun un_archivo_que_no_es_mmproj_nunca_empareja() {
        assertFalse(ModelPresets.coincideMmproj(
            "qwen2-vl-2b-instruct-q4_k_m.gguf",
            "qwen2-vl-2b-instruct-q4_k_m.gguf",
        ))
    }
}
