package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Presets por familia: detección por nombre y valores razonables. */
class ModelPresetsTest {

    @Test fun qwen_is_detected_with_its_recommended_sampling() {
        val p = ModelPresets.presetFor("qwen2.5-0.5b-instruct-q4_k_m.gguf")
        assertEquals("Qwen2.5", p.family)
        assertEquals(0.7f, p.temperature, 1e-6f)
        assertEquals(0.8f, p.topP, 1e-6f)
        assertEquals(20, p.topK)
    }

    @Test fun qwen3_differs_from_qwen2_because_they_are_not_the_same_model() {
        val p = ModelPresets.presetFor("Qwen3-4B-Q4_K_M.gguf")
        assertEquals("Qwen3", p.family)
        assertEquals(0.6f, p.temperature, 1e-6f)
    }

    @Test fun gemma_gets_higher_temperature_and_no_dry() {
        val p = ModelPresets.presetFor("gemma-2-2b-instruct-q4_k_m.gguf")
        assertEquals("Gemma", p.family)
        assertEquals(1.0f, p.temperature, 1e-6f)
        assertEquals(0.0f, p.dryMultiplier, 1e-6f)
    }

    @Test fun llama_and_mistral_are_told_apart() {
        assertEquals("Llama 3", ModelPresets.presetFor("Llama-3.2-3B-Instruct-Q4_K_M.gguf").family)
        assertEquals("Mistral", ModelPresets.presetFor("mistral-7b-instruct-v0.3.Q4_K_M.gguf").family)
    }

    @Test fun unknown_and_null_fall_back_to_generic() {
        assertEquals("genérico", ModelPresets.presetFor(null).family)
        assertEquals("genérico", ModelPresets.presetFor("modelo-raro.gguf").family)
    }

    @Test fun detection_ignores_case() {
        assertEquals("Qwen2.5", ModelPresets.presetFor("QWEN2.5-7B-INSTRUCT.Q4_K_M.GGUF").family)
    }

    @Test fun summary_is_readable_and_mentions_dry_only_when_on() {
        val q = ModelPresets.summary("qwen2.5-0.5b-instruct-q4_k_m.gguf")
        assertTrue(q, q.startsWith("Qwen2.5 · temp 0.7"))
        assertTrue(q, q.contains("DRY 0.8"))
        val g = ModelPresets.summary("gemma-2-2b-instruct-q4_k_m.gguf")
        assertTrue(g, !g.contains("DRY"))
    }

    // ---- emparejamiento del draft (decodificación especulativa) ----

    @Test fun a_draft_of_the_same_family_is_accepted() {
        assertTrue(ModelPresets.isCompatibleDraft(
            "qwen2.5-7b-instruct-q4_k_m.gguf", "qwen2.5-0.5b-draft-q4_k_m.gguf"))
    }

    @Test fun a_draft_of_another_family_is_refused() {
        // Un draft de otra familia no comparte tokenizador: solo daría rechazos.
        assertFalse(ModelPresets.isCompatibleDraft(
            "gemma-2-2b-it-q4_k_m.gguf", "qwen2.5-0.5b-draft-q4_k_m.gguf"))
    }

    @Test fun a_file_that_does_not_say_draft_is_not_a_draft() {
        assertFalse(ModelPresets.isCompatibleDraft(
            "qwen2.5-7b-instruct-q4_k_m.gguf", "qwen2.5-0.5b-instruct-q4_k_m.gguf"))
    }

    @Test fun nulls_are_not_a_draft() {
        assertFalse(ModelPresets.isCompatibleDraft(null, "x-draft.gguf"))
        assertFalse(ModelPresets.isCompatibleDraft("x.gguf", null))
    }
}
