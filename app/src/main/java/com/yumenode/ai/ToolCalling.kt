// Yumenode AI · (c) 2026 visitor257 · MIT License
package com.yumenode.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * Tool calling (function calling) sobre el servidor API OpenAI-compatible.
 *
 * El modelo local no habla el protocolo de herramientas de ningún proveedor:
 * lo que hace esta pieza es (1) describir las herramientas en el prompt,
 * (2) obligar al modelo a responder con un JSON válido mediante
 * `withJsonSchema` (decodificación restringida de llama.cpp) y (3) traducir
 * ese JSON al formato `tool_calls` de OpenAI.
 *
 * Funciona con cualquier GGUF, sin depender de que la plantilla de chat del
 * modelo soporte herramientas nativas.
 */
object ToolCalling {

    /**
     * Une mensajes consecutivos del mismo rol. Las plantillas de chat (gemma entre ellas, con
     * `loop.index0 % 2`) dan por hecho que los turnos alternan: dos `user` seguidos hacen que
     * llama.cpp no pueda compilar la plantilla y la petición falla con un 500.
     */
    fun fusionarMismoRol(turnos: List<ChatCore.Msg>): List<ChatCore.Msg> {
        val out = ArrayList<ChatCore.Msg>()
        for (m in turnos) {
            if (m.text.isBlank()) continue
            val ultimo = out.lastOrNull()
            if (ultimo != null && ultimo.role == m.role) {
                out[out.size - 1] = ChatCore.Msg(m.role, ultimo.text + "\n" + m.text)
            } else {
                out.add(m)
            }
        }
        return out
    }

    /**
     * Deja pasar la llamada solo si la herramienta está **declarada**. En los caminos sin
     * decodificación restringida (LiteRT, Anthropic, Responses) el modelo puede inventarse el nombre
     * —visto: devolver el `call_id` como nombre— y eso no debe llegar al cliente como tool_call.
     */
    fun declarada(call: Call?, tools: List<Tool>): Call? =
        call?.takeIf { c -> tools.any { it.name == c.name } }

    /** Las que sí están declaradas: una inventada no debe llegar al cliente como `tool_call`. */
    fun declaradas(calls: List<Call>, tools: List<Tool>): List<Call> =
        calls.filter { c -> tools.any { it.name == c.name } }

    /**
     * Todas las llamadas de una respuesta, con rescate: un modelo pequeño puede cortar el JSON a
     * medias (`…,"{"tool":"get_time","arguments":`) y perder el cierre. Se recogen los objetos de
     * llamada **completos** que aparezcan, y se descartan los nombres no declarados.
     */
    fun llamadasDe(texto: String, tools: List<Tool>): List<Call> {
        val parseadas = parseOutput(texto)
        val sueltas = parseadas.calls.ifEmpty { listOfNotNull(salvageCall(texto, tools)?.let { Call(it.name, it.arguments) }) }
        val conRescate = if (sueltas.size <= 1) sueltas + salvageCalls(texto, tools) else sueltas
        return declaradas(conRescate.distinctBy { it.name to it.arguments }, tools)
    }

    /**
     * Rescata llamadas completas de un texto truncado: `{"tool":"x","arguments":{…}}` con los
     * argumentos en un objeto plano. Los anidados profundos no se rescatan (mejor perder una que
     * mandar argumentos a medias).
     */
    fun salvageCalls(text: String, tools: List<Tool>): List<Call> {
        val out = ArrayList<Call>()
        tools.forEach { t ->
            val re = Regex(
                "\"tool\"\\s*:\\s*\"" + Regex.escape(t.name) +
                    "\"\\s*,\\s*\"arguments\"\\s*:\\s*(\\{[^{}]*\\})",
            )
            re.findAll(text).forEach { m ->
                val args = m.groupValues[1]
                if (args.isNotBlank()) out.add(Call(t.name, args))
            }
        }
        return out
    }

