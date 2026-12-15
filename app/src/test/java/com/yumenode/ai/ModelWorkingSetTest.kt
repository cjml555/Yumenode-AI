// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelWorkingSetTest {

    @Test
    fun emptyKnowsNothing() {
        val set = ModelWorkingSet.EMPTY
        assertFalse(set.contains("gemma-2-2b-it-q4_k_m.gguf"))
        assertTrue(ModelWorkingSet.encode(set).isEmpty())
    }

    @Test
    fun addMakesTheModelVisibleAndKeepsTheRest() {
        val set = ModelWorkingSet.EMPTY.add("a.gguf").add("b.litertlm")
        assertTrue(set.contains("a.gguf"))
        assertTrue(set.contains("b.litertlm"))
        assertEquals(setOf("a.gguf", "b.litertlm"), ModelWorkingSet.encode(set))
    }

    @Test
    fun addingTheSameModelTwiceIsIdempotent() {
        val once = ModelWorkingSet.EMPTY.add("a.gguf")
        val twice = once.add("a.gguf")
        assertEquals(once.toSet(), twice.toSet())
        assertEquals(1, twice.toSet().size)
    }

    @Test
    fun roundTripThroughPrefsStyleSetKeepsEveryEntry() {
        val original = ModelWorkingSet.EMPTY.add("x.gguf").add("y.litertlm").add("z.safetensors")
        val decoded = ModelWorkingSet.from(ModelWorkingSet.encode(original))
        assertEquals(original.toSet(), decoded.toSet())
        assertTrue(decoded.contains("z.safetensors"))
        assertFalse(decoded.contains("nope.gguf"))
    }

    @Test
    fun fromNullIsEmpty() {
        assertTrue(ModelWorkingSet.from(null).toSet().isEmpty())
    }
}
