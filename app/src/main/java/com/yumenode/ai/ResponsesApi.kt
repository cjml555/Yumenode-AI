// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * API de *Responses* de OpenAI (`/v1/responses`): la que usan los SDK nuevos.
 *
 * Diferencias que obligan a traducir: el prompt va en `input` (texto o lista de mensajes), el sistema
 * en `instructions`, la salida es una lista de `output` con bloques `output_text`, y el stream son
 * eventos con nombre (`response.output_text.delta`, etc.) en vez de chunks con `choices`.
 */
object ResponsesApi {

    /** `input` + `instructions` → mensajes del motor. */
    fun toMessages(req: JSONObject): List<ChatCore.Msg> {
        val out = ArrayList<ChatCore.Msg>()
        req.optString("instructions").takeIf { it.isNotEmpty() }
            ?.let { out.add(ChatCore.Msg("system", it)) }
        when (val entrada = req.opt("input")) {
            is String -> if (entrada.isNotEmpty()) out.add(ChatCore.Msg("user", entrada))
            is JSONArray -> {
                for (i in 0 until entrada.length()) {
                    val e = entrada.optJSONObject(i) ?: continue
                    val texto = textoDeContenido(e.opt("content"))
                    if (texto.isNotEmpty()) {
                        out.add(ChatCore.Msg(e.optString("role", "user"), texto))
                    }
                }
            }
        }
        return out
    }

    /** `content` de un mensaje de entrada: texto, bloque o lista. */
    fun textoDeContenido(v: Any?): String = when (v) {
        null, JSONObject.NULL -> ""
        is String -> v
        is JSONObject -> v.optString("text")
        is JSONArray -> (0 until v.length()).joinToString("") { i ->
            when (val b = v.opt(i)) {
                is String -> b
                is JSONObject -> b.optString("text")
                else -> ""
            }
        }
        else -> ""
    }

    /** Respuesta completa (`status: completed`). */
    fun response(
        id: String,
        model: String,
        texto: String,
        inputTokens: Int,
        outputTokens: Int,
        creado: Long = System.currentTimeMillis() / 1000,
    ): JSONObject {
        val itemId = "msg_" + id.removePrefix("resp_")
        val contenido = JSONArray().put(JSONObject()
            .put("type", "output_text")
            .put("text", texto)
            .put("annotations", JSONArray()))
        val salida = JSONArray().put(JSONObject()
            .put("type", "message")
            .put("id", itemId)
            .put("status", "completed")
            .put("role", "assistant")
            .put("content", contenido))
        return JSONObject()
            .put("id", id)
            .put("object", "response")
            .put("created_at", creado)
            .put("status", "completed")
            .put("model", model)
            .put("output", salida)
            .put("output_text", texto)
            .put("usage", JSONObject()
                .put("input_tokens", inputTokens)
                .put("output_tokens", outputTokens)
                .put("total_tokens", inputTokens + outputTokens))
    }

    /** Evento SSE con nombre (`event: …` + `data: …`), como los emite OpenAI. */
    fun event(tipo: String, data: JSONObject): String =
        "event: $tipo\ndata: $data\n\n"

    /** Esqueleto de `response.*` mientras se genera (created / in_progress / completed). */
    fun skeleton(id: String, model: String, status: String, creado: Long = System.currentTimeMillis() / 1000) =
        JSONObject()
            .put("type", "response")
            .put("id", id)
            .put("object", "response")
            .put("created_at", creado)
            .put("status", status)
            .put("model", model)

    fun error(mensaje: String, tipo: String = "server_error", code: String? = null): JSONObject =
        JSONObject()
            .put("error", JSONObject()
                .put("message", mensaje)
                .put("type", tipo)
                .apply { if (code != null) put("code", code) })
}
