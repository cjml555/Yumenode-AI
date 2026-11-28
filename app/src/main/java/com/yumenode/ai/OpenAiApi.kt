// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * Formato de la API local compatible con OpenAI.
 *
 * Extraido de `ApiServer` para que el **contrato** con los clientes (agentes,
 * OpenWebUI, Continue...) quede en un sitio comprobable: el formato de las
 * respuestas, el de los chunks SSE, el contenido multimodal y los codigos de
 * error son la superficie publica de la app.
 *
 * No toca sockets: solo construye y lee JSON.
 */
object OpenAiApi {

    // ==================== Peticiones ====================

    /**
     * Un mensaje de la peticion.
     *
     * @param role "system" / "user" / "assistant"
     * @param text contenido ya aplanado (el multimodal se resuelve antes)
     */
    data class Message(val role: String, val text: String)

    /**
     * Lee los mensajes de una peticion `/v1/chat/completions`.
     *
     * El campo `content` puede ser un string o un array de partes
     * (`{type:"text",text:...}`, `{type:"image_url",...}`); las partes de
     * imagen se Reduce a la marca `[image]`, que es lo que ve el modelo.
     */
    fun parseMessages(messages: JSONArray?): List<Message> {
        val out = ArrayList<Message>()
        messages?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(Message(o.optString("role", "user"), contentToText(o.opt("content"))))
            }
        }
        return out
    }

    /**
     * Aplana el contenido de un mensaje a texto.
     *
     * - string → el string tal cual
     * - array de partes → se concatenan las de texto; las imagenes se
     *   sustituyen por `[image]`
     * - null → string vacio
     */
    fun contentToText(content: Any?): String = when (content) {
        null -> ""
        is String -> content
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val part = content.optJSONObject(i) ?: continue
                val type = part.optString("type", "text")
                if (type == "text" || type == "input_text") sb.append(part.optString("text"))
                else if (type == "image_url") sb.append("[image]")
            }
            sb.toString()
        }
        else -> content.toString()
    }

    /**
     * Parametros de sampling de la peticion.
     *
     * @param temperature temperatura (null si no se envió)
     * @param maxTokens   maximo de tokens (null si no se envió)
     */
    data class Sampling(val temperature: Float?, val maxTokens: Int?)

    /** Lee temperature / max_tokens / max_completion_tokens de la peticion. */
    fun parseSampling(req: JSONObject): Sampling {
        val temperature = if (req.has("temperature")) req.optDouble("temperature").toFloat() else null
        val maxTokens = if (req.has("max_tokens")) req.optInt("max_tokens")
        else if (req.has("max_completion_tokens")) req.optInt("max_completion_tokens")
        else null
        return Sampling(temperature, maxTokens)
    }

    /**
     * true si la peticion lleva al menos un mensaje de usuario con contenido.
     *
     * Un `system` no cuenta: una peticion solo de sistema no se puede servir.
     */
    fun hasUserMessage(messages: List<Message>): Boolean =
        messages.any { it.role != "system" && it.text.isNotEmpty() }

    // ==================== Respuestas ====================

    /**
     * Cuerpo de una respuesta no-streaming (`chat.completion`).
     *
     * @param id      id de la completacion
     * @param model   nombre del modelo
     * @param created timestamp unix en segundos
     * @param answer  texto generado
     * @param usage   conteo de tokens (prompt / completion / total)
     */
    fun chatCompletion(
        id: String,
        model: String,
        created: Long,
        answer: String,
        usage: JSONObject,
        /** "stop" o "length" (se agoto max_tokens). */
        finishReason: String = "stop",
        logprobs: JSONObject? = null,
    ): JSONObject = JSONObject()
        .put("id", id).put("object", "chat.completion").put("created", created).put("model", model)
        .put("choices", JSONArray().put(JSONObject()
            .put("index", 0)
            .put("message", JSONObject().put("role", "assistant").put("content", answer))
            .put("finish_reason", finishReason)
            .put("logprobs", logprobs ?: JSONObject.NULL)))
        .put("usage", usage)

    /**
     * Cuerpo de un chunk de streaming (`chat.completion.chunk`).
     *
     * @param content contenido del delta
     * @param role    rol del delta (solo en el primer chunk)
     */
    fun chatChunk(
        id: String,
        model: String,
        created: Long,
        content: String,
        role: String? = null,
        /** `logprobs` del chunk: en streaming van por token, no al final. */
        logprobs: JSONObject? = null,
    ): JSONObject {
        val delta = JSONObject()
        if (role != null) delta.put("role", role)
        delta.put("content", content)
        return JSONObject()
            .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject()
                .put("index", 0).put("delta", delta)
                .put("logprobs", logprobs ?: JSONObject.NULL)
                .put("finish_reason", JSONObject.NULL)))
    }

    /**
     * Ultimo chunk del streaming: delta vacio y `finish_reason` ("stop" por
     * defecto, "tool_calls" cuando el modelo pidio herramientas).
     */
    fun chatChunkFinish(id: String, model: String, created: Long, reason: String = "stop"): JSONObject = JSONObject()
        .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
        .put("choices", JSONArray().put(JSONObject()
            .put("index", 0).put("delta", JSONObject()).put("finish_reason", reason)))

    /**
     * Chunk final con el consumo, como pide `stream_options: {include_usage: true}`.
     * OpenAI manda `choices: []` en ese chunk.
     */
    fun chatChunkUsage(id: String, model: String, created: Long, promptTokens: Int, totalTokens: Int): JSONObject =
        JSONObject()
            .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
            .put("choices", JSONArray())
            .put("usage", JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", totalTokens - promptTokens)
                .put("total_tokens", totalTokens))

    // ==================== Tool calling ====================

    /** Entrada `tool_calls[]` de OpenAI con argumentos ya serializados. */
    fun toolCall(id: String, name: String, arguments: String): JSONObject = JSONObject()
        .put("id", id)
        .put("type", "function")
        .put("function", JSONObject().put("name", name).put("arguments", arguments))

    /**
     * Respuesta no-streaming que pide herramientas: `content` va a null y la
     * eleccion lleva `tool_calls` con `finish_reason` "tool_calls".
     */
    fun chatCompletionToolCalls(
        id: String,
        model: String,
        created: Long,
        calls: JSONArray,
        usage: JSONObject,
    ): JSONObject = JSONObject()
        .put("id", id).put("object", "chat.completion").put("created", created).put("model", model)
        .put("choices", JSONArray().put(JSONObject()
            .put("index", 0)
            .put("message", JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put("tool_calls", calls))
            .put("finish_reason", "tool_calls")))
        .put("usage", usage)

    /** Chunk de streaming con las llamadas completas (una sola emision). */
    fun chatChunkToolCalls(id: String, model: String, created: Long, calls: JSONArray): JSONObject {
        val indexed = JSONArray()
        for (i in 0 until calls.length()) {
            val c = calls.getJSONObject(i)
            val fn = c.getJSONObject("function")
            indexed.put(JSONObject()
                .put("index", i)
                .put("id", c.getString("id"))
                .put("type", "function")
                .put("function", JSONObject()
                    .put("name", fn.getString("name"))
                    .put("arguments", fn.getString("arguments"))))
        }
        return JSONObject()
            .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject()
                .put("index", 0)
                .put("delta", JSONObject().put("tool_calls", indexed))
                .put("finish_reason", JSONObject.NULL)))
    }

    /**
     * Envoltorio de un chunk en el formato de Server-Sent Events.
     *
     * El formato es `data: <json>\n\n`; el cierre del stream es
     * `data: [DONE]\n\n`.
     */
    fun sseEvent(json: JSONObject): String = "data: $json\n\n"

    /** Evento SSE de fin de stream. */
    const val SSE_DONE = "data: [DONE]\n\n"

    // ==================== Errores ====================

    /**
     * Cuerpo de error con el formato de OpenAI:
     * `{"error": {"message": ..., "type": ...}}`.
     */
    fun error(message: String, type: String): JSONObject = JSONObject()
        .put("error", JSONObject().put("message", message).put("type", type))

    /** Tipos de error que usa la API. */
    object ErrorType {
        const val INVALID_REQUEST = "invalid_request_error"
        const val RATE_LIMIT = "rate_limit_error"
        const val SERVER = "server_error"
        const val SERVICE_UNAVAILABLE = "service_unavailable"
    }

    // ==================== Modelos ====================

    /**
     * Lista de modelos en formato OpenAI (`/v1/models`).
     *
     * @param id    id del modelo
     * @param ownedBy propietario declarado
     * @param created timestamp unix en segundos
     */
    fun modelList(id: String, ownedBy: String, created: Long): JSONObject = JSONObject()
        .put("object", "list")
        .put("data", JSONArray().put(JSONObject()
            .put("id", id).put("object", "model").put("created", created).put("owned_by", ownedBy)))

    // ==================== Completions (legacy) y embeddings ====================

    /** Un modelo suelto (`GET /v1/models/{id}`). */
    fun model(id: String, ownedBy: String, created: Long): JSONObject = JSONObject()
        .put("id", id).put("object", "model").put("created", created).put("owned_by", ownedBy)

    /**
     * Respuesta de `POST /v1/completions` (text_completion, no chat).
     *
     * @param text    texto generado
     * @param usage   conteo de tokens
     */
    fun textCompletion(
        id: String,
        model: String,
        created: Long,
        text: String,
        usage: JSONObject,
        logprobs: JSONObject? = null,
    ): JSONObject = JSONObject()
        .put("id", id).put("object", "text_completion").put("created", created).put("model", model)
        .put("choices", JSONArray().put(JSONObject()
            .put("text", text)
            .put("index", 0)
            .put("logprobs", logprobs ?: JSONObject.NULL)
            .put("finish_reason", "stop")))
        .put("usage", usage)

    // ==================== logprobs ====================

    /** Bytes UTF-8 del token como array de enteros (para construir chunks de streaming). */
    fun tokenBytesPublic(token: String): Any = tokenBytes(token)

    /** Bytes UTF-8 del token como array de enteros (lo que pide el estándar), o null si no hay. */
    private fun tokenBytes(token: String): Any = if (token.isEmpty()) JSONObject.NULL else
        JSONArray().apply { for (b in token.toByteArray(Charsets.UTF_8)) put(b.toInt() and 0xFF) }

    /** Entrada de `logprobs.content[]` del chat: token, logprob, bytes y alternativas. */
    fun logprobEntry(t: net.ladenthin.llama.value.TokenLogprob, includeTop: Boolean): JSONObject {
        val top = JSONArray()
        if (includeTop) t.topLogprobs.forEach { a ->
            top.put(JSONObject().put("token", a.token).put("logprob", a.logprob.toDouble()).put("bytes", tokenBytes(a.token)))
        }
        return JSONObject()
            .put("token", t.token)
            .put("logprob", t.logprob.toDouble())
            .put("bytes", tokenBytes(t.token))
            .put("top_logprobs", top)
    }

    /** Objeto `logprobs` de una respuesta de chat. */
    fun chatLogprobs(tokens: List<net.ladenthin.llama.value.TokenLogprob>, includeTop: Boolean): JSONObject =
        JSONObject()
            .put("content", JSONArray().apply { tokens.forEach { put(logprobEntry(it, includeTop)) } })
            .put("refusal", JSONObject.NULL)

    /**
     * Respuesta de chat con **varias opciones** (`n > 1`): una choice por respuesta, con su índice.
     * El estándar permite n>1; aquí cada opción es una generación completa.
     */
    fun chatCompletionMany(
        id: String, model: String, created: Long,
        answers: List<String>,
        usage: JSONObject,
        finishReason: String = "stop",
    ): JSONObject {
        val choices = JSONArray()
        answers.forEachIndexed { i, a ->
            choices.put(JSONObject()
                .put("index", i)
                .put("message", JSONObject().put("role", "assistant").put("content", a))
                .put("finish_reason", finishReason)
                .put("logprobs", JSONObject.NULL))
        }
        return JSONObject()
            .put("id", id).put("object", "chat.completion").put("created", created).put("model", model)
            .put("choices", choices).put("usage", usage)
    }

    /** Objeto `logprobs` del endpoint legacy `/v1/completions` (columnas paralelas). */
    fun textLogprobs(tokens: List<net.ladenthin.llama.value.TokenLogprob>, includeTop: Boolean): JSONObject {
        val toks = JSONArray(); val lps = JSONArray(); val top = JSONArray(); val offs = JSONArray()
        var offset = 0
        tokens.forEach { t ->
            toks.put(t.token); lps.put(t.logprob.toDouble()); offs.put(offset); offset += t.token.length
            if (includeTop) top.put(JSONArray().apply {
                t.topLogprobs.forEach { a -> put(JSONObject().put("token", a.token).put("logprob", a.logprob.toDouble())) }
            }) else top.put(JSONObject.NULL)
        }
        return JSONObject().put("tokens", toks).put("token_logprobs", lps)
            .put("top_logprobs", top).put("text_offset", offs)
    }

    /** Chunk SSE de `text_completion`. */
    fun textCompletionChunk(id: String, model: String, created: Long, text: String): JSONObject = JSONObject()
        .put("id", id).put("object", "text_completion").put("created", created).put("model", model)
        .put("choices", JSONArray().put(JSONObject()
            .put("text", text).put("index", 0).put("logprobs", JSONObject.NULL)
            .put("finish_reason", JSONObject.NULL)))

    /**
     * Respuesta de `POST /v1/embeddings`.
     *
     * @param vectors vectores ya calculados, en el mismo orden que la entrada
     */
    fun embeddings(
        model: String,
        vectors: List<FloatArray>,
        usage: JSONObject,
    ): JSONObject {
        val data = JSONArray()
        vectors.forEachIndexed { i, v ->
            val arr = JSONArray()
            v.forEach { arr.put(it.toDouble()) }
            data.put(JSONObject()
                .put("object", "embedding")
                .put("index", i)
                .put("embedding", arr))
        }
        return JSONObject()
            .put("object", "list")
            .put("model", model)
            .put("data", data)
            .put("usage", usage)
    }
}