    /** Mapea un array de llamadas, salteando entradas sin nombre. */
    private fun callsDeLista(lista: JSONArray): List<Call> =
        (0 until lista.length()).mapNotNull { i ->
            val o = lista.optJSONObject(i) ?: return@mapNotNull null
            val nombre = o.optString("tool").ifEmpty { o.optString("name") }.trim()
            if (nombre.isEmpty()) return@mapNotNull null
            Call(nombre, argumentosDe(o))
        }

    /** `arguments` puede venir como objeto, cadena JSON u otra cosa: siempre queda como JSON. */
    private fun argumentosDe(obj: JSONObject): String = when (val args = obj.opt("arguments")) {
        null, JSONObject.NULL -> "{}"
        is JSONObject -> args.toString()
        is String -> args.ifBlank { "{}" }
        else -> args.toString()
    }

    /**
     * Rescata una llamada que el modelo escribió **como texto** (`{"name": …, "arguments": {…}}`).
     *
     * Los modelos entrenados solo para código (Qwen2.5-Coder y compañía) no han visto herramientas y
     * contestan el JSON en el cuerpo del mensaje. Se acepta solo si el nombre es una herramienta
     * declarada y los argumentos son un objeto: si no encaja, la respuesta se deja intacta.
     */
    /** Objetos `{…}` equilibrados del texto, respetando cadenas y escapes. */
    private fun objetosJson(texto: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < texto.length) {
            if (texto[i] != '{') { i++; continue }
            var nivel = 0
            var enCadena = false
            var escapa = false
            var j = i
            while (j < texto.length) {
                val c = texto[j]
                if (enCadena) {
                    when {
                        escapa -> escapa = false
                        c == '\\' -> escapa = true
                        c == '"' -> enCadena = false
                    }
                } else when (c) {
                    '"' -> enCadena = true
                    '{' -> nivel++
                    '}' -> {
                        nivel--
                        if (nivel == 0) { out.add(texto.substring(i, j + 1)); break }
                    }
                }
                j++
            }
            if (j >= texto.length) break
            i = j + 1
        }
        return out
    }

    fun salvageCall(content: String, tools: List<Tool>): NativeToolCall? {
        if (content.isBlank() || tools.isEmpty()) return null
        val sinCerca = content.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        // El objeto puede venir suelto o dentro de una cerca de código con texto alrededor.
        val candidatos = listOf(sinCerca) + objetosJson(sinCerca)
        for (texto in candidatos) {
            val obj = runCatching { JSONObject(texto) }.getOrNull() ?: continue
            val nombre = obj.optString("name").ifEmpty { obj.optString("tool") }
            val args = obj.optJSONObject("arguments") ?: obj.optJSONObject("parameters") ?: continue
            val declarada = tools.firstOrNull { it.name == nombre } ?: continue
            return NativeToolCall(
                id = "call_rescate_" + (System.nanoTime() and 0xFFFFFF),
                name = declarada.name,
                arguments = args.toString(),
            )
        }
        return null
    }

    /** Una herramienta declarada por el cliente, en formato OpenAI. */
    data class Tool(
        val name: String,
        val description: String,
        /** JSON Schema de los argumentos (objeto). */
        val parameters: JSONObject,
    )

    /** Llamada pedida por el modelo. */
    data class Call(val name: String, val arguments: String)

    /**
     * Resultado de interpretar la salida del modelo.
     *
     * `calls` es la verdad; `call` queda como atajo de la primera llamada para no tocar a quien solo
     * espera una. Un modelo puede pedir varias herramientas en el mismo turno (OpenAI las llama
     * "parallel tool calls").
     */
    data class Result(val calls: List<Call>, val answer: String) {
        constructor(call: Call?, answer: String) : this(listOfNotNull(call), answer)
        val call: Call? get() = calls.firstOrNull()
    }

    /**
     * Adapta el historial al backend local: llama.cpp no tiene rol `tool`, así
     * que el resultado de una herramienta se entrega como texto de usuario con
     * una etiqueta clara.
     */
    fun normalize(messages: List<ChatCore.Msg>): List<ChatCore.Msg> = messages.map { m ->
        if (m.role == "tool") ChatCore.Msg("user", "Resultado de la herramienta:\n" + m.text) else m
    }

    /**
     * Lee `tools` de la petición. Acepta el formato OpenAI
     * (`[{"type":"function","function":{...}}]`) y también la variante
     * abreviada (`[{"name":...,"parameters":...}]`).
     */
    fun parseTools(req: JSONObject): List<Tool> {
        val arr = req.optJSONArray("tools") ?: return emptyList()
        val out = ArrayList<Tool>(arr.length())
        for (i in 0 until arr.length()) {
            val raw = arr.optJSONObject(i) ?: continue
            val fn = raw.optJSONObject("function") ?: raw
            val name = fn.optString("name").trim()
            if (name.isEmpty()) continue
            val params = fn.optJSONObject("parameters")
                ?: JSONObject("{\"type\":\"object\",\"properties\":{}}")
            out.add(Tool(name, fn.optString("description"), params))
        }
        return out
    }

    /**
     * Instrucción de sistema para `response_format`: el modelo debe responder
     * solo un JSON válido que cumpla el schema (mismo enfoque que las tools,
     * porque el binding no aplica gramáticas en `generateChat`).
     */
    fun jsonInstructions(schema: String): String =
        "Responde EXCLUSIVAMENTE con un valor JSON válido que cumpla este JSON Schema. " +
            "No escribas texto antes ni después, no uses vallas de código y NO copies el " +
            "schema en la respuesta: devuelve datos que lo cumplan.\nSchema:\n" + schema

    /**
     * `tool_choice` tal como lo espera el motor: `auto`/`none`/`required`, o el objeto
     * `{"type":"function","function":{"name":…}}` serializado. Null si el cliente no lo manda.
     */
    fun nativeToolChoice(req: JSONObject): String? = when (val tc = req.opt("tool_choice")) {
        is String -> tc.lowercase().takeIf { it in setOf("auto", "none", "required") }
        is JSONObject -> if (tc.optString("type") == "function") tc.toString() else "auto"
        else -> null
    }

    /** `tool_choice: "required"`: el cliente exige que se llame a alguna herramienta. */
    fun toolChoiceRequired(req: JSONObject): Boolean =
        (req.opt("tool_choice") as? String)?.equals("required", ignoreCase = true) == true

    /**
     * Schema de `response_format` (OpenAI).
     *
     * - `{"type":"json_object"}` → cualquier objeto JSON
     * - `{"type":"json_schema","json_schema":{"schema":{...}}}` → ese schema
     * - `text` o ausente → null (sin restricción)
     */
    fun responseFormatSchema(req: JSONObject): String? {
        val rf = req.optJSONObject("response_format") ?: return null
        return when (rf.optString("type").lowercase()) {
            "json_object" -> "{\"type\":\"object\"}"
            "json_schema" -> when (val inner = rf.optJSONObject("json_schema")?.opt("schema")) {
                is JSONObject -> inner.toString()
                is String -> inner.ifBlank { null }
                else -> null
            }
            else -> null
        }
    }

    /** `tool_choice`: "none" desactiva el modo herramientas. */
    fun toolsAllowed(req: JSONObject): Boolean {
        val choice = req.opt("tool_choice")
        return when (choice) {
            null, JSONObject.NULL -> true
            is String -> !choice.equals("none", ignoreCase = true)
            is JSONObject -> true        // {"type":"function","function":{"name":...}} → forzada
            else -> true
        }
    }

    /** Nombre de herramienta forzada por `tool_choice`, si lo hay. */
    fun forcedTool(req: JSONObject): String? {
        val choice = req.optJSONObject("tool_choice") ?: return null
        return choice.optJSONObject("function")?.optString("name")?.takeIf { it.isNotEmpty() }
    }

    /**
     * Bloque de instrucciones que se añade como mensaje de sistema.
     * Mantiene el formato JSON corto para que un modelo pequeño no se pierda.
     */
    fun instructions(tools: List<Tool>, forced: String? = null, answerOnly: Boolean = false): String {
        val sb = StringBuilder()
        sb.append("Tienes acceso a estas herramientas:\n")
        tools.forEach { t ->
            sb.append("- ").append(t.name)
            if (t.description.isNotBlank()) sb.append(": ").append(t.description)
            sb.append("\n  argumentos (JSON Schema): ").append(t.parameters.toString())
            sb.append('\n')
        }
        sb.append("\nResponde SIEMPRE con un único objeto JSON, sin texto alrededor:\n")
        if (forced != null) {
            sb.append("{\"tool\":\"").append(forced).append("\",\"arguments\":{...}}\n")
            sb.append("Usa la herramienta ").append(forced).append(" en esta respuesta.\n")
        } else {
            sb.append("{\"tool\":\"<nombre>\",\"arguments\":{...}} para llamar a una herramienta, o\n")
            if (tools.size > 1) {
                // Varias a la vez (parallel tool calls): una sola vuelta en vez de dos.
                sb.append("{\"tool_calls\":[{\"tool\":\"<nombre>\",\"arguments\":{...}},")
                sb.append("{\"tool\":\"<nombre>\",\"arguments\":{...}}]} si necesitas varias a la vez, o\n")
            }
            sb.append("{\"answer\":\"<tu respuesta>\"} si no necesitas ninguna.\n")
            if (tools.size > 1) {
                sb.append("Si la petición pide cosas que dependen de herramientas distintas, " +
                    "llámalas TODAS en el mismo `tool_calls`, no de una en una.\n")
            }
            if (answerOnly) {
                sb.append("Ya tienes el resultado de una herramienta: responde al usuario con ")
                sb.append("{\"answer\":\"...\"} usando esa información, sin volver a llamarla.\n")
            }
        }
        return sb.toString()
    }

    /**
     * JSON Schema que se pasa a `withJsonSchema` para que el muestreo solo
     * pueda producir un objeto con `tool`/`arguments` o `answer`.
     */
    fun responseSchema(tools: List<Tool>, forced: String? = null): String {
        val props = JSONObject()
        if (forced != null) {
            props.put("tool", JSONObject().put("type", "string").put("enum", JSONArray().put(forced)))
        } else if (tools.isNotEmpty()) {
            props.put(
                "tool",
                JSONObject().put("type", "string").put("enum", JSONArray().apply {
                    tools.forEach { put(it.name) }
                })
            )
        }
        props.put("arguments", JSONObject().put("type", "object"))
        props.put("answer", JSONObject().put("type", "string"))
        // Las mismas piezas dentro de `tool_calls`, para que la gramática permita varias de golpe.
        if (tools.isNotEmpty()) {
            val item = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("tool", JSONObject().put("type", "string").put("enum", JSONArray().apply {
                        tools.forEach { put(it.name) }
                    }))
                    .put("arguments", JSONObject().put("type", "object")))
                .put("required", JSONArray().put("tool").put("arguments"))
            props.put("tool_calls", JSONObject()
                .put("type", "array")
                .put("items", item)
                .put("minItems", 1)
                .put("maxItems", tools.size.coerceAtMost(4)))
        }
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", props)
            .put("additionalProperties", false)
        if (forced != null) schema.put("required", JSONArray().put("tool").put("arguments"))
        return schema.toString()
    }

    /**
     * Interpreta la salida del modelo. Tolera vallas de código, texto antes o
     * después del objeto y JSON inválido (en ese caso devuelve el texto tal cual
     * como respuesta normal, para no romper al cliente).
     */
    fun parseOutput(text: String): Result {
        val limpio = text.trim()
        // Array suelto: el modelo a veces devuelve `[{…},{…}]` sin sobre. Hay que mirarlo ANTES de
        // extractJsonObject, que para un array devolvería solo el primer objeto.
        runCatching { JSONArray(limpio) }.getOrNull()?.let { arr ->
            val calls = callsDeLista(arr)
            if (calls.isNotEmpty()) return Result(calls, "")
        }
        val json = extractJsonObject(text) ?: return Result(null, limpio)
        // Varias llamadas en un turno: `{"tool_calls":[…]}`.
        runCatching { JSONObject(json).optJSONArray("tool_calls") }.getOrNull()?.let { lista ->
            val calls = callsDeLista(lista)
            if (calls.isNotEmpty()) {
                val respuesta = runCatching { JSONObject(json).optString("answer") }.getOrDefault("")
                return Result(calls, respuesta.trim())
            }
        }
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return Result(null, text.trim())
        val name = obj.optString("tool").trim()
        if (name.isNotEmpty()) {
            return Result(listOf(Call(name, argumentosDe(obj))), obj.optString("answer").trim())
        }
        val answer = obj.optString("answer")
        return Result(null, answer.ifBlank { text.trim() })
    }

    /**
     * `response_format`: deja solo el JSON, aunque el modelo lo envuelva en
     * vallas de código o añada texto alrededor (los modelos pequeños lo hacen).
     * Si no hay JSON válido, devuelve el texto tal cual.
     */
    fun normalizeJsonOutput(text: String): String {
        val raw = text.trim()
        // 1) valla de código: ```json ... ``` (el modelo suele envolver la respuesta)
        val fenced = Regex("```(?:json)?\\s*([\\s\\S]*?)```").find(raw)?.groupValues?.get(1)?.trim()
        if (fenced != null && isJsonValue(fenced)) return fenced
        // 2) el propio texto ya es JSON
        if (isJsonValue(raw)) return raw
        // 3) JSON embebido entre texto (objeto o array)
        embeddedJson(raw)?.let { return it }
        return raw
    }

    /** true si el texto es un objeto o array JSON válido. */
    fun isJsonValue(text: String): Boolean =
        runCatching { JSONObject(text) }.isSuccess || runCatching { JSONArray(text) }.isSuccess

    /** Tipo de primer nivel del schema (`object`, `array`, …), si lo declara. */
    fun schemaTopType(schema: String): String? =
        runCatching {
            JSONObject(schema).optString("type").takeIf { it.isNotBlank() }
        }.getOrNull()

    /** true si [text] es un JSON del tipo de primer nivel [type]. */
    fun matchesTopType(text: String, type: String): Boolean = when (type) {
        "array" -> runCatching { JSONArray(text) }.isSuccess
        "object" -> runCatching { JSONObject(text) }.isSuccess
        else -> true
    }

    /** Primer objeto/array JSON balanceado del texto, respetando cadenas y escapes. */
    fun embeddedJson(text: String): String? {
        val start = text.indexOfFirst { it == '{' || it == '[' }
        if (start < 0) return null
        val open = text[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until text.length) {
            val c = text[i]
            when {
                esc -> esc = false
                c == '\\' && inStr -> esc = true
                c == '"' -> inStr = !inStr
                inStr -> {}
                c == open -> depth++
                c == close -> {
                    depth--
                    if (depth == 0) {
                        val candidate = text.substring(start, i + 1)
                        return if (isJsonValue(candidate)) candidate else null
                    }
                }
            }
        }
        return null
    }

    /** Primer objeto JSON balanceado del texto (respeta cadenas y escapes). */
    fun extractJsonObject(text: String): String? {
        var depth = 0
        var start = -1
        var inStr = false
        var escaped = false
        text.forEachIndexed { i, c ->
            if (inStr) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inStr = false
                }
                return@forEachIndexed
            }
            when (c) {
                '"' -> inStr = true
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && start >= 0) return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }
}
