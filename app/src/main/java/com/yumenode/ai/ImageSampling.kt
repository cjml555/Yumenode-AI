// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Cálculo del factor de reducción (`inSampleSize`) usado al decodificar imágenes.
 *
 * Vive aparte de las pantallas porque es la única parte de la decodificación que
 * se puede razonar y probar sin Android: leer el tamaño con `inJustDecodeBounds`
 * y decodificar de verdad necesitan `BitmapFactory`, pero decidir **cuánto**
 * reducir es aritmética pura.
 *
 * Sin esto, una imagen de 100 MP compartida desde otra app se decodificaba a
 * resolución completa y agotaba la memoria del proceso.
 */
object ImageSampling {

    /** Lado mayor máximo al adjuntar una imagen al chat. */
    const val MAX_CHAT_DIMENSION = 1280

    /**
     * Factor potencia de dos que deja el lado mayor dentro de [maxDimension].
     *
     * Devuelve 1 para tamaños inválidos o ya pequeños: nunca 0, que
     * `BitmapFactory` rechazaría.
     */
    fun sampleSizeFor(width: Int, height: Int, maxDimension: Int = MAX_CHAT_DIMENSION): Int {
        if (width <= 0 || height <= 0 || maxDimension <= 0) return 1
        var sample = 1
        while (maxOf(width, height) / sample > maxDimension) sample *= 2
        return sample
    }

    /** Lee solo las dimensiones de un stream reabrible, sin decodificar píxeles. */
    fun readBounds(openStream: () -> java.io.InputStream?): BitmapFactory.Options {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        return bounds
    }

    /**
     * Decodifica con muestreo y devuelve el bitmap ya acotado.
     *
     * Única implementación del camino real: el decodificador hace dos pasadas
     * (dimensiones y píxeles) sobre el mismo stream, por eso el llamante debe
     * poder abrirlo dos veces, igual que hace un ContentResolver.
     */
    fun decode(openStream: () -> java.io.InputStream?, maxDimension: Int = MAX_CHAT_DIMENSION): Bitmap? {
        val bounds = readBounds(openStream)
        val sample = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxDimension)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return openStream()?.use { BitmapFactory.decodeStream(it, null, opts) }
    }
}
