package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Data URLs de imagen: lo que se acepta, lo que se rechaza y por qué. */
class ApiImagesTest {

    @Test
    fun lee_una_data_url_de_png() {
        val c = ApiImages.cabecera("data:image/png;base64,iVBORw0KGgo=")
        assertNotNull(c)
        assertEquals("image/png", c!!.mime)
        assertEquals("iVBORw0KGgo=", c.base64)
    }

    @Test
    fun acepta_jpeg_y_webp() {
        assertEquals("image/jpeg", ApiImages.cabecera("data:image/jpeg;base64,AAAA")!!.mime)
        assertEquals("image/webp", ApiImages.cabecera("data:image/webp;base64,AAAA")!!.mime)
    }

    @Test
    fun rechaza_lo_que_no_es_imagen() {
        assertNull(ApiImages.cabecera("data:text/plain;base64,AAAA"))
        assertNull(ApiImages.cabecera("https://example.com/foto.png"))
        assertNull(ApiImages.cabecera("data:image/png,AAAA"))          // sin base64
        assertNull(ApiImages.cabecera("data:image/png;base64,"))       // vacía
        assertFalse(ApiImages.valida("image/gif"))
    }

    @Test
    fun decodifica_base64_real() {
        val bytes = ApiImages.decodificar("aG9sYQ==")
        assertEquals("hola", String(bytes))
    }

    @Test
    fun el_motivo_del_rechazo_se_explica() {
        assertNull(ApiImages.problema(byteArrayOf(1, 2, 3), "image/png"))
        assertTrue(ApiImages.problema(byteArrayOf(), "image/png")!!.contains("vacía"))
        assertTrue(ApiImages.problema(byteArrayOf(1), "image/gif")!!.contains("no soportado"))
        val grande = ByteArray((ApiImages.MAX_BYTES + 1).toInt())
        assertTrue(ApiImages.problema(grande, "image/png")!!.contains("demasiado grande"))
    }
}
