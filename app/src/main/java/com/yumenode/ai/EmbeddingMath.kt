package com.yumenode.ai

import kotlin.math.sqrt

/** Utilidades puras sobre vectores de embeddings (testeables en la JVM). */
internal object EmbeddingMath {

    /**
     * Devuelve una copia con norma euclídea 1 (lista para similitud coseno).
     * Un vector nulo o con NaN/Inf se devuelve sin tocar para no inventar datos.
     */
    fun l2Normalize(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        val norm = sqrt(sum)
        if (norm == 0.0 || !norm.isFinite()) return v.copyOf()
        val inv = (1.0 / norm).toFloat()
        return FloatArray(v.size) { v[it] * inv }
    }

    fun l2Norm(v: FloatArray): Double {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        return sqrt(sum)
    }
}
