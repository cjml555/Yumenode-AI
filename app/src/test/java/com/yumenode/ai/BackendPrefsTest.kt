package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** El backend se recuerda por archivo de modelo, con el último usado como respaldo. */
class BackendPrefsTest {

    @Test
    fun cada_modelo_tiene_su_clave() {
        assertTrue(BackendPrefs.clave("a.gguf") != BackendPrefs.clave("b.gguf"))
        assertEquals("chatBackendGpu:a.gguf", BackendPrefs.clave("a.gguf"))
    }

    @Test
    fun el_valor_propio_manda() {
        assertTrue(BackendPrefs.elegido(true, global = false))
        assertFalse(BackendPrefs.elegido(false, global = true))
    }

    @Test
    fun sin_valor_propio_se_hereda_el_ultimo_usado() {
        assertTrue(BackendPrefs.elegido(null, global = true))
        assertFalse(BackendPrefs.elegido(null, global = false))
    }
}
