// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * El cálculo de muestreo es la parte de la decodificación acotada que se puede
 * probar en JVM: `BitmapFactory` no existe fuera de Android y Robolectric lo
 * sustituye por sombras que no decodifican imágenes reales.
 */
class ImageSamplingTest {

    @Test
    fun smallImagesAreNotDownsampled() {
        assertEquals(1, ImageSampling.sampleSizeFor(640, 480))
        assertEquals(1, ImageSampling.sampleSizeFor(1280, 720))
        assertEquals(1, ImageSampling.sampleSizeFor(720, 1280))
    }

    @Test
    fun justOverTheLimitHalvesOnce() {
        assertEquals(2, ImageSampling.sampleSizeFor(1281, 720))
        assertEquals(2, ImageSampling.sampleSizeFor(2560, 1440))
    }

    @Test
    fun largeImagesAreReducedUntilTheyFit() {
        // 4000/4 = 1000 <= 1280
        assertEquals(4, ImageSampling.sampleSizeFor(4000, 3000))
        // 8000/8 = 1000; 8000/4 = 2000 > 1280
        assertEquals(8, ImageSampling.sampleSizeFor(8000, 6000))
        // 12 MP de móvil
        assertEquals(4, ImageSampling.sampleSizeFor(4032, 3024))
    }

    @Test
    fun theLongestSideDecidesNotTheArea() {
        assertEquals(8, ImageSampling.sampleSizeFor(10000, 400))
        assertEquals(1, ImageSampling.sampleSizeFor(1280, 400))
    }

    @Test
    fun degenerateDimensionsReturnOne() {
        assertEquals(1, ImageSampling.sampleSizeFor(0, 0))
        assertEquals(1, ImageSampling.sampleSizeFor(-5, 100))
        assertEquals(1, ImageSampling.sampleSizeFor(100, -5))
        // Un bounds que no se pudo leer deja outWidth/outHeight en -1.
        assertEquals(1, ImageSampling.sampleSizeFor(-1, -1))
    }

    @Test
    fun aCustomLimitIsHonoured() {
        assertEquals(1, ImageSampling.sampleSizeFor(800, 600, maxDimension = 800))
        assertEquals(2, ImageSampling.sampleSizeFor(801, 600, maxDimension = 800))
    }

    @Test
    fun theResultIsAlwaysAPowerOfTwoAndNeverZero() {
        for (w in listOf(1, 1279, 1281, 5000, 20000)) {
            val s = ImageSampling.sampleSizeFor(w, w)
            assertEquals(true, s > 0)
            assertEquals(0, s and (s - 1)) // potencia de dos
        }
    }
}
