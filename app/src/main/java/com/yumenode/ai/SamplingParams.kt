// Yumenode AI · (c) 2026 visitor257 · MIT License
package com.yumenode.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * Traduce los parámetros de muestreo de una petición OpenAI a [ChatCore.GenOptions].
 *
 * Todo es opcional: lo que el cliente no manda queda en null y la app usa sus
 * valores por defecto. Los valores fuera de rango se recortan en vez de fallar,
 * que es lo que hacen los servidores de inferencia reales.
 */
object SamplingParams {

    /**
     * Nº de alternativas por token. Cubre las dos formas del estándar: `logprobs: true` +
     * `top_logprobs: N` (chat) y `logprobs: N` (completions). Siempre ≥ 1 cuando se piden
     * logprobs: `n_probs = 0` no devuelve ni el logprob del token elegido.
     */
    private fun nProbs(req: JSONObject): Int? = when (val lp = req.opt("logprobs")) {
        is Boolean -> if (lp) (req.optIntOrNull("top_logprobs") ?: 0).coerceIn(0, 20).coerceAtLeast(1) else null
        is Number -> lp.toInt().coerceIn(0, 20).takeIf { it > 0 }
        else -> null
    }

    fun from(req: JSONObject?): ChatCore.GenOptions {
        if (req == null) return ChatCore.GenOptions()
        return ChatCore.GenOptions(
            topP = req.optDoubleOrNull("top_p")?.let { it.coerceIn(0.0, 1.0).toFloat() },
            topK = req.optIntOrNull("top_k")?.coerceAtLeast(0),
            minP = req.optDoubleOrNull("min_p")?.let { it.coerceIn(0.0, 1.0).toFloat() },
            seed = req.optIntOrNull("seed"),
            // OpenAI no tiene campo de razonamiento: `reasoning_effort:"none"` lo apaga y el extra
            // `thinking` lo enciende/apaga explícitamente (solo LiteRT lo usa).
            thinking = when {
                req.has("thinking") -> req.optBoolean("thinking")
                req.optString("reasoning_effort").equals("none", true) -> false
                req.optString("reasoning_effort").isNotEmpty() -> true
                else -> null
            },
            stop = stopSequences(req.opt("stop")),
            frequencyPenalty = req.optDoubleOrNull("frequency_penalty")
                ?.let { it.coerceIn(-2.0, 2.0).toFloat() },
            presencePenalty = req.optDoubleOrNull("presence_penalty")
                ?.let { it.coerceIn(-2.0, 2.0).toFloat() },
            // extra: no está en el estándar pero llama.cpp lo usa mucho
            repeatPenalty = req.optDoubleOrNull("repeat_penalty")
                ?.let { it.coerceIn(0.0, 4.0).toFloat() },
            cachePrompt = if (req.has("cache_prompt")) req.optBoolean("cache_prompt") else null,
            nProbs = nProbs(req),
            typicalP = req.optDoubleOrNull("typical_p")?.let { it.coerceIn(0.0, 1.0).toFloat() },
            xtcProbability = req.optDoubleOrNull("xtc_probability")?.let { it.coerceIn(0.0, 1.0).toFloat() },
            xtcThreshold = req.optDoubleOrNull("xtc_threshold")?.let { it.coerceIn(0.0, 1.0).toFloat() },
            dryMultiplier = req.optDoubleOrNull("dry_multiplier")?.let { it.coerceIn(0.0, 10.0).toFloat() },
            logitBias = logitBias(req.opt("logit_bias")),
            topNSigma = req.optDoubleOrNull("top_n_sigma")?.toFloat(),
        )
    }

    /**
     * `logit_bias` (estándar OpenAI): objeto {token_id: sesgo}, con sesgo en [-100, 100]. Se valida
     * aquí y se manda al motor como JSON; una clave que no sea un id numérico se descarta.
     */
    fun logitBias(value: Any?): String? {
        val o = value as? JSONObject ?: return null
        val clean = JSONObject()
        for (k in o.keys()) {
            val id = k.toIntOrNull() ?: continue
            if (id < 0) continue
            val v = o.optDouble(k, Double.NaN)
            if (v.isNaN() || !v.isFinite()) continue
            clean.put(k, v.coerceIn(-100.0, 100.0))
        }
        return if (clean.length() == 0) null else clean.toString()
    }

    /** `stop` acepta un string o un array de strings (contrato OpenAI). */
    fun stopSequences(value: Any?): List<String> = when (value) {
        null, JSONObject.NULL -> emptyList()
        is String -> listOfNotNull(value.takeIf { it.isNotEmpty() })
        is JSONArray -> (0 until value.length()).mapNotNull { i ->
            value.optString(i).takeIf { it.isNotEmpty() }
        }.distinct()
        else -> emptyList()
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key).takeIf { !it.isNaN() }

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
}
