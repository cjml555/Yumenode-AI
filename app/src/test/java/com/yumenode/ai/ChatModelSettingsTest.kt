package com.yumenode.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ajustes de modelo de chat: pooling de embeddings, normalización L2 y LoRA.
 * Fija también que los request codes de Activity no colisionen (un 1004 duplicado
 * mandaba el picker del tagger ONNX al manejador del LoRA de chat).
 */
class ChatModelSettingsTest {

    // ---- EmbeddingMath ----

    @Test fun l2_normalize_gives_unit_norm() {
        val v = EmbeddingMath.l2Normalize(floatArrayOf(3f, 4f))
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), v, 1e-6f)
        assertEquals(1.0, EmbeddingMath.l2Norm(v), 1e-6)
    }

    @Test fun l2_normalize_is_idempotent() {
        val once = EmbeddingMath.l2Normalize(floatArrayOf(1f, -2f, 0.5f, 7f))
        assertArrayEquals(once, EmbeddingMath.l2Normalize(once), 1e-6f)
    }

    @Test fun l2_normalize_leaves_zero_vector_untouched() =
        assertArrayEquals(floatArrayOf(0f, 0f), EmbeddingMath.l2Normalize(floatArrayOf(0f, 0f)), 0f)

    @Test fun l2_normalize_does_not_mutate_input() {
        val src = floatArrayOf(3f, 4f)
        EmbeddingMath.l2Normalize(src)
        assertArrayEquals(floatArrayOf(3f, 4f), src, 0f)
    }

    // ---- request codes ----

    @Test fun activity_request_codes_are_unique() {
        val codes = listOf(
            REQ_PICK_MODEL, REQ_PICK_DRAW_MODEL, REQ_PICK_LORA, REQ_PICK_CHAT_LORA,
            REQ_TAGGER_ONNX, REQ_TAGGER_CSV, REQ_TAKE_PHOTO, REQ_PICK_MMPROJ,
            REQ_PERM_STORAGE, REQ_NOTIF,
            AttachmentHandler.REQ_PICK_CHAT_IMAGE, AttachmentHandler.REQ_PICK_FILE,
        )
        assertEquals("request codes duplicados: $codes", codes.size, codes.toSet().size)
    }

    // ---- ModelLoadSpecs.llamaParams ----

    private fun args(
        embeddings: Boolean = false,
        pooling: String = "mean",
        lora: String? = null,
        scale: Float = 1f,
    ) = ModelLoadSpecs.llamaParams(
        path = "/x/model.gguf", ctxSize = 2048, maxOut = 256, threads = 4,
        mmprojPath = null, embeddings = embeddings, poolingType = pooling,
        loraPath = lora, loraScale = scale,
    ).toArray().joinToString(" ")

    @Test fun pooling_cls_and_last_reach_llama_args() {
        assertTrue(args(embeddings = true, pooling = "cls").contains("cls"))
        assertTrue(args(embeddings = true, pooling = "LAST").contains("last"))
        assertTrue(args(embeddings = true, pooling = "bogus").contains("mean"))
    }

    @Test fun pooling_is_ignored_without_embeddings() =
        assertFalse(args(embeddings = false, pooling = "cls").contains("cls"))

    @Test fun lora_is_applied_with_its_scale() {
        val f = File.createTempFile("chat-lora", ".gguf")
        try {
            val a = args(lora = f.absolutePath, scale = 0.5f)
            assertTrue(a, a.contains(f.absolutePath))
            assertTrue(a, a.contains("0.5"))
        } finally {
            f.delete()
        }
    }

    @Test fun missing_lora_file_is_skipped_instead_of_failing_the_load() =
        assertFalse(args(lora = "/no/such/lora.gguf").contains("lora.gguf"))
}
