package com.yumenode.ai

import net.ladenthin.llama.value.TokenLogprob
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Formato OpenAI de `logprobs` en chat y en el endpoint legacy de completions. */
class LogprobsFormatTest {

    private fun tok(token: String, lp: Float, tops: List<Pair<String, Float>> = emptyList()) =
        TokenLogprob(token, 1, lp, tops.map { TokenLogprob(it.first, 2, it.second, emptyList()) })

    private val stream = listOf(
        tok("Hola", -0.5f, listOf("Hola" to -0.5f, "Holi" to -2.0f)),
        tok(" mundo", -1.25f, listOf(" mundo" to -1.25f)),
    )

    @Test fun chat_logprobs_have_the_openai_shape() {
        val o = OpenAiApi.chatLogprobs(stream, includeTop = true)
        val content = o.getJSONArray("content")
        assertEquals(2, content.length())
        val first = content.getJSONObject(0)
        assertEquals("Hola", first.getString("token"))
        assertEquals(-0.5, first.getDouble("logprob"), 1e-6)
        assertEquals(2, first.getJSONArray("top_logprobs").length())
        assertEquals("Holi", first.getJSONArray("top_logprobs").getJSONObject(1).getString("token"))
        assertTrue(o.has("refusal"))
    }

    @Test fun without_top_logprobs_the_array_is_empty() {
        val first = OpenAiApi.chatLogprobs(stream, includeTop = false).getJSONArray("content").getJSONObject(0)
        assertEquals(0, first.getJSONArray("top_logprobs").length())
    }

    @Test fun bytes_are_the_utf8_bytes_of_the_token() {
        val first = OpenAiApi.chatLogprobs(stream, includeTop = false).getJSONArray("content").getJSONObject(0)
        val bytes = first.getJSONArray("bytes")
        assertEquals(listOf(72, 111, 108, 97), (0 until bytes.length()).map { bytes.getInt(it) })
    }

    @Test fun completions_logprobs_are_parallel_columns() {
        val o = OpenAiApi.textLogprobs(stream, includeTop = true)
        assertEquals(listOf("Hola", " mundo"), (0 until o.getJSONArray("tokens").length()).map { o.getJSONArray("tokens").getString(it) })
        assertEquals(-1.25, o.getJSONArray("token_logprobs").getDouble(1), 1e-6)
        // offset acumulado por caracteres
        assertEquals(listOf(0, 4), (0 until o.getJSONArray("text_offset").length()).map { o.getJSONArray("text_offset").getInt(it) })
        assertEquals(2, o.getJSONArray("top_logprobs").length())
    }

    @Test fun n_probs_travels_in_the_request() {
        // Fija el nombre de campo que el motor lee para devolver probs por token.
        val json = net.ladenthin.llama.parameters.InferenceParameters.empty().withNProbs(3).toJson()
        assertTrue(json, json.contains("n_probs"))
    }

    @Test fun empty_answer_is_an_empty_document_not_null() {
        val o = OpenAiApi.chatLogprobs(emptyList(), includeTop = true)
        assertEquals(0, o.getJSONArray("content").length())
        assertEquals(0, JSONObject(o.toString()).getJSONArray("content").length())
    }
}
