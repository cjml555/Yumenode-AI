package com.yumenode.ai

import org.json.JSONObject

/**
 * Conteo de tokens con el tokenizador del modelo (llama.cpp), no con heurísticas.
 *
 * El binding expone `LlamaModel.handleTokenize(text, addSpecial, withPieces)`, que responde
 * `{"tokens":[{"id":N,"piece":"…"}, …]}` (y sin piezas, sólo los ids). Este objeto es la parte
 * pura —parsear la respuesta y decidir el respaldo— para poder fijarla con tests de JVM.
 *
 * Por qué importa: hasta ahora `usage` en la API era `caracteres / 4`, y con eso se reportaban
 * cifras falsas a los clientes y se decidían recortes de contexto.
 */
object TokenCounts {

    /**
     * Número de tokens del JSON que devuelve `handleTokenize`, o null si la respuesta no tiene
     * la forma esperada (versión distinta del binding, error, texto vacío).
     */
    fun fromTokenizeJson(json: String?): Int? {
        if (json.isNullOrBlank()) return null
        val tokens = runCatching { JSONObject(json).optJSONArray("tokens") }.getOrNull() ?: return null
        return tokens.length()
    }

    /**
     * Respaldo cuando no hay tokenizador (modelo LiteRT o error): la heurística que ya usaba la
     * app. Se mantiene separada para no confundirla con el conteo real en los informes.
     */
    fun heuristic(chars: Int): Int = TokenEstimator.fromChars(chars)

    /** Promedio de tokens por carácter de un texto ya contado (para informar, no para decidir). */
    fun charsPerToken(chars: Int, tokens: Int): Double =
        if (tokens <= 0) 0.0 else chars.toDouble() / tokens
}
