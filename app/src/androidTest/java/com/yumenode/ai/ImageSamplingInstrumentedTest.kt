// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Pruebas instrumentadas del camino real: `BitmapFactory.decodeStream` decodifica
 * píxeles de verdad, a diferencia de Robolectric que lo sustituye por una sombra.
 *
 * Sirven para lo que las pruebas JVM no pueden ver: que un PNG grande se
 * decodifique acotado y no a resolución completa.
 */
@RunWith(AndroidJUnit4::class)
class ImageSamplingInstrumentedTest {

    private fun encode(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { index ->
            // Patrón no plano: si el decodificador sesgase dimensiones se nota
            // en el resultado, y evita bitmaps que se puedan simplificar.
            val x = index % width
            val y = index / width
            0xFF000000.toInt() or (x % 256) or (y % 256 shl 8)
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    // Con paréntesis explícitos: el compilador de este proyecto no acepta lambda
    // en posición final cuando el segundo parámetro tiene valor por defecto.
    private fun decode(bytes: ByteArray, maxDimension: Int = ImageSampling.MAX_CHAT_DIMENSION): Bitmap? =
        ImageSampling.decode({ ByteArrayInputStream(bytes) }, maxDimension)

    @Test
    fun aLargeImageIsDecodedDownsampledToTheChatLimit() {
        val decoded = decode(encode(4000, 3000))

        assertNotNull(decoded)
        // 4000/4 = 1000, 3000/4 = 750
        assertEquals(1000, decoded!!.width)
        assertEquals(750, decoded.height)
    }

    @Test
    fun aMediumSquareIsHalvedNotReducedMore() {
        val decoded = decode(encode(2000, 2000))!!

        // 2000/2 = 1000; 2000/1 = 2000 > 1280
        assertEquals(1000, decoded.width)
        assertEquals(1000, decoded.height)
    }

    @Test
    fun smallImagesAreNotDownsampled() {
        val decoded = decode(encode(800, 600))!!

        assertEquals(800, decoded.width)
        assertEquals(600, decoded.height)
    }

    @Test
    fun theLongestSideIsWhatDecides() {
        // 4032 ancho y 2000 alto: el ancho fuerza el factor, no el área.
        val decoded = decode(encode(4032, 2000))!!

        assertEquals(1008, decoded.width)   // /4
        assertEquals(500, decoded.height)
        assertTrue(maxOf(decoded.width, decoded.height) <= ImageSampling.MAX_CHAT_DIMENSION)
    }

    @Test
    fun aCustomLimitIsHonouredOnRealDecoding() {
        val decoded = decode(encode(4000, 3000), 1000)!!

        assertEquals(1000, decoded.width)
        assertEquals(750, decoded.height)
    }

    @Test
    fun aStreamWithNoDataYieldsNull() {
        assertEquals(null, ImageSampling.decode({ null }))
        assertEquals(null, ImageSampling.decode({ ByteArrayInputStream(ByteArray(0)) }))
    }

    @Test
    fun aNonImageStreamYieldsNull() {
        val notAnImage = "esto no es un PNG".toByteArray()

        assertEquals(null, ImageSampling.decode({ ByteArrayInputStream(notAnImage) }))
    }
}
