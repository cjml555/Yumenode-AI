package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Conteo real de tokens: parseo de la respuesta del tokenizador y respaldo heurístico. */
class TokenCountsTest {

    @Test fun counts_ids_without_pieces() =
        assertEquals(3, TokenCounts.fromTokenizeJson("""{"tokens":[{"id":1},{"id":2},{"id":3}]}"""))

    @Test fun counts_ids_with_pieces() =
        assertEquals(2, TokenCounts.fromTokenizeJson("""{"tokens":[{"id":72,"piece":"H"},{"id":105,"piece":"i"}]}"""))

    @Test fun empty_text_is_zero_not_one() =
        assertEquals(0, TokenCounts.fromTokenizeJson("""{"tokens":[]}"""))

    @Test fun malformed_payload_falls_back_not_crashes() {
        assertNull(TokenCounts.fromTokenizeJson("""{"error":"model not loaded"}"""))
        assertNull(TokenCounts.fromTokenizeJson("not json at all"))
        assertNull(TokenCounts.fromTokenizeJson(""))
        assertNull(TokenCounts.fromTokenizeJson(null))
    }

    @Test fun heuristic_keeps_the_old_rough_number() {
        assertEquals(25, TokenCounts.heuristic(100))
        assertEquals(1, TokenCounts.heuristic(0))
    }

    @Test fun chars_per_token_is_safe() {
        assertEquals(4.0, TokenCounts.charsPerToken(100, 25), 1e-9)
        assertEquals(0.0, TokenCounts.charsPerToken(100, 0), 1e-9)
    }
}
