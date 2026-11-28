package com.yumenode.ai

import org.json.JSONObject
import java.util.TreeMap

/**
 * Llamada a herramienta pedida por el modelo en el camino nativo (plantilla del propio modelo).
 *
 * A diferencia del sobre JSON que inventaba la app, aquí el nombre y los argumentos vienen del
 * parser de herramientas de llama.cpp: es el protocolo real del modelo.
 */
data class NativeToolCall(val id: String, val name: String, val arguments: String)

/**
 * Acumula los chunks SSE de `/v1/chat/completions` en una generación con herramientas.
 *
 * El servidor emite `delta.content` para el texto y `delta.tool_calls` **por partes**: el nombre
 * llega en un chunk, el JSON de argumentos en varios trozos posteriores, todos con el mismo
 * `index`. Sin acumular por índice, los argumentos salen partidos y el cliente se queda con un
 * JSON inválido. Es lógica pura a propósito: se fija con tests y no depende del dispositivo.
 */
class ToolStreamAccumulator {

    private class Partial {
        val id = StringBuilder()
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private val byIndex = TreeMap<Int, Partial>()
    val content = StringBuilder()

    /** `finish_reason` del último chunk que lo traiga (null mientras no termine). */
    var finishReason: String? = null
        private set

    /**
     * Procesa un chunk y devuelve el texto nuevo (vacío si el chunk no traía contenido).
     * Un chunk malformado se ignora en vez de romper la generación.
     */
    fun feed(chunkJson: String): String {
        val choice = runCatching {
            JSONObject(chunkJson).optJSONArray("choices")?.optJSONObject(0)
        }.getOrNull() ?: return ""

        choice.optString("finish_reason").takeIf { it.isNotEmpty() && it != "null" }?.let {
            finishReason = it
        }

        val delta = choice.optJSONObject("delta") ?: return ""
        val text = delta.optString("content").let { if (it == "null") "" else it }
        if (text.isNotEmpty()) content.append(text)

        val calls = delta.optJSONArray("tool_calls")
        if (calls != null) {
            for (i in 0 until calls.length()) {
                val c = calls.optJSONObject(i) ?: continue
                val idx = c.optInt("index", i)
                val p = byIndex.getOrPut(idx) { Partial() }
                c.optString("id").takeIf { it.isNotEmpty() && it != "null" }?.let {
                    if (p.id.isEmpty()) p.id.append(it)
                }
                val fn = c.optJSONObject("function") ?: continue
                fn.optString("name").takeIf { it.isNotEmpty() && it != "null" }?.let { p.name.append(it) }
                fn.optString("arguments").takeIf { it.isNotEmpty() && it != "null" }?.let { p.arguments.append(it) }
            }
        }
        return text
    }

    /** Llamadas completas, en el orden en que el modelo las pidió. */
    fun calls(): List<NativeToolCall> = byIndex.entries.map { (_, p) ->
        NativeToolCall(
            id = p.id.toString().ifEmpty { "call_" + System.nanoTime().toString(36) },
            name = p.name.toString(),
            arguments = p.arguments.toString().ifBlank { "{}" },
        )
    }.filter { it.name.isNotBlank() }
}
