// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * Traducción entre la API de mensajes de Anthropic (`/v1/messages`) y nuestro motor.
 *
 * Anthropic no se parece a OpenAI en nada que importe: el `system` va aparte, el contenido es una
 * lista de bloques (`text`, `tool_use`, `tool_result`), las herramientas se declaran con
 * `input_schema` y el final se cuenta con `stop_reason`. Todo eso se traduce aquí, en funciones
 * puras, para poder probarlo sin dispositivo.
 */
object AnthropicApi {

    /** Un mensaje ya normalizado a texto, más los resultados de herramientas que traiga. */
    data class Turno(val rol: String, val texto: String)

    /**
     * Convierte el cuerpo de Anthropic en turnos de texto para el motor.
     *
     * - `system` puede ser texto o lista de bloques: se une.
     * - `content` de cada mensaje puede ser texto o lista de bloques; los `tool_result` se convierten
     *   en texto con su `tool_use_id` para que el modelo sepa a qué llamada responden.
     */
    fun toTurns(req: JSONObject): List<ChatCore.Msg> {
        val out = ArrayList<ChatCore.Msg>()
        val sistema = textoDeBloques(req.opt("system"))
        if (sistema.isNotEmpty()) out.add(ChatCore.Msg("system", sistema))
        val arr = req.optJSONArray("messages") ?: return out
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val rol = m.optString("role", "user")
            val contenido = m.opt("content")
            val texto = when (contenido) {
                is String -> contenido
                is JSONArray -> (0 until contenido.length()).mapNotNull { k ->
                    cuando(contenido.optJSONObject(k))
                }.joinToString("\n")
                else -> ""
            }
            if (texto.isNotEmpty()) out.add(ChatCore.Msg(rol, texto))
        }
        return ToolCalling.fusionarMismoRol(out)
    }

    /** Un bloque de contenido de Anthropic → texto plano. */
    private fun cuando(b: JSONObject?): String? {
        if (b == null) return null
        return when (b.optString("type")) {
            "text" -> b.optString("text").ifEmpty { null }
            "tool_result" -> {
                val cuerpo = textoDeBloques(b.opt("content"))
                "[resultado de la herramienta ${b.optString("tool_use_id")}]\n$cuerpo"
            }
            "image" -> "[imagen omitida: este modelo no admite visión por esta vía]"
            // El turno del asistente con la llamada no puede quedarse vacío: rompería la
            // alternancia de roles de la plantilla.
            "tool_use" -> "[llamada a la herramienta ${b.optString("name")} con argumentos " +
                "${b.opt("input")?.toString() ?: "{}"}]"
            else -> null
        }
    }

    /** `system` o `content` en cualquiera de sus formas (texto, bloque o lista de bloques). */
    fun textoDeBloques(v: Any?): String = when (v) {
        null, JSONObject.NULL -> ""
        is String -> v
        is JSONObject -> v.optString("text")
        is JSONArray -> (0 until v.length()).joinToString("\n") { i ->
            when (val e = v.opt(i)) {
                is String -> e
                is JSONObject -> e.optString("text")
                else -> ""
            }
        }.trim()
        else -> ""
    }

    /** Herramientas de Anthropic (`input_schema`) al formato interno (`parameters`). */
    fun parseTools(req: JSONObject): List<ToolCalling.Tool> {
        val arr = req.optJSONArray("tools") ?: return emptyList()
        val out = ArrayList<ToolCalling.Tool>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val nombre = t.optString("name").ifEmpty { continue }
            val esquema = t.optJSONObject("input_schema")
                ?: JSONObject().put("type", "object").put("properties", JSONObject())
            out.add(ToolCalling.Tool(nombre, t.optString("description"), esquema))
        }
        return out
    }

    /** ¿Algún mensaje trae un `tool_result`? Entonces toca responder con esa información. */
    fun traeResultadoDeHerramienta(req: JSONObject): Boolean {
        val arr = req.optJSONArray("messages") ?: return false
        for (i in 0 until arr.length()) {
            val contenido = arr.optJSONObject(i)?.opt("content") as? JSONArray ?: continue
            for (k in 0 until contenido.length()) {
                if (contenido.optJSONObject(k)?.optString("type") == "tool_result") return true
            }
        }
        return false
    }

    /** ¿El cliente pidió una herramienta obligatoria? */
    fun toolChoiceRequired(req: JSONObject): Boolean =
        req.optJSONObject("tool_choice")?.optString("type") in setOf("any", "tool")

    /** Nombre forzado en `tool_choice: {type:"tool", name:"…"}`, o null. */
    fun forcedTool(req: JSONObject): String? =
        req.optJSONObject("tool_choice")
            ?.takeIf { it.optString("type") == "tool" }
            ?.optString("name")
            ?.ifEmpty { null }

    /** Respuesta completa (sin stream). */
    fun message(
        id: String,
        model: String,
        texto: String,
        toolUses: List<Pair<String, Pair<String, String>>>,
        stopReason: String,
        inputTokens: Int,
        outputTokens: Int,
    ): JSONObject {
        val contenido = JSONArray()
        if (texto.isNotEmpty()) {
            contenido.put(JSONObject().put("type", "text").put("text", texto))
        }
        // Cada tool_use: (id, (nombre, argumentos JSON))
        toolUses.forEach { (toolId, par) ->
            contenido.put(
                JSONObject()
                    .put("type", "tool_use")
                    .put("id", toolId)
                    .put("name", par.first)
                    .put("input", runCatching { JSONObject(par.second) }.getOrDefault(JSONObject())),
            )
        }
        return JSONObject()
            .put("id", id)
            .put("type", "message")
            .put("role", "assistant")
            .put("model", model)
            .put("content", contenido)
            .put("stop_reason", stopReason)
            .put("stop_sequence", JSONObject.NULL)
            .put("usage", JSONObject()
                .put("input_tokens", inputTokens)
                .put("output_tokens", outputTokens))
    }

    /** Evento SSE de Anthropic (`event: x` + `data: {...}`). */
    fun event(tipo: String, data: JSONObject): String {
        val sb = StringBuilder()
        sb.append("event: ").append(tipo).append('\n')
        sb.append("data: ").append(data).append('\n')
        sb.append('\n')
        return sb.toString()
    }

    /** Apertura del stream: `message_start` con los tokens de entrada ya contados. */
    fun messageStart(id: String, model: String, inputTokens: Int): JSONObject = JSONObject()
        .put("type", "message_start")
        .put("message", JSONObject()
            .put("id", id)
            .put("type", "message")
            .put("role", "assistant")
            .put("model", model)
            .put("content", JSONArray())
            .put("stop_reason", JSONObject.NULL)
            .put("stop_sequence", JSONObject.NULL)
            .put("usage", JSONObject()
                .put("input_tokens", inputTokens)
                .put("output_tokens", 0)))

    /** `content_block_start` para un bloque de texto. */
    fun blockStart(index: Int): JSONObject = JSONObject()
        .put("type", "content_block_start")
        .put("index", index)
        .put("content_block", JSONObject().put("type", "text").put("text", ""))

    /** `content_block_delta` con un trozo de texto. */
    fun textDelta(index: Int, texto: String): JSONObject = JSONObject()
        .put("type", "content_block_delta")
        .put("index", index)
        .put("delta", JSONObject().put("type", "text_delta").put("text", texto))

    fun blockStop(index: Int): JSONObject = JSONObject()
        .put("type", "content_block_stop")
        .put("index", index)

    /** `message_delta`: cierre con el motivo y los tokens de salida. */
    fun messageDelta(stopReason: String, outputTokens: Int): JSONObject = JSONObject()
        .put("type", "message_delta")
        .put("delta", JSONObject().put("stop_reason", stopReason).put("stop_sequence", JSONObject.NULL))
        .put("usage", JSONObject().put("output_tokens", outputTokens))

    fun messageStop(): JSONObject = JSONObject().put("type", "message_stop")

    fun error(tipo: String, mensaje: String): JSONObject = JSONObject()
        .put("type", "error")
        .put("error", JSONObject().put("type", tipo).put("message", mensaje))
}
