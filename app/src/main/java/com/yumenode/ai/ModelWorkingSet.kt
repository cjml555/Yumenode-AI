// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

/**
 * Modelos que la app ha cargado con éxito en esta instalación.
 *
 * Núcleo puro (sin Android) para poder probarlo en JVM: la evidencia de que un
 * modelo "funciona" es un registro de uso, no una lista escrita a mano.
 */
internal class ModelWorkingSet private constructor(private val names: Set<String>) {

    fun add(name: String): ModelWorkingSet = ModelWorkingSet(names + name)

    fun contains(name: String): Boolean = name in names

    fun toSet(): Set<String> = names

    companion object {
        val EMPTY = ModelWorkingSet(emptySet())

        fun from(names: Set<String>?): ModelWorkingSet = ModelWorkingSet(names.orEmpty())

        fun encode(set: ModelWorkingSet): Set<String> = set.names
    }
}
