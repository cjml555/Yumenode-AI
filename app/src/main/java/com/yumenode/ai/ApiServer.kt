// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import android.graphics.Bitmap
import com.yumenode.ai.draw.SdCppEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Minimal HTTP/1.1 server: exposes local models on the phone as an **OpenAI-compatible** interface.
 *
 * Uses only JDK built-ins (ServerSocket + thread pool), no third-party HTTP library:
 * just a few routes + SSE needed; writing it ourselves is more controllable
 * (especially streaming and client disconnect handling).
 *
 * **One instance serves one type of interface only** ([Role]):
 * - [Role.CHAT]: `/v1/chat/completions` + `/v1/models` (chat models)
 * - [Role.DRAW]: `/v1/images/generations` + `/v1/models` (drawing models)
 *
 * The two interface types are **independent**: each has its own port, key, switch, and stats
 * (see [ApiService]). Why not cram them onto one port like initially: their service targets,
 * resource usage, and security exposure differ — one image takes tens of seconds and maxes CPU,
 * should only run in trusted networks; chat is for daily use.
 * Wanting to configure port/key separately is natural; hard-binding them together removes that choice.
 *
 * `/health` and `/v1/models` exist on both instances, each reporting **its own type's** model status.
 *
 * Generation all goes to [ChatCore] / [DrawCore]; this only does protocol conversion.
 * Only one request allowed at a time (local models can't do concurrency); busy returns 429 —
 * the client sees standard rate-limit semantics.
 */
class ApiServer(
    /** Listening port ([ApiService] uses it to judge whether config changed, needs restart) */
    val port: Int,
    /** 256-bit bearer key required for every route except GET /health and OPTIONS. */
    val apiKey: String?,
    /** Which type of interface this instance serves */
    private val role: Role,
    /** Carpeta de modelos (`files/models`): `/api/tags` de Ollama lista lo que hay en disco. */
    private val modelsDir: java.io.File? = null,
    /** Contexto de aplicación: lo necesita `/api/pull` para descargar del catálogo. */
    private val appContext: android.content.Context? = null,
    /** ¿Se atiende esta ruta? Apagar una familia de protocolo devuelve 404 en sus rutas. */
    private val permitido: (method: String, path: String) -> Boolean = { _, _ -> true },
    private val log: (String) -> Unit,
) {

    enum class Role { CHAT, DRAW }

    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool = newApiConnectionExecutor { task ->
        Thread(task, "ponko-api-worker").apply { isDaemon = true }
    }

    @Volatile var running = false
        private set

    /** Number of processed requests (for UI display) */
    @Volatile var served = 0
        private set

    /** Summary of most recent request (for UI display) */
    @Volatile var lastRequest: String? = null
        private set

    fun start(): Boolean {
        if (running) return true
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
            running = true
            acceptThread = Thread({
                while (running) {
                    val s = try { ss.accept() } catch (_: Throwable) { break }
                    try {
                        pool.execute { runCatching { handle(s) } }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        runCatching { s.close() }
                    }
                }
            }, "ponko-api-accept").apply { isDaemon = true; start() }
            log("Started, listening 0.0.0.0:$port")
            true
        } catch (e: Throwable) {
            log("Start failed: ${e.message ?: e.javaClass.simpleName} (port occupied?)")
            running = false
            false
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        log("Stopped")
    }

    // ==================== Connection handling ====================

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 20000
            val ins = BufferedInputStream(s.getInputStream())
            val head = readLine(ins) ?: return
            val parts = head.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            // Preflight is intentionally unauthenticated and is answered without reading headers/body.
            if (method == "OPTIONS") {
                respond(s, 204, null, ByteArray(0))
                return
            }
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(ins) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            // Reject anonymous or invalid requests before allocating or reading a request body.
            if (!ApiSecurity.isAuthorized(method, path, headers["authorization"], apiKey)) {
                respondJson(s, 401, OpenAiApi.error("Valid Bearer API key required", OpenAiApi.ErrorType.INVALID_REQUEST))
                return
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (len in 1..(32 shl 20)) readBytes(ins, len) else ByteArray(0)
            route(s, method, path, headers, body)
        }
    }

    private fun route(s: Socket, method: String, path: String, headers: Map<String, String>, body: ByteArray) {
        if (method == "OPTIONS") { respond(s, 204, null, ByteArray(0)); return }
        if (!ApiSecurity.isAuthorized(method, path, headers["authorization"], apiKey)) {
            respondJson(s, 401, OpenAiApi.error("Valid Bearer API key required", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }

        // Protocolos apagados en Ajustes: 404 explícito, no un 500 confuso. No ahorra CPU
        // (comparten servidor); sirve para no dejar expuesto lo que no se usa.
        if (!permitido(method, path)) {
            respondJson(
                s, 404,
                OpenAiApi.error(
                    "protocolo deshabilitado en la app: actívalo en Ajustes → Servidor local" +
                        " (deshabilitado: ${ApiProtocols.familia(path)})",
                    OpenAiApi.ErrorType.INVALID_REQUEST,
                ),
            )
            return
        }

        // Cluster forward for non-streaming chat completions and image generations
        if (method == "POST" && (path == "/v1/chat/completions" || path == "/v1/images/generations")) {
            val stream = path == "/v1/chat/completions" && isStreamingRequest(body)
            if (!stream && tryClusterForward(s, method, path, headers, body)) return
        }

        when {
            method == "GET" && path == "/health" -> respondJson(s, 200, healthJson())
            method == "GET" && path == "/" -> respondJson(s, 404, OpenAiApi.error("Not found", OpenAiApi.ErrorType.INVALID_REQUEST))
            // ---- Rerank: ordenar documentos por relevancia a una consulta ----
            method == "POST" && (path == "/v1/rerank" || path == "/rerank") -> {
                if (role != Role.CHAT) { wrongRole(s, path, "chat"); return }
                rerank(s, body)
            }
            // ---- Tokenizador del modelo: cuántos tokens ocupa algo, y la vuelta ----
            method == "POST" && path == "/tokenize" -> {
                if (role != Role.CHAT) { wrongRole(s, "/tokenize", "chat"); return }
                tokenize(s, body)
            }
            method == "POST" && path == "/detokenize" -> {
                if (role != Role.CHAT) { wrongRole(s, "/detokenize", "chat"); return }
                detokenize(s, body)
            }
            // ---- Infill (FIM): completa el hueco entre dos fragmentos ----
            method == "POST" && path == "/infill" -> {
                if (role != Role.CHAT) { wrongRole(s, "/infill", "chat"); return }
                infill(s, body)
            }
            // Métricas del motor (mismas que `llama-server /metrics`): timings, slots, caché.
            method == "GET" && path == "/metrics" -> {
                val m = if (role == Role.CHAT) ChatCore.metricsJson() else null
                if (m == null) respondJson(s, 501, OpenAiApi.error(
                    "Este servidor no tiene métricas nativas de llama.cpp (modelo LiteRT o de dibujo).",
                    OpenAiApi.ErrorType.INVALID_REQUEST))
                else respond(s, 200, "application/json; charset=utf-8", m.toByteArray(Charsets.UTF_8))
            }

            method == "GET" && path == "/v1/models" -> respondJson(s, 200, modelsJson())

            // ---- Ollama (/api/*): para Open WebUI y todo lo que habla su protocolo ----
            method == "GET" && path == "/props" ->
                if (role == Role.CHAT) respondJson(s, 200, propsJson()) else wrongRole(s, "/props", "chat")
            method == "GET" && path == "/api/version" -> respondJson(
                s, 200, JSONObject().put("version", OLLAMA_COMPAT_VERSION))
            method == "GET" && path == "/api/tags" -> respondJson(s, 200, ollamaTags())
            method == "GET" && path == "/api/ps" -> respondJson(s, 200, ollamaPs())
            method == "POST" && path == "/api/show" -> ollamaShow(s, body)
            method == "POST" && path == "/api/chat" ->
                if (role == Role.CHAT) ollamaChat(s, body) else wrongRole(s, "/api/chat", "chat")
            method == "POST" && path == "/api/generate" ->
                if (role == Role.CHAT) ollamaGenerate(s, body) else wrongRole(s, "/api/generate", "chat")
            method == "POST" && (path == "/api/embed" || path == "/api/embeddings") ->
                if (role == Role.CHAT) ollamaEmbed(s, body) else wrongRole(s, path, "chat")
            // `/api/pull` sí: descarga del catálogo de la app por nombre.
            method == "POST" && path == "/api/pull" ->
                if (role == Role.CHAT) ollamaPull(s, body) else wrongRole(s, path, "chat")
            // El resto de la gestión de un registro de modelos aquí no existe.
            method == "POST" && path in setOf("/api/push", "/api/create", "/api/copy", "/api/delete") ->
                ollamaError(
                    s, 501,
                    "esta app no gestiona un registro de Ollama: /api/pull descarga del catálogo; " +
                        "para borrar o copiar, hazlo desde Modelos",
                )
            // Contadores de tokens de entrada: los clientes los piden antes de enviar para no
            // pasarse del contexto. No generan nada.
            method == "POST" && path == "/v1/chat/completions/input_tokens" ->
                if (role == Role.CHAT) inputTokens(s, body) else wrongRole(s, path, "chat")
            method == "POST" && path == "/v1/responses/input_tokens" ->
                if (role == Role.CHAT) inputTokens(s, body) else wrongRole(s, path, "chat")
            method == "POST" && path == "/v1/responses" ->
                if (role == Role.CHAT) responses(s, body) else wrongRole(s, path, "chat")
            method == "POST" && path == "/v1/messages" ->
                if (role == Role.CHAT) anthropicMessages(s, body) else wrongRole(s, path, "chat")
            method == "POST" && path == "/v1/messages/count_tokens" ->
                if (role == Role.CHAT) inputTokens(s, body, anthropic = true) else wrongRole(s, path, "chat")
            method == "POST" && path == "/v1/chat/completions" ->
                if (role == Role.CHAT) chatCompletions(s, body) else wrongRole(s, "/v1/chat/completions", "chat")

            method == "POST" && path == "/v1/images/generations" ->
                if (role == Role.DRAW) imagesGenerations(s, body) else wrongRole(s, "/v1/images/generations", "draw")

            method == "POST" && path == "/v1/completions" ->
                if (role == Role.CHAT) completions(s, body) else wrongRole(s, "/v1/completions", "chat")

            method == "POST" && path == "/v1/embeddings" ->
                if (role == Role.CHAT) embeddings(s, body) else wrongRole(s, "/v1/embeddings", "chat")

            method == "GET" && path.startsWith("/v1/models/") ->
                modelById(s, path.removePrefix("/v1/models/"))

            else -> respondJson(s, 404, OpenAiApi.error("Not found: $method $path", OpenAiApi.ErrorType.INVALID_REQUEST))
        }
    }

    /** Check if the chat completions request asks for streaming (SSE). */
    private fun isStreamingRequest(body: ByteArray): Boolean {
        return try {
            val json = org.json.JSONObject(String(body, java.nio.charset.StandardCharsets.UTF_8))
            json.optBoolean("stream", false)
        } catch (_: Exception) {
            false
        }
    }

    /** Try forwarding to a healthy cluster peer. Returns true if forwarded successfully. */
    private fun tryClusterForward(s: Socket, method: String, path: String, headers: Map<String, String>, body: ByteArray): Boolean {
        val response = ClusterRouter.forward(method, path, headers, body) ?: return false
        respond(s, response.code, "application/json; charset=utf-8", response.body)
        return true
    }

    /** Request hit the "other interface type's" port — clearly tell the client where to go, don't make it guess */
    private fun wrongRole(s: Socket, path: String, wanted: String) {
        val where = if (wanted == "chat") "Chat model" else "Draw model"
        respondJson(s, 404, OpenAiApi.error(
            "$path is not served on this port. The $wanted API runs on its own port - " +
                "open Yumenode AI, go to Models/API -> $where -> API tab to see its address.",
            OpenAiApi.ErrorType.INVALID_REQUEST))
    }

    /** This instance's status. Both roles each report readiness of their own type of model. */
    // ─────────────── imágenes (visión por la API) ───────────────

    /**
     * Pares (mime, base64) de las partes de imagen del mensaje del usuario (OpenAI `image_url`).
     * Una URL http(s) es un error explícito: no salimos a descargar nada en nombre del cliente.
     */
    private fun imagenesChatCompletions(req: JSONObject): Pair<List<Pair<String, String>>, String?> {
        val msgs = req.optJSONArray("messages") ?: return emptyList<Pair<String, String>>() to null
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            if (m.optString("role") != "user") continue
            val c = m.opt("content") as? JSONArray ?: continue
            for (j in 0 until c.length()) {
                val parte = c.optJSONObject(j) ?: continue
                if (parte.optString("type") != "image_url") continue
                val url = when (val iu = parte.opt("image_url")) {
                    is JSONObject -> iu.optString("url")
                    is String -> iu
                    else -> ""
                }
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return emptyList<Pair<String, String>>() to
                        "no se descargan imágenes por URL: mándala incrustada en base64 " +
                        "(data:image/png;base64,…)"
                }
                val cab = ApiImages.cabecera(url) ?: return emptyList<Pair<String, String>>() to
                    "imagen ilegible: se espera una data URL (data:image/png;base64,…); " +
                    "tipos admitidos: ${ApiImages.MIMES.joinToString()}"
                out.add(cab.mime to cab.base64)
            }
        }
        return out to null
    }

    /** Lo mismo para Anthropic: bloques `{"type":"image","source":{…}}`. */
    private fun imagenesAnthropic(req: JSONObject): Pair<List<Pair<String, String>>, String?> {
        val msgs = req.optJSONArray("messages") ?: return emptyList<Pair<String, String>>() to null
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            if (m.optString("role") != "user") continue
            val c = m.opt("content") as? JSONArray ?: continue
            for (j in 0 until c.length()) {
                val parte = c.optJSONObject(j) ?: continue
                if (parte.optString("type") != "image") continue
                val src = parte.optJSONObject("source")
                    ?: return emptyList<Pair<String, String>>() to "bloque image sin source"
                if (src.optString("type") != "base64") {
                    return emptyList<Pair<String, String>>() to
                        "solo se admite source.type=base64 (no se descargan URLs)"
                }
                val mime = src.optString("media_type").lowercase()
                if (!ApiImages.valida(mime)) {
                    return emptyList<Pair<String, String>>() to
                        "media_type no soportado: $mime (admite ${ApiImages.MIMES.joinToString()})"
                }
                out.add(mime to src.optString("data"))
            }
        }
        return out to null
    }

    /**
     * Decodifica, valida y comprueba que el modelo pueda ver. Devuelve el motivo del rechazo en vez
     * de mandar la imagen a un motor que la ignoraría: callar sería peor que fallar.
     */
    private fun imagenesListas(pares: List<Pair<String, String>>): Pair<List<ChatCore.Imagen>, String?> {
        if (pares.isEmpty()) return emptyList<ChatCore.Imagen>() to null
        if (pares.size > ApiImages.MAX_POR_PETICION) {
            return emptyList<ChatCore.Imagen>() to
                "demasiadas imágenes: ${pares.size} (máximo ${ApiImages.MAX_POR_PETICION} por petición)"
        }
        if (!ChatCore.usaGguf) {
            return emptyList<ChatCore.Imagen>() to
                "la visión por la API necesita un GGUF multimodal: los .litertlm no la reciben por esta vía"
        }
        if (!ChatCore.visionOk) {
            return emptyList<ChatCore.Imagen>() to
                "el modelo cargado no ve imágenes: carga un GGUF multimodal con su mmproj"
        }
        val out = ArrayList<ChatCore.Imagen>()
        for ((mime, b64) in pares) {
            val bytes = runCatching { ApiImages.decodificar(b64) }.getOrNull()
                ?: return emptyList<ChatCore.Imagen>() to "base64 inválido en una imagen"
            ApiImages.problema(bytes, mime)?.let { return emptyList<ChatCore.Imagen>() to it }
            out.add(ChatCore.Imagen(bytes, mime))
        }
        return out to null
    }

    /**
     * `/v1/rerank`: `{query, documents:[…], top_n?}` → documentos ordenados por relevancia.
     * Necesita un modelo reranker cargado (bge-reranker y similares).
     */
    private fun rerank(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            respondJson(s, 400, OpenAiApi.error("Invalid JSON body", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val query = req.optString("query").ifEmpty { req.optString("query_text") }
        val docsArr = req.optJSONArray("documents") ?: req.optJSONArray("docs")
        if (query.isEmpty() || docsArr == null || docsArr.length() == 0) {
            respondJson(s, 400, OpenAiApi.error(
                "faltan query y documents: sin consulta o sin documentos no hay nada que ordenar",
                OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 409, OpenAiApi.error("no hay modelo cargado", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val documentos = (0 until docsArr.length()).mapNotNull { i ->
            when (val d = docsArr.opt(i)) {
                is String -> d
                is JSONObject -> d.optString("text").ifEmpty { null }
                else -> null
            }
        }
        if (documentos.isEmpty()) {
            respondJson(s, 400, OpenAiApi.error(
                "documents debe ser una lista de textos", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        served++
        lastRequest = "#$served · rerank · $query"
        val pares = runCatching { runBlocking { ChatCore.rerank(query, documentos) } }.getOrElse { e ->
            val msg = e.message ?: e.javaClass.simpleName
            val noRerank = msg.contains("rerank", true) || msg.contains("pooling", true) ||
                msg.contains("classif", true)
            respondJson(
                s, if (noRerank) 400 else 500,
                OpenAiApi.error(
                    if (noRerank) "$msg — el modelo cargado no sirve para rerank; carga un reranker (bge-reranker, jina-reranker…)"
                    else msg,
                    if (noRerank) OpenAiApi.ErrorType.INVALID_REQUEST else OpenAiApi.ErrorType.SERVER,
                ),
            )
            return
        }
        // El motor puede devolver los pares en el orden en que se enviaron o ya ordenados; se
        // reconstruye el índice por texto para no mentir con las posiciones.
        val usados = HashSet<Int>()
        val filas = pares.mapNotNull { (doc, score) ->
            val idx = documentos.indexOfFirst { it == doc && it !in usados.map { i -> documentos[i] } }
            val real = if (idx >= 0) idx else documentos.indexOf(doc).takeIf { it >= 0 }
            if (real != null) usados.add(real)
            JSONObject()
                .put("index", real ?: -1)
                .put("document", doc)
                // El motor da logits (pueden ser negativos). Se exponen los dos: el crudo tal cual
                // y el normalizado con sigmoide, que es lo que esperan muchos clientes (0..1).
                .put("relevance_score", score.toDouble())
                .put("score", 1.0 / (1.0 + Math.exp(-score.toDouble())))
        }.sortedByDescending { it.getDouble("relevance_score") }
        val topN = if (req.has("top_n")) req.optInt("top_n").coerceIn(1, filas.size.coerceAtLeast(1)) else filas.size
        respondJson(s, 200, JSONObject()
            .put("object", "list")
            .put("model", ChatCore.modelName ?: "")
            .put("results", JSONArray().apply { filas.take(topN).forEach { put(it) } }))
    }

    /**
     * `/tokenize`: `{content, add_special?, with_pieces?}` → `{tokens, count}` con el tokenizador
     * del modelo. Sirve para saber el tamaño real de un prompt antes de mandarlo.
     */
    private fun tokenize(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val content = req?.optString("content")?.ifEmpty { req.optString("text") } ?: ""
        if (content.isEmpty()) {
            respondJson(s, 400, OpenAiApi.error(
                "falta content (o text): no hay nada que tokenizar", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 409, OpenAiApi.error("no hay modelo cargado", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        // Por defecto NO se añaden tokens especiales: con `true`, un modelo con BOS metía `<bos>`
        // en los ids y la vuelta por /detokenize devolvía "<bos>Hola, mundo" en vez del texto.
        val addSpecial = req!!.optBoolean("add_special", false)
        val withPieces = req.optBoolean("with_pieces", false)
        val out = runCatching { runBlocking { ChatCore.tokenize(content, addSpecial, withPieces) } }
            .getOrElse { e ->
                respondJson(s, 500, OpenAiApi.error(e.message ?: "tokenize falló", OpenAiApi.ErrorType.SERVER))
                return
            }
        val engine = runCatching { JSONObject(out) }.getOrNull()
        // El motor puede devolver {tokens:[...]} o {tokens:[{id,piece}]}; se normaliza a ids.
        val ids = JSONArray()
        when (val t = engine?.opt("tokens")) {
            is JSONArray -> for (i in 0 until t.length()) {
                when (val e = t.opt(i)) {
                    is Number -> ids.put(e.toInt())
                    is JSONObject -> ids.put(e.optInt("id"))
                }
            }
            else -> Unit
        }
        respondJson(s, 200, JSONObject()
            .put("object", "tokenize")
            .put("count", ids.length())
            .put("tokens", ids)
            .apply { if (engine != null && withPieces) put("raw", engine) })
    }

    /** `/detokenize`: `{tokens:[…]}` → `{content}`. La vuelta de `/tokenize`. */
    private fun detokenize(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val arr = req?.optJSONArray("tokens")
        if (arr == null || arr.length() == 0) {
            respondJson(s, 400, OpenAiApi.error(
                "falta tokens: se espera un objeto con la clave tokens", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 409, OpenAiApi.error("no hay modelo cargado", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val ids = IntArray(arr.length()) { arr.optInt(it) }
        val out = runCatching { runBlocking { ChatCore.detokenize(ids) } }.getOrElse { e ->
            respondJson(s, 500, OpenAiApi.error(e.message ?: "detokenize falló", OpenAiApi.ErrorType.SERVER))
            return
        }
        val engine = runCatching { JSONObject(out) }.getOrNull()
        val texto = engine?.optString("content")?.ifEmpty { null }
            ?: engine?.optString("text")?.ifEmpty { null }
            ?: out
        respondJson(s, 200, JSONObject().put("object", "detokenize").put("content", texto))
    }

    /**
     * `/infill`: completa entre `input_prefix` e `input_suffix` (se aceptan `prefix`/`suffix` como
     * alias). Es el endpoint de llama.cpp, con la misma forma de respuesta (`content`).
     */
    private fun infill(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            respondJson(s, 400, OpenAiApi.error("Invalid JSON body", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val prefix = req.optString("input_prefix").ifEmpty { req.optString("prefix") }
        val suffix = req.optString("input_suffix").ifEmpty { req.optString("suffix") }
        if (prefix.isEmpty() && suffix.isEmpty()) {
            respondJson(s, 400, OpenAiApi.error(
                "faltan input_prefix / input_suffix (o prefix / suffix): sin ellos no hay hueco que rellenar",
                OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 409, OpenAiApi.error(
                "no hay modelo cargado", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val maxTokens = when {
            req.has("n_predict") -> req.optInt("n_predict")
            req.has("max_tokens") -> req.optInt("max_tokens")
            else -> null
        }
        val temperature = if (req.has("temperature")) req.optDouble("temperature").toFloat() else null
        served++
        lastRequest = "#$served · infill · ${prefix.takeLast(30)}"
        val texto = runCatching {
            runBlocking {
                ChatCore.infill(prefix, suffix, maxTokens, temperature, SamplingParams.from(req))
            }
        }.getOrElse { e ->
            val msg = e.message ?: e.javaClass.simpleName
            // El caso típico: el modelo cargado no es coder y no tiene tokens FIM.
            val sinFim = msg.contains("infill", true) || msg.contains("FIM", true) ||
                msg.contains("fill-in", true)
            respondJson(
                s, if (sinFim) 400 else 500,
                OpenAiApi.error(
                    if (sinFim) "$msg — este modelo no trae tokens FIM; carga uno coder (Qwen2.5-Coder, DeepSeek-Coder, CodeLlama…)"
                    else msg,
                    if (sinFim) OpenAiApi.ErrorType.INVALID_REQUEST else OpenAiApi.ErrorType.SERVER,
                ),
            )
            return
        }
        respondJson(s, 200, JSONObject()
            .put("object", "infill")
            .put("model", ChatCore.modelName ?: "")
            .put("content", texto))
    }

    private fun healthJson(): JSONObject = JSONObject()
        .put("status", "ok")
        .put("role", if (role == Role.CHAT) "chat" else "draw")


    private fun modelsJson(): JSONObject {
        val arr = JSONArray()
        val name = if (role == Role.CHAT) ChatCore.modelName else DrawCore.modelName
        name?.let {
            // "working" = esta instalación ya cargó ese modelo con éxito.
            // No dice que sea el modelo actualmente cargado, sino que está
            // registrado por el registro de uso.
            val working = appContext?.let { ctx -> ModelWorking.isWorking(ctx, it) } ?: false
            arr.put(JSONObject()
                .put("id", it)
                .put("object", "model")
                .put("created", System.currentTimeMillis() / 1000)
                .put("owned_by", "ponko")
                .put("working", working))
        }
        return JSONObject().put("object", "list").put("data", arr)
    }

    // ==================== /v1/images/generations ====================

    /**
     * OpenAI-compatible text-to-image. Parameters not given fall back to current settings from
     * the app's draw page (steps / CFG / size / negative prompt / sampler / scheduler / LoRA).
     *
     * Only supports `response_format=b64_json`: the device has no publicly accessible URL to serve
     * as image host, so the `url` return form is impossible (given, it reports an error explicitly
     * instead of quietly returning the wrong format).
     */
    private fun imagesGenerations(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            respondJson(s, 400, OpenAiApi.error("Invalid JSON body", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val prompt = req.optString("prompt", "").trim()
        if (prompt.isEmpty()) {
            respondJson(s, 400, OpenAiApi.error("prompt is required", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!DrawCore.isReady()) {
            respondJson(s, 503, OpenAiApi.error("No drawing model loaded in Yumenode AI. Open the app and load one first.", OpenAiApi.ErrorType.SERVICE_UNAVAILABLE))
            return
        }
        if (DrawCore.busy || DrawCore.uiBusy) {
            busy(s, "The drawing engine is busy with another request. Retry shortly.")
            return
        }
        val fmt = req.optString("response_format", "b64_json").lowercase()
        if (fmt != "b64_json") {
            respondJson(s, 400, OpenAiApi.error("Only response_format=b64_json is supported (this server has no public URL to serve images from). " +
                    "Pass response_format=\"b64_json\" in your request.", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }

        val n = req.optInt("n", 1).coerceIn(1, 4)
        // size: "512x512" / "1024x1024"; unrecognized falls back to the App's current settings
        var w: Int? = null
        var hgt: Int? = null
        val sizeStr = req.optString("size", "").trim()
        if (sizeStr.isNotEmpty()) {
            val m = Regex("^(\\d+)\\s*[xX×]\\s*(\\d+)$").find(sizeStr)
            if (m == null) {
                respondJson(s, 400, OpenAiApi.error("size must look like \"512x512\"", OpenAiApi.ErrorType.INVALID_REQUEST))
                return
            }
            w = m.groupValues[1].toIntOrNull()
            hgt = m.groupValues[2].toIntOrNull()
        }
        val steps = when {
            req.has("steps") -> req.optInt("steps")
            req.has("num_inference_steps") -> req.optInt("num_inference_steps")
            else -> null
        }
        val cfg = when {
            req.has("cfg_scale") -> req.optDouble("cfg_scale").toFloat()
            req.has("guidance_scale") -> req.optDouble("guidance_scale").toFloat()
            else -> null
        }
        val negative = if (req.has("negative_prompt")) req.optString("negative_prompt") else null
        val seed0 = if (req.has("seed")) req.optLong("seed") else -1L

        // ---- Native hires fix (implemented inside sd.cpp) ----
        // hires_scale: 2 = output 2x larger image (latent upscale + second denoising round)
        // hires_denoise: second-round denoise strength 0.05–0.99
        // hires_upscaler: "latent" | "lanczos" | "nearest" | ...
        val hiresScale = if (req.has("hires_scale")) req.optDouble("hires_scale").toFloat() else 0f
        val hiresDenoise = if (req.has("hires_denoise")) req.optDouble("hires_denoise").toFloat() else 0.7f
        // ---- VAE tiling (tiled encode/decode, saves memory) ----
        // vae_tiling: true/false · vae_tile_size: px · vae_tile_overlap: 0–0.5
        val vaeTiling = req.optBoolean("vae_tiling", false)
        val vaeTileSize = req.optInt("vae_tile_size", 512).coerceIn(64, 2048)
        val vaeTileOverlap = req.optDouble("vae_tile_overlap", 0.25).toFloat().coerceIn(0f, 0.5f)

        val hiresUpscaler = when (req.optString("hires_upscaler", "latent").lowercase()) {
            "lanczos" -> SdCppEngine.HiresUpscaler.LANCZOS
            "nearest" -> SdCppEngine.HiresUpscaler.NEAREST
            "latent_bicubic" -> SdCppEngine.HiresUpscaler.LATENT_BICUBIC
            "latent_antialiased" -> SdCppEngine.HiresUpscaler.LATENT_ANTIALIASED
            "latent_nearest" -> SdCppEngine.HiresUpscaler.LATENT_NEAREST
            else -> SdCppEngine.HiresUpscaler.LATENT
        }

        served++
        lastRequest = "#$served draw n=$n · " + prompt.take(40).replace("\n", " ")

        val arr = JSONArray()
        try {
            // n images passed to DrawCore together (one lock hold, generated in a row), preventing UI from sneaking in between
            val results = runBlocking {
                DrawCore.generate(prompt, n, seed0, steps, cfg, w, hgt, negative,
                    hiresScale = hiresScale,
                    hiresDenoise = hiresDenoise,
                    hiresUpscaler = hiresUpscaler,
                    vaeTiling = vaeTiling,
                    vaeTileSize = vaeTileSize,
                    vaeTileOverlap = vaeTileOverlap)
            }
            for (r in results) {
                val baos = java.io.ByteArrayOutputStream()
                r.bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
                arr.put(JSONObject().put("b64_json",
                    android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)))
            }
        } catch (e: Throwable) {
            // Getting here mostly means the client disconnected mid-way (can't write) or an engine error
            runCatching {
                respondJson(s, 500, OpenAiApi.error(e.message ?: e.javaClass.simpleName, OpenAiApi.ErrorType.SERVER))
            }
            return
        }
        respondJson(s, 200, JSONObject()
            .put("created", System.currentTimeMillis() / 1000)
            .put("data", arr))
    }

    // ==================== /v1/chat/completions ====================

    // ==================== /v1/models/{id}, /v1/completions, /v1/embeddings ====================

    /** `GET /v1/models/{id}`: el modelo cargado, o 404. */
    private fun modelById(s: Socket, id: String) {
        val model = ChatCore.modelName
        if (model == null) {
            respondJson(s, 503, OpenAiApi.error(
                "No chat model loaded in Yumenode AI.", OpenAiApi.ErrorType.SERVICE_UNAVAILABLE))
            return
        }
        if (!id.equals(model, ignoreCase = true) && !id.equals("ponko", ignoreCase = true)) {
            respondJson(s, 404, OpenAiApi.error("Model not found: $id", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        respondJson(s, 200, OpenAiApi.model(model, "ponko", System.currentTimeMillis() / 1000))
    }

    /**
     * `POST /v1/completions` (legacy): `prompt` se envía como un mensaje de
     * usuario y se devuelve en formato `text_completion`. Acepta `prompt` como
     * string o como array de strings (se unen con saltos de línea).
     */
    private fun completions(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            respondJson(s, 400, OpenAiApi.error("Invalid JSON body", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val prompt = when (val p = req.opt("prompt")) {
            is String -> p
            is JSONArray -> (0 until p.length()).joinToString("\n") { p.optString(it) }
            else -> {
                respondJson(s, 400, OpenAiApi.error(
                    "prompt is required (string or array of strings)", OpenAiApi.ErrorType.INVALID_REQUEST))
                return
            }
        }
        if (prompt.isBlank()) {
            respondJson(s, 400, OpenAiApi.error("prompt must not be empty", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 503, OpenAiApi.error(
                "No chat model loaded in Yumenode AI. Open the app and load a model first.",
                OpenAiApi.ErrorType.SERVICE_UNAVAILABLE))
            return
        }
        if (ChatCore.busy) {
            busy(s, "The model is busy with another request. Retry shortly.")
            return
        }
        val stream = req.optBoolean("stream", false)
        val sampling = OpenAiApi.parseSampling(req)
        val model = ChatCore.modelName ?: "ponko"
        val id = "cmpl-" + System.nanoTime().toString(36)
        val created = System.currentTimeMillis() / 1000
        served++
        lastRequest = "#$served ${if (stream) "stream" else "once"} · completions · ${prompt.take(40)}"
        val messages = listOf(ChatCore.Msg("user", prompt))
        val schema = if (ChatCore.supportsJsonSchema()) ToolCalling.responseFormatSchema(req) else null

        if (!stream) {
            val tokenLogprobs = if ((req.opt("logprobs") as? Number) != null) ArrayList<net.ladenthin.llama.value.TokenLogprob>() else null
            val answer = runCatching {
                runBlocking { ChatCore.generate(messages, sampling.temperature, sampling.maxTokens, onDelta = {}, jsonSchema = schema,
                    opts = SamplingParams.from(req),
                    onLogprob = tokenLogprobs?.let { list -> { t: net.ladenthin.llama.value.TokenLogprob -> list.add(t) } }) }
            }.getOrElse { e ->
                respondJson(s, 500, OpenAiApi.error(e.message ?: e.javaClass.simpleName, OpenAiApi.ErrorType.SERVER))
                return
            }
            // Cifras reales con el tokenizador del modelo; si no hay (LiteRT), heurística.
            val u = ChatCore.usageOfPrompt(prompt, answer)
            val usage = JSONObject()
                .put("prompt_tokens", u?.prompt ?: estimateTokens(prompt.length))
                .put("completion_tokens", u?.completion ?: estimateTokens(answer.length))
                .put("total_tokens", u?.let { it.prompt + it.completion }
                    ?: estimateTokens(prompt.length + answer.length))
            val lps = tokenLogprobs?.takeIf { it.isNotEmpty() }?.let {
                OpenAiApi.textLogprobs(it, includeTop = (req.opt("logprobs") as? Number)?.toInt()?.let { it > 1 } == true)
            }
            respondJson(s, 200, OpenAiApi.textCompletion(id, model, created, answer, usage, lps))
            return
        }
        val out = s.getOutputStream()
        writeHead(out, 200, "text/event-stream")
        var broke = false
        fun event(obj: JSONObject) {
            if (broke) return
            try { writeChunk(out, OpenAiApi.sseEvent(obj)) } catch (_: Throwable) {
                broke = true
                ChatCore.requestCancel()
            }
        }
        try {
            runBlocking {
                ChatCore.generate(messages, sampling.temperature, sampling.maxTokens, onDelta = { piece ->
                    event(OpenAiApi.textCompletionChunk(id, model, created, piece))
                }, jsonSchema = schema, opts = SamplingParams.from(req))
            }
            if (!broke) {
                event(OpenAiApi.textCompletionChunk(id, model, created, "").apply {
                    getJSONArray("choices").getJSONObject(0).put("finish_reason", "stop")
                })
                writeChunk(out, OpenAiApi.SSE_DONE)
            }
        } catch (e: Throwable) {
            if (!broke) event(OpenAiApi.error(e.message ?: e.javaClass.simpleName, OpenAiApi.ErrorType.SERVER))
        } finally {
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    /**
     * `POST /v1/embeddings`: usa `LlamaModel.embed()` del bind de llama.cpp.
     * Solo GGUF; con LiteRT-LM se responde 501 (esa API no expone vectores).
     */
    private fun embeddings(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            respondJson(s, 400, OpenAiApi.error("Invalid JSON body", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val texts: List<String> = when (val input = req.opt("input")) {
            is String -> listOf(input)
            is JSONArray -> (0 until input.length()).map { input.optString(it) }
            else -> {
                respondJson(s, 400, OpenAiApi.error(
                    "input is required (string or array of strings)", OpenAiApi.ErrorType.INVALID_REQUEST))
                return
            }
        }
        if (texts.isEmpty() || texts.any { it.isBlank() }) {
            respondJson(s, 400, OpenAiApi.error("input must contain non-empty strings", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 503, OpenAiApi.error(
                "No chat model loaded in Yumenode AI. Open the app and load a model first.",
                OpenAiApi.ErrorType.SERVICE_UNAVAILABLE))
            return
        }
        if (!ChatCore.supportsJsonSchema()) {
            respondJson(s, 501, OpenAiApi.error(
                "Embeddings need a .gguf model: the LiteRT-LM engine does not expose vectors.",
                OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (ChatCore.busy) {
            busy(s, "The model is busy with another request. Retry shortly.")
            return
        }
        served++
        lastRequest = "#$served embeddings · ${texts.size} input(s)"
        val vectors = runCatching {
            runBlocking { ChatCore.embedding(texts) }
        }.getOrElse { e ->
            val msg = e.message ?: e.javaClass.simpleName
            // El modelo se cargó sin setEmbedding(true): es configuracion, no fallo del server.
            if (msg.contains("embedding support", ignoreCase = true)) {
                respondJson(s, 409, OpenAiApi.error(
                    "Model loaded without embedding support: enable «Embeddings mode» in Models/API and reload the model.",
                    OpenAiApi.ErrorType.INVALID_REQUEST))
            } else {
                respondJson(s, 500, OpenAiApi.error(msg, OpenAiApi.ErrorType.SERVER))
            }
            return
        }
        val chars = texts.sumOf { it.length }
        val counts = texts.map { ChatCore.countTokens(it) }
        val exact = if (counts.all { it != null }) counts.sumOf { it!! } else null
        val usage = JSONObject()
            .put("prompt_tokens", exact ?: estimateTokens(chars))
            .put("total_tokens", exact ?: estimateTokens(chars))
        respondJson(s, 200, OpenAiApi.embeddings(ChatCore.modelName ?: "ponko", vectors, usage))
    }

    /**
     * Cuenta los tokens de **entrada** sin generar: `/v1/chat/completions/input_tokens`,
     * `/v1/responses/input_tokens` y `/v1/messages/count_tokens` de Anthropic.
     *
     * Se cuenta el prompt **ya renderizado con la plantilla** (más las instrucciones de herramientas
     * si vienen), que es lo que de verdad consume contexto — no la suma de los mensajes.
     */
    private fun inputTokens(s: Socket, body: ByteArray, anthropic: Boolean = false) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            respondJson(s, 400, OpenAiApi.error("Invalid JSON body", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 409, OpenAiApi.error("no hay modelo cargado", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val mensajes = ArrayList<ChatCore.Msg>()
        // Anthropic manda el prompt de sistema aparte.
        if (anthropic) {
            val sys = when (val x = req.opt("system")) {
                is String -> x
                is JSONArray -> (0 until x.length()).mapNotNull { i ->
                    (x.opt(i) as? JSONObject)?.optString("text")?.ifEmpty { null }
                }.joinToString("\n")
                else -> ""
            }
            if (sys.isNotEmpty()) mensajes.add(ChatCore.Msg("system", sys))
        }
        OpenAiApi.parseMessages(req.optJSONArray("messages")).forEach {
            if (it.text.isNotEmpty()) mensajes.add(ChatCore.Msg(it.role, it.text))
        }
        if (mensajes.isEmpty()) {
            respondJson(s, 400, OpenAiApi.error("messages is required", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val tools = if (ToolCalling.toolsAllowed(req)) ToolCalling.parseTools(req) else emptyList()
        val efectivos = if (tools.isEmpty()) mensajes else ToolCalling.normalize(mensajes) +
            ChatCore.Msg("system", ToolCalling.instructions(tools, ToolCalling.forcedTool(req)))
        val u = ChatCore.usageOf(efectivos, "")
        val n = u?.prompt ?: estimateTokens(efectivos.sumOf { it.text.length })
        served++
        lastRequest = "#$served · input_tokens · $n"
        // Anthropic espera `input_tokens`; llama.cpp y la API de OpenAI, lo mismo. Un solo campo.
        respondJson(s, 200, JSONObject().put("input_tokens", n))
    }

    /**
     * `POST /v1/messages` (API de Anthropic): Claude Code y el SDK de Anthropic apuntando al teléfono.
     *
     * El `system` va aparte, el contenido son bloques y el final se cuenta con `stop_reason`. Se
     * reutiliza la misma maquinaria de herramientas que el resto: instrucciones en el sistema y
     * traducción de la llamada, con rescate si el modelo la escribe como texto.
     */
    /**
     * `POST /v1/responses`: la API de Responses de OpenAI. Texto e instrucciones; las herramientas
     * de esta API no se traducen todavía y se ignoran (se documenta en el CHANGELOG).
     */
    private fun responses(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return respondJson(s, 400, ResponsesApi.error("cuerpo JSON inválido", "invalid_request_error"))
        val mensajes = ResponsesApi.toMessages(req)
        if (mensajes.none { it.role == "user" }) {
            return respondJson(s, 400, ResponsesApi.error("input debe traer un mensaje de usuario", "invalid_request_error"))
        }
        if (!ChatCore.isReady()) {
            return respondJson(s, 503, ResponsesApi.error("no hay modelo cargado en la app"))
        }
        // Las imágenes de `/v1/responses` (input_image) todavía no se entregan al motor: mejor decirlo
        // que devolver una respuesta que finge haberlas visto.
        val crudoInput = req.opt("input")?.toString() ?: ""
        if (crudoInput.contains("\"input_image\"") || crudoInput.contains("\"image_url\"")) {
            return respondJson(
                s, 400,
                ResponsesApi.error(
                    "las imágenes aún no se admiten en /v1/responses: usa /v1/chat/completions (image_url)",
                    "invalid_request_error",
                ),
            )
        }
        if (ChatCore.busy) return busy(s, "The model is busy with another request. Retry shortly.")
        val maxTokens = (req.opt("max_output_tokens") as? Number)?.toInt()?.takeIf { it > 0 }
        val temperatura = (req.opt("temperature") as? Number)?.toFloat()
        val opts = ChatCore.GenOptions(topP = (req.opt("top_p") as? Number)?.toFloat())
        // Herramientas: formato plano (name/parameters), no el anidado de chat completions.
        // Con la vuelta de una herramienta en el input se responde sin sobre (ver OpenAI).
        val tools = if (ResponsesApi.traeResultadoDeHerramienta(req)) emptyList()
            else ResponsesApi.parseTools(req)
        val forzada = ResponsesApi.forcedTool(req)
        val efectivos = if (tools.isEmpty()) mensajes else ToolCalling.normalize(mensajes) +
            ChatCore.Msg(
                "system",
                ToolCalling.instructions(
                    tools, forzada, answerOnly = ResponsesApi.traeResultadoDeHerramienta(req),
                ),
            )
        val id = "resp_" + System.nanoTime().toString(36) + (1000..9999).random()
        val modelo = ChatCore.modelName ?: req.optString("model", "")
        val stream = req.optBoolean("stream", false)
        served++
        lastRequest = "#$served · responses ${if (stream) "stream" else "once"} · " +
            (mensajes.lastOrNull { it.role == "user" }?.text?.take(40) ?: "")

        val uso = ChatCore.usageOf(efectivos, "")
        val entrada = uso?.prompt ?: estimateTokens(efectivos.sumOf { it.text.length })

        if (!stream) {
            val crudo = runCatching {
                runBlocking { ChatCore.generate(efectivos, temperatura, maxTokens, onDelta = {}, opts = opts) }
            }.getOrElse { e ->
                return respondJson(s, 500, ResponsesApi.error(e.message ?: e.javaClass.simpleName))
            }
            val (texto, llamadas) = responsesClasificar(crudo, tools)
            // Con el resultado ya en la mano, un modelo pequeño a veces repite el sobre en vez de
            // contestar: se reintenta sin herramientas para que use la información.
            val respuesta = respuestaLlana(texto, llamadas.firstOrNull(), crudo, tools, req, mensajes, temperatura, maxTokens, opts)
            val salida = ChatCore.usageOf(efectivos, crudo)?.completion ?: estimateTokens(crudo.length)
            respondJson(s, 200, ResponsesApi.response(id, modelo, respuesta, entrada, salida, llamadas = llamadas))
            return
        }

        val out = s.getOutputStream()
        writeHead(out, 200, "text/event-stream")
        var roto = false
        fun evento(tipo: String, data: JSONObject) {
            if (roto) return
            try {
                writeChunk(out, ResponsesApi.event(tipo, data))
            } catch (_: Throwable) {
                roto = true
                ChatCore.requestCancel()
            }
        }
        val acumulado = StringBuilder()
        val itemId = "msg_" + id.removePrefix("resp_")
        try {
            evento("response.created", JSONObject()
                .put("type", "response.created")
                .put("response", ResponsesApi.skeleton(id, modelo, "in_progress")))
            evento("response.output_item.added", JSONObject()
                .put("type", "response.output_item.added")
                .put("output_index", 0)
                .put("item", JSONObject()
                    .put("type", "message").put("id", itemId)
                    .put("status", "in_progress").put("role", "assistant")
                    .put("content", JSONArray())))
            evento("response.content_part.added", JSONObject()
                .put("type", "response.content_part.added")
                .put("item_id", itemId).put("output_index", 0).put("content_index", 0)
                .put("part", JSONObject().put("type", "output_text").put("text", "").put("annotations", JSONArray())))
            runBlocking {
                ChatCore.generate(efectivos, temperatura, maxTokens, onDelta = { trozo ->
                    acumulado.append(trozo)
                    evento("response.output_text.delta", JSONObject()
                        .put("type", "response.output_text.delta")
                        .put("item_id", itemId).put("output_index", 0).put("content_index", 0)
                        .put("delta", trozo))
                }, opts = opts)
            }
            val crudo = acumulado.toString()
            val (texto, llamadas) = responsesClasificar(crudo, tools)
            val salida = ChatCore.usageOf(efectivos, crudo)?.completion ?: estimateTokens(crudo.length)
            evento("response.output_text.done", JSONObject()
                .put("type", "response.output_text.done")
                .put("item_id", itemId).put("output_index", 0).put("content_index", 0)
                .put("text", texto))
            // Si el modelo pidió una herramienta, se anuncia como ítem aparte con sus argumentos.
            llamadas.forEachIndexed { i, llamada ->
                val fcId = "fc_" + id.removePrefix("resp_") + (if (llamadas.size > 1) "_$i" else "")
                val indice = i + 1
                evento("response.output_item.added", JSONObject()
                    .put("type", "response.output_item.added")
                    .put("output_index", indice)
                    .put("item", ResponsesApi.functionCallItem(llamada.first, llamada.second, "", fcId)))
                evento("response.function_call_arguments.delta", JSONObject()
                    .put("type", "response.function_call_arguments.delta")
                    .put("item_id", fcId).put("output_index", indice)
                    .put("delta", llamada.third))
                evento("response.function_call_arguments.done", JSONObject()
                    .put("type", "response.function_call_arguments.done")
                    .put("item_id", fcId).put("output_index", indice)
                    .put("arguments", llamada.third))
            }
            evento("response.completed", JSONObject()
                .put("type", "response.completed")
                .put("response", ResponsesApi.response(id, modelo, texto, entrada, salida, llamadas = llamadas)))
        } catch (e: Throwable) {
            evento("response.failed", JSONObject()
                .put("type", "response.failed")
                .put("response", ResponsesApi.skeleton(id, modelo, "failed")
                    .put("error", ResponsesApi.error(e.message ?: e.javaClass.simpleName))))
        } finally {
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    private fun anthropicMessages(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) return anthropicError(s, 400, "invalid_request_error", "cuerpo JSON inválido")
        val mensajes = AnthropicApi.toTurns(req)
        if (mensajes.none { it.role == "user" }) {
            return anthropicError(s, 400, "invalid_request_error", "messages debe traer un mensaje de usuario")
        }
        if (!ChatCore.isReady()) {
            return anthropicError(s, 503, "api_error", "no hay modelo cargado en la app")
        }
        if (ChatCore.busy) return anthropicError(s, 429, "overloaded_error", "el modelo está ocupado")

        // Con la vuelta de una herramienta ya en el mensaje, se responde sin el sobre (ver OpenAI).
        val tools = if (AnthropicApi.traeResultadoDeHerramienta(req)) emptyList()
            else AnthropicApi.parseTools(req)
        val forzada = AnthropicApi.forcedTool(req)
        val efectivos = if (tools.isEmpty()) mensajes else ToolCalling.normalize(mensajes) +
            ChatCore.Msg(
                "system",
                ToolCalling.instructions(
                    tools, forzada, answerOnly = AnthropicApi.traeResultadoDeHerramienta(req),
                ),
            )
        val maxTokens = (req.opt("max_tokens") as? Number)?.toInt()?.takeIf { it > 0 }
        val temperatura = (req.opt("temperature") as? Number)?.toFloat()
        val paradas = req.optJSONArray("stop_sequences")
            ?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        // Imágenes (bloques `image`): se pasan al motor aparte del texto.
        val (paresImgA, errImgA) = imagenesAnthropic(req)
        if (errImgA != null) {
            return respondJson(s, 400, AnthropicApi.error("invalid_request_error", errImgA))
        }
        val (imagenesA, errVisorA) = imagenesListas(paresImgA)
        if (errVisorA != null) {
            return respondJson(s, 400, AnthropicApi.error("invalid_request_error", errVisorA))
        }
        var opts = ChatCore.GenOptions(
            topP = (req.opt("top_p") as? Number)?.toFloat(),
            topK = (req.opt("top_k") as? Number)?.toInt()?.takeIf { it > 0 },
            stop = paradas,
        )
        if (imagenesA.isNotEmpty()) opts = opts.copy(images = imagenesA)
        val id = "msg_" + System.nanoTime().toString(36) + (1000..9999).random()
        val modelo = ChatCore.modelName ?: req.optString("model", "")
        val stream = req.optBoolean("stream", false)
        served++
        lastRequest = "#$served · anthropic ${if (stream) "stream" else "once"} · " +
            (mensajes.lastOrNull { it.role == "user" }?.text?.take(40) ?: "")

        if (!stream) {
            val crudo = runCatching {
                runBlocking { ChatCore.generate(efectivos, temperatura, maxTokens, onDelta = {}, opts = opts) }
            }.getOrElse { e ->
                return anthropicError(s, 500, "api_error", e.message ?: e.javaClass.simpleName)
            }
            val cuerpo = anthropicRespuesta(id, modelo, crudo, tools, efectivos, req)
            val sinLlamada = (cuerpo.getJSONArray("content").length() == 1) &&
                cuerpo.getJSONArray("content").getJSONObject(0).optString("type") == "text" &&
                cuerpo.optString("stop_reason") == "end_turn"
            if (sinLlamada && tools.isNotEmpty()) {
                val textoActual = cuerpo.getJSONArray("content").getJSONObject(0).optString("text")
                if (textoActual.trimStart().startsWith("{\"tool\"")) {
                    val llano = respuestaLlana(textoActual, null, textoActual, tools, req, mensajes, temperatura, maxTokens, opts)
                    cuerpo.getJSONArray("content").getJSONObject(0).put("text", llano)
                }
            }
            respondJson(s, 200, cuerpo)
            return
        }

        val out = s.getOutputStream()
        writeHead(out, 200, "text/event-stream")
        var roto = false
        fun evento(tipo: String, data: JSONObject) {
            if (roto) return
            try {
                writeChunk(out, AnthropicApi.event(tipo, data))
            } catch (_: Throwable) {
                roto = true
                ChatCore.requestCancel()
            }
        }
        val acumulado = StringBuilder()
        val uso = ChatCore.usageOf(efectivos, "")
        val entrada = uso?.prompt ?: estimateTokens(efectivos.sumOf { it.text.length })
        try {
            evento("message_start", AnthropicApi.messageStart(id, modelo, entrada))
            evento("ping", JSONObject().put("type", "ping"))
            evento("content_block_start", AnthropicApi.blockStart(0))
            runBlocking {
                ChatCore.generate(efectivos, temperatura, maxTokens, onDelta = { trozo ->
                    acumulado.append(trozo)
                    evento("content_block_delta", AnthropicApi.textDelta(0, trozo))
                }, opts = opts)
            }
            evento("content_block_stop", AnthropicApi.blockStop(0))
            val final = anthropicRespuesta(id, modelo, acumulado.toString(), tools, efectivos, req, soloClasificar = true)
            // Si hubo llamada a herramienta, Anthropic la manda como un bloque aparte.
            (0 until final.getJSONArray("content").length()).forEach { i ->
                val bloque = final.getJSONArray("content").getJSONObject(i)
                if (bloque.optString("type") == "tool_use") {
                    val idx = i + 1
                    evento("content_block_start", JSONObject()
                        .put("type", "content_block_start")
                        .put("index", idx)
                        .put("content_block", JSONObject()
                            .put("type", "tool_use")
                            .put("id", bloque.optString("id"))
                            .put("name", bloque.optString("name"))
                            .put("input", JSONObject())))
                    evento("content_block_delta", JSONObject()
                        .put("type", "content_block_delta")
                        .put("index", idx)
                        .put("delta", JSONObject()
                            .put("type", "input_json_delta")
                            .put("partial_json", bloque.opt("input").toString())))
                    evento("content_block_stop", AnthropicApi.blockStop(idx))
                }
            }
            val salida = (final.optJSONObject("usage")?.optInt("output_tokens") ?: 0)
            evento("message_delta", AnthropicApi.messageDelta(final.optString("stop_reason", "end_turn"), salida))
            evento("message_stop", AnthropicApi.messageStop())
        } catch (e: Throwable) {
            evento("error", AnthropicApi.error("api_error", e.message ?: e.javaClass.simpleName))
        } finally {
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    /** Cuerpo de respuesta de Anthropic a partir de lo que devolvió el motor. */
    private fun anthropicRespuesta(
        id: String,
        modelo: String,
        crudo: String,
        tools: List<ToolCalling.Tool>,
        efectivos: List<ChatCore.Msg>,
        req: JSONObject,
        soloClasificar: Boolean = false,
    ): JSONObject {
        var texto = crudo
        val llamadas = ArrayList<Pair<String, Pair<String, String>>>()
        if (tools.isNotEmpty() && !soloClasificar) {
            val parsed = ToolCalling.parseOutput(crudo)
            val validas = ToolCalling.llamadasDe(crudo, tools)
            if (validas.isNotEmpty()) {
                texto = ""
                validas.forEachIndexed { i, c ->
                    llamadas.add("toolu_" + System.nanoTime().toString(36) + "_" + i to (c.name to c.arguments))
                }
            } else {
                texto = parsed.answer.ifEmpty { crudo }
            }
        } else if (tools.isNotEmpty()) {
            // En streaming solo hace falta saber si hubo llamada (el texto ya se emitió).
            val parsed = ToolCalling.parseOutput(crudo)
            val validas = ToolCalling.llamadasDe(crudo, tools)
            validas.forEachIndexed { i, c ->
                llamadas.add("toolu_" + System.nanoTime().toString(36) + "_" + i to (c.name to c.arguments))
            }
            texto = if (validas.isNotEmpty()) "" else parsed.answer
        }
        val uso = ChatCore.usageOf(efectivos, crudo)
        val entrada = uso?.prompt ?: estimateTokens(efectivos.sumOf { it.text.length })
        val salida = uso?.completion ?: estimateTokens(crudo.length)
        val motivo = when {
            llamadas.isNotEmpty() -> "tool_use"
            ChatCore.stopReason == "length" -> "max_tokens"
            else -> "end_turn"
        }
        return AnthropicApi.message(id, modelo, texto, llamadas, motivo, entrada, salida)
    }

    /**
     * Si el modelo contestó con el sobre de herramientas en vez de una respuesta (típico de modelos
     * pequeños cuando ya tienen el resultado), se regenera **una vez sin herramientas**.
     */
    private fun respuestaLlana(
        texto: String,
        llamada: Triple<String, String, String>?,
        crudo: String,
        tools: List<ToolCalling.Tool>,
        req: JSONObject,
        sinHerramientas: List<ChatCore.Msg>,
        temperatura: Float?,
        maxTokens: Int?,
        opts: ChatCore.GenOptions,
    ): String {
        if (llamada != null || tools.isEmpty()) return texto
        // El modelo puede devolver el sobre con saltos de línea o sangría: se compara sin espacios.
        val compacto = crudo.filterNot { it.isWhitespace() }
        val pareceSobre = compacto.startsWith("{\"tool\"") || compacto.startsWith("{\"answer\"")
        if (!pareceSobre) return texto
        val llano = runCatching {
            runBlocking { ChatCore.generate(sinHerramientas, temperatura, maxTokens, onDelta = {}, opts = opts) }
        }.getOrNull()
        return llano?.takeIf { it.isNotBlank() } ?: texto
    }

    /** Separa texto y llamada de lo que devolvió el motor, para Responses. */
    private fun responsesClasificar(
        crudo: String,
        tools: List<ToolCalling.Tool>,
    ): Pair<String, List<Triple<String, String, String>>> {
        if (tools.isEmpty()) return crudo to emptyList()
        val parsed = ToolCalling.parseOutput(crudo)
        val validas = ToolCalling.llamadasDe(crudo, tools)
        return if (validas.isEmpty()) {
            // Si el modelo devolvió un `answer` vacío, mejor el texto crudo que una respuesta en blanco.
            parsed.answer.ifEmpty { crudo } to emptyList()
        } else {
            val sello = System.nanoTime().toString(36)
            "" to validas.mapIndexed { i, c -> Triple("call_" + sello + "_" + i, c.name, c.arguments) }
        }
    }

    private fun anthropicError(s: Socket, code: Int, tipo: String, mensaje: String) =
        respondJson(s, code, AnthropicApi.error(tipo, mensaje))

    private fun chatCompletions(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (req == null) {
            respondJson(s, 400, OpenAiApi.error("Invalid JSON body", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val messages = OpenAiApi.parseMessages(req.optJSONArray("messages"))
            .map { ChatCore.Msg(it.role, it.text) }
        if (!OpenAiApi.hasUserMessage(messages.map { OpenAiApi.Message(it.role, it.text) })) {
            respondJson(s, 400, OpenAiApi.error("messages must contain a non-empty user message", OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        if (!ChatCore.isReady()) {
            respondJson(s, 503, OpenAiApi.error(
                "No chat model loaded in Yumenode AI. Open the app and load a model first.",
                OpenAiApi.ErrorType.SERVICE_UNAVAILABLE))
            return
        }
        if (ChatCore.busy) {
            busy(s, "The model is busy with another request. Retry shortly.")
            return
        }
        // LiteRT-LM no puede restringir por esquema, devolver probabilidades ni ejecutar herramientas.
        // Decirlo es mejor que tragárselo: el cliente sabría que pidió algo que no recibió.
        if (!ChatCore.supportsJsonSchema()) {
            val pidio = when {
                ToolCalling.responseFormatSchema(req) != null -> "response_format"
                (req.opt("logprobs") as? Boolean) == true ||
                    (req.opt("logprobs") as? Number)?.toInt()?.let { it > 0 } == true -> "logprobs"
                else -> null
            }
            if (pidio != null) {
                respondJson(s, 400, OpenAiApi.error(
                    "$pidio no está disponible con modelos .litertlm: carga un .gguf para esa función",
                    OpenAiApi.ErrorType.INVALID_REQUEST))
                return
            }
        }

        val stream = req.optBoolean("stream", false)
        val wantsLogprobs = (req.opt("logprobs") as? Boolean) == true
        // En streaming los logprobs viajan por token; solo interesan las alternativas si se pidieron.
        val includeTop = req.has("top_logprobs") && !req.isNull("top_logprobs") && req.optInt("top_logprobs", 0) > 0
        // `n` (varias respuestas): se admite en chat simple y sin streaming. Con herramientas o
        // schema la respuesta es una; en streaming el estándar pide n flujos y aquí no se finge.
        val nOpciones = req.optInt("n", 1).coerceIn(1, 4)
        if (nOpciones > 1 && (stream || (req.optJSONArray("tools")?.length() ?: 0) > 0 ||
                req.optJSONObject("response_format") != null)
        ) {
            respondJson(s, 400, OpenAiApi.error(
                "n>1 solo se admite en chat simple (sin stream, sin tools y sin response_format).",
                OpenAiApi.ErrorType.INVALID_REQUEST))
            return
        }
        val sampling = OpenAiApi.parseSampling(req)
        val temperature = sampling.temperature
        val maxTokens = sampling.maxTokens
        val model = ChatCore.modelName ?: "ponko"
        val id = "chatcmpl-" + System.nanoTime().toString(36)
        val created = System.currentTimeMillis() / 1000
        served++

        // ---- Tool calling (solo GGUF: usa decodificación restringida) ----
        // El modelo no habla el protocolo de herramientas de ningún proveedor:
        // se le describe cada tool en un mensaje de sistema y se le obliga a
        // responder un JSON válido (withJsonSchema); luego se traduce a
        // `tool_calls` de OpenAI.
        // Si el último mensaje es el resultado de una herramienta, toca RESPONDER: se quitan las
        // herramientas del prompt. Con el sobre puesto, los modelos pequeños vuelven a llamar en
        // bucle (medido con gemma-2-2b y con el coder 0.5B); sin él contestan con el resultado.
        val afterToolResult = messages.lastOrNull()?.role == "tool"
        // Las herramientas funcionan en los DOS motores: con GGUF la llamada se restringe con
        // gramática; con LiteRT (sin decodificación restringida) se pide por sobre y se rescata.
        val tools = if (ToolCalling.toolsAllowed(req) && !afterToolResult) ToolCalling.parseTools(req)
            else emptyList()
        val forcedTool = if (tools.isEmpty()) null else ToolCalling.forcedTool(req)
        val toolSchema = if (tools.isEmpty() || !ChatCore.supportsJsonSchema()) null
            else ToolCalling.responseSchema(tools, forcedTool)
        // response_format solo aplica cuando no hay tools (si hay, manda el schema de tools)
        val formatSchema = if (tools.isEmpty() && ChatCore.supportsJsonSchema()) {
            ToolCalling.responseFormatSchema(req)
        } else null
        val schema = toolSchema ?: formatSchema
        // Imágenes del turno del usuario: viajan aparte del texto, no se aplanan con él.
        val (paresImg, errImg) = imagenesChatCompletions(req)
        if (errImg != null) {
            return respondJson(s, 400, OpenAiApi.error(errImg, OpenAiApi.ErrorType.INVALID_REQUEST))
        }
        val (imagenes, errVision) = imagenesListas(paresImg)
        if (errVision != null) {
            return respondJson(s, 400, OpenAiApi.error(errVision, OpenAiApi.ErrorType.INVALID_REQUEST))
        }
        // Parámetros de muestreo por petición (top_p, top_k, seed, stop, penalizaciones…).
        if (imagenes.isNotEmpty() && tools.isNotEmpty()) {
            return respondJson(
                s, 400,
                OpenAiApi.error(
                    "la visión con herramientas todavía no está soportada: manda la imagen sin `tools`",
                    OpenAiApi.ErrorType.INVALID_REQUEST,
                ),
            )
        }
        var opts = SamplingParams.from(req)
        if (imagenes.isNotEmpty()) opts = opts.copy(images = imagenes)
        val effectiveMessages = when {
            tools.isNotEmpty() -> ToolCalling.normalize(messages) +
                ChatCore.Msg("system", ToolCalling.instructions(tools, forcedTool, afterToolResult))
            formatSchema != null -> messages + ChatCore.Msg("system", ToolCalling.jsonInstructions(formatSchema))
            else -> messages
        }
        // tool_choice:"required" → si el modelo contesta texto en vez de llamar,
        // se reintenta una vez forzando la primera herramienta.
        val toolRequired = tools.isNotEmpty() && ToolCalling.toolChoiceRequired(req)

        val preview = messages.lastOrNull { it.role == "user" }?.text?.take(40)?.replace("\n", " ") ?: ""
        lastRequest = "#$served ${if (stream) "stream" else "once"}" +
            (if (tools.isNotEmpty()) " · tools(${tools.size})" else "") + " · $preview"

        // ---- Camino nativo: el modelo usa su propia plantilla de herramientas (requiere jinja).
        // Se intenta primero y, si el backend no puede (modelo sin plantilla de herramientas o
        // build sin jinja), se sigue con el sobre JSON de siempre en vez de fallar.
        if (tools.isNotEmpty() && ChatCore.supportsJsonSchema()) {
            val nativeTurn = runCatching {
                runBlocking {
                    ChatCore.runNativeTools(
                        messagesJson = req.optJSONArray("messages")?.toString().orEmpty(),
                        toolsJson = req.optJSONArray("tools")?.toString().orEmpty(),
                        toolChoice = ToolCalling.nativeToolChoice(req),
                        temperature = temperature,
                        maxTokens = maxTokens,
                        opts = opts,
                    )
                }
            }.getOrNull()
            val faltaLlamadaObligatoria =
                ToolCalling.toolChoiceRequired(req) && (nativeTurn?.calls?.isEmpty() != false)
            // Un modelo sin entrenamiento de herramientas puede escribir la llamada como texto:
            // se rescata si el nombre es una herramienta declarada, en vez de devolver JSON crudo.
            val rescatada = if (nativeTurn != null && nativeTurn.calls.isEmpty()) {
                ToolCalling.salvageCall(nativeTurn.content, ToolCalling.parseTools(req))
            } else null
            val turno = if (rescatada != null) ChatCore.NativeTurn(
                content = "", calls = listOf(rescatada), finish = "tool_calls",
            ) else nativeTurn
            val faltaAhora = ToolCalling.toolChoiceRequired(req) && (turno?.calls?.isEmpty() != false)
            if (turno != null && !faltaAhora &&
                (turno.calls.isNotEmpty() || turno.content.isNotBlank())
            ) {
                lastRequest += if (rescatada != null) " · nativo (rescatada)" else " · nativo"
                if (rescatada != null) android.util.Log.i("YumenodeTools", "llamada rescatada del texto: ${rescatada.name}")
                respondNative(s, turno, stream, messages, id, model, created, req)
                return
            }
            // `tool_choice: required` no lo impone el servidor embebido: si el modelo no llamó,
            // se refuerza con el sobre + gramática (que sí lo fuerza de forma determinista).
        }

        if (!stream) {
            // logprobs: solo en el camino simple (sin tools ni response_format), donde hay
            // correspondencia 1:1 entre el texto devuelto y los tokens generados.
            val tokenLogprobs = if (wantsLogprobs && schema == null) ArrayList<net.ladenthin.llama.value.TokenLogprob>() else null
            val raw = runCatching {
                runBlocking { ChatCore.generate(
                    effectiveMessages, temperature, maxTokens, onDelta = {}, jsonSchema = schema, opts = opts,
                    onLogprob = tokenLogprobs?.let { list -> { t: net.ladenthin.llama.value.TokenLogprob -> list.add(t) } },
                ) }
            }.getOrElse { e ->
                respondJson(s, 500, OpenAiApi.error(e.message ?: e.javaClass.simpleName, OpenAiApi.ErrorType.SERVER))
                return
            }
            var parsed = if (tools.isEmpty()) null else ToolCalling.parseOutput(raw)
            // Sin decodificación restringida el modelo puede escribir la llamada como texto:
            // se rescata igual que en el camino nativo.
            if (tools.isNotEmpty() && parsed?.call == null) {
                ToolCalling.salvageCall(raw, tools)?.let { c ->
                    parsed = ToolCalling.Result(ToolCalling.Call(c.name, c.arguments), "")
                }
            }
            // Con herramientas declaradas, una llamada a un nombre inventado no es una llamada.
            if (tools.isNotEmpty() && parsed?.call != null && parsed.call.let { c -> ToolCalling.declarada(c, tools) } == null) {
                parsed = ToolCalling.Result(null, raw)
            }
            var finalRaw = raw
            if (toolRequired && parsed?.call == null) {
                val forcedName = tools.first().name
                val retryMsgs = ToolCalling.normalize(messages) +
                    ChatCore.Msg("system", ToolCalling.instructions(tools, forcedName))
                val retry = runCatching {
                    runBlocking {
                        ChatCore.generate(
                            retryMsgs, temperature, maxTokens, onDelta = {},
                            jsonSchema = ToolCalling.responseSchema(tools, forcedName), opts = opts,
                        )
                    }
                }.getOrNull()
                if (retry != null) {
                    finalRaw = retry
                    parsed = ToolCalling.parseOutput(retry)
                }
            }
            // Llamadas que de verdad están declaradas: las inventadas no llegan al cliente.
            val callsValidas = if (tools.isEmpty()) emptyList()
                else ToolCalling.llamadasDe(finalRaw, tools)
            var answer = parsed?.answer?.takeIf { callsValidas.isEmpty() } ?: finalRaw
            if (formatSchema != null) {
                answer = ToolCalling.normalizeJsonOutput(answer)
                // Reintento correctivo: los modelos pequeños a veces envuelven el
                // valor (p. ej. {"data": [...]} cuando el schema pide un array) o
                // no devuelven JSON. Se repite una vez pidiendo el tipo exacto.
                val wantType = ToolCalling.schemaTopType(formatSchema)
                if (wantType != null && !ToolCalling.matchesTopType(answer, wantType)) {
                    val opener = if (wantType == "array") "'['" else "'{'"
                    val fixMsgs = effectiveMessages + ChatCore.Msg(
                        "system",
                        "Tu respuesta anterior no cumplia el schema: hacia falta un JSON de tipo " +
                            "'$wantType'. Responde de nuevo SOLO con ese JSON, empezando por " +
                            opener + " y sin vallas de codigo ni texto alrededor.",
                    )
                    val retry = runCatching {
                        runBlocking {
                            ChatCore.generate(fixMsgs, temperature, maxTokens, onDelta = {}, jsonSchema = schema, opts = opts)
                        }
                    }.getOrNull()
                    val fixed = retry?.let { ToolCalling.normalizeJsonOutput(it) }
                    if (fixed != null && ToolCalling.matchesTopType(fixed, wantType)) answer = fixed
                }
            }
            // Prompt contado con la plantilla del modelo ya aplicada (no la suma de mensajes).
            val u = ChatCore.usageOf(effectiveMessages, finalRaw)
            val promptChars = effectiveMessages.sumOf { it.text.length }
            val usage = JSONObject()
                .put("prompt_tokens", u?.prompt ?: estimateTokens(promptChars))
                .put("completion_tokens", u?.completion ?: estimateTokens(finalRaw.length))
                .put("total_tokens", u?.let { it.prompt + it.completion }
                    ?: estimateTokens(promptChars + finalRaw.length))
            // Varias llamadas en un turno (parallel tool calls): se devuelven todas, cada una con su id.
            if (callsValidas.isNotEmpty()) {
                val calls = JSONArray().apply {
                    callsValidas.forEachIndexed { i, c ->
                        put(OpenAiApi.toolCall("call_" + System.nanoTime().toString(36) + "_" + i, c.name, c.arguments))
                    }
                }
                respondJson(s, 200, OpenAiApi.chatCompletionToolCalls(id, model, created, calls, usage))
            } else {
                if (nOpciones > 1) {
                    // Varias respuestas: la primera ya está; el resto se generan con semillas
                    // distintas para que no salgan idénticas.
                    val respuestas = mutableListOf(answer)
                    val semillaBase = opts.seed ?: (System.nanoTime() and 0x7FFFFFFF).toInt()
                    for (i in 1 until nOpciones) {
                        val extra = runCatching {
                            runBlocking {
                                ChatCore.generate(
                                    effectiveMessages, temperature, maxTokens, onDelta = {},
                                    jsonSchema = null, opts = opts.copy(seed = semillaBase + i),
                                )
                            }
                        }.getOrNull()
                        if (!extra.isNullOrBlank()) respuestas.add(extra)
                    }
                    respondJson(s, 200, OpenAiApi.chatCompletionMany(
                        id, model, created, respuestas, usage, ChatCore.stopReason))
                } else {
                    val lps = tokenLogprobs?.takeIf { it.isNotEmpty() }?.let {
                        OpenAiApi.chatLogprobs(it, includeTop = req.has("top_logprobs") && !req.isNull("top_logprobs") && req.optInt("top_logprobs", 0) > 0)
                    }
                    respondJson(s, 200, OpenAiApi.chatCompletion(id, model, created, answer, usage, ChatCore.stopReason, lps))
                }
            }
            return
        }
        // ---- SSE streaming ----
        val out = s.getOutputStream()
        writeHead(out, 200, "text/event-stream")
        var broke = false
        fun event(obj: JSONObject) {
            if (broke) return
            try { writeChunk(out, OpenAiApi.sseEvent(obj)) } catch (_: Throwable) {
                broke = true
                ChatCore.requestCancel()   // client disconnected, stop computing
            }
        }
        // Texto emitido, para el chunk de `usage` cuando el cliente lo pide.
        val streamed = StringBuilder()
        fun deltaEvent(content: String, role: String? = null) {
            if (content.isNotEmpty()) streamed.append(content)
            event(OpenAiApi.chatChunk(id, model, created, content, role))
        }
        // stream_options: {include_usage: true} → chunk final con choices: [] y usage.
        val wantUsage = req.optJSONObject("stream_options")?.optBoolean("include_usage") == true
        fun emitUsage() {
            if (!wantUsage) return
            val u = ChatCore.usageOf(effectiveMessages, streamed.toString())
            val pt = u?.prompt ?: estimateTokens(effectiveMessages.sumOf { it.text.length })
            val ct = u?.completion ?: estimateTokens(streamed.length)
            event(OpenAiApi.chatChunkUsage(id, model, created, pt, pt + ct))
        }
        try {
            deltaEvent("", role = "assistant")
            if (tools.isNotEmpty()) {
                // Con herramientas el JSON solo es válido al terminar: se
                // acumula y se emite una única entrada tool_calls completa.
                val raw = runBlocking { ChatCore.generate(
                    effectiveMessages, temperature, maxTokens, onDelta = {}, jsonSchema = schema, opts = opts
                ) }
                val validas = ToolCalling.llamadasDe(raw, tools)
                if (validas.isNotEmpty()) {
                    val calls = JSONArray().apply {
                        validas.forEachIndexed { i, c ->
                            put(OpenAiApi.toolCall("call_" + System.nanoTime().toString(36) + "_" + i, c.name, c.arguments))
                        }
                    }
                    event(OpenAiApi.chatChunkToolCalls(id, model, created, calls))
                    event(OpenAiApi.chatChunkFinish(id, model, created, "tool_calls"))
                } else {
                    deltaEvent(raw)
                    event(OpenAiApi.chatChunkFinish(id, model, created))
                }
            } else {
                // Con logprobs cada chunk lleva el texto de la respuesta y las probabilidades del
                // token que lo produjo (el razonamiento queda fuera, así que cuadran 1:1).
                runBlocking {
                    ChatCore.generate(
                        effectiveMessages, temperature, maxTokens,
                        onDelta = { piece ->
                            if (wantsLogprobs) streamed.append(piece) else deltaEvent(piece)
                        },
                        opts = opts,
                        onAnswerToken = if (!wantsLogprobs) null else { text, lps ->
                            val elegido = lps.firstOrNull()
                            val top = JSONArray()
                            if (includeTop) lps.firstOrNull()?.topLogprobs?.forEach { a ->
                                top.put(JSONObject().put("token", a.token)
                                    .put("logprob", a.logprob.toDouble())
                                    .put("bytes", OpenAiApi.tokenBytesPublic(a.token)))
                            }
                            val entry = JSONObject()
                                .put("token", elegido?.token ?: text)
                                .put("logprob", (elegido?.logprob ?: Float.NaN).toDouble())
                                .put("bytes", OpenAiApi.tokenBytesPublic(elegido?.token ?: text))
                                .put("top_logprobs", top)
                            val obj = JSONObject().put("content", JSONArray().put(entry))
                                .put("refusal", JSONObject.NULL)
                            event(OpenAiApi.chatChunk(id, model, created, text, logprobs = obj))
                        },
                    )
                }
                event(OpenAiApi.chatChunkFinish(id, model, created, ChatCore.stopReason))
            }
            emitUsage()
            if (!broke) writeChunk(out, OpenAiApi.SSE_DONE)
        } catch (e: Throwable) {
            if (!broke) {
                event(OpenAiApi.error(e.message ?: e.javaClass.simpleName, OpenAiApi.ErrorType.SERVER))
            }
        } finally {
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    /** Rough token estimate (local models have no tokenizer interface, 4 chars ≈ 1 token) — usage field only */
    private fun estimateTokens(chars: Int): Int = TokenEstimator.fromChars(chars)

    /**
     * Respuesta de una generación con herramientas nativas: `tool_calls` con los nombres y
     * argumentos que produjo el parser del modelo, o el texto si decidió no llamar a ninguna.
     */
    private fun respondNative(
        s: Socket,
        turn: ChatCore.NativeTurn,
        stream: Boolean,
        messages: List<ChatCore.Msg>,
        id: String,
        model: String,
        created: Long,
        req: JSONObject,
    ) {
        val u = ChatCore.usageOf(messages, turn.content)
        val promptChars = messages.sumOf { it.text.length }
        val promptTokens = u?.prompt ?: estimateTokens(promptChars)
        val completionTokens = u?.completion ?: estimateTokens(turn.content.length)
        val usage = JSONObject()
            .put("prompt_tokens", promptTokens)
            .put("completion_tokens", completionTokens)
            .put("total_tokens", u?.let { it.prompt + it.completion } ?: estimateTokens(promptChars + turn.content.length))
        val calls = JSONArray()
        turn.calls.forEach { c -> calls.put(OpenAiApi.toolCall(c.id, c.name, c.arguments)) }
        val finish = when {
            turn.calls.isNotEmpty() -> "tool_calls"
            turn.finish == "length" -> "length"
            else -> "stop"
        }
        if (!stream) {
            if (turn.calls.isNotEmpty()) respondJson(s, 200, OpenAiApi.chatCompletionToolCalls(id, model, created, calls, usage))
            else respondJson(s, 200, OpenAiApi.chatCompletion(id, model, created, turn.content, usage, finish))
            return
        }
        val out = s.getOutputStream()
        writeHead(out, 200, "text/event-stream")
        var broke = false
        fun event(obj: JSONObject) {
            if (broke) return
            try { writeChunk(out, OpenAiApi.sseEvent(obj)) } catch (_: Throwable) { broke = true }
        }
        try {
            event(OpenAiApi.chatChunk(id, model, created, "", role = "assistant"))
            if (turn.content.isNotEmpty()) event(OpenAiApi.chatChunk(id, model, created, turn.content))
            if (turn.calls.isNotEmpty()) event(OpenAiApi.chatChunkToolCalls(id, model, created, calls))
            event(OpenAiApi.chatChunkFinish(id, model, created, finish))
            if (req.optJSONObject("stream_options")?.optBoolean("include_usage") == true) {
                event(OpenAiApi.chatChunkUsage(id, model, created, promptTokens, promptTokens + completionTokens))
            }
            if (!broke) writeChunk(out, OpenAiApi.SSE_DONE)
        } finally {
            // Cierre de la codificación chunked: sin esto el cliente ve un cuerpo truncado.
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    // ==================== HTTP output ====================


    private fun respond(
        s: Socket,
        code: Int,
        contentType: String?,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val out = s.getOutputStream()
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: Authorization, Content-Type\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n")
        extraHeaders.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }


    // ==================== Ollama (/api/*) ====================
    //
    // Protocolo de Ollama para que Open WebUI y los SDK de Ollama usen el teléfono sin adaptador:
    // NDJSON (una línea JSON por evento) en vez de SSE, y `options` en vez de parámetros sueltos.

    /** Versión que decimos ser: los clientes exigen semver y comparan capacidades. */
    private val OLLAMA_COMPAT_VERSION = "0.12.0"

    private fun ollamaError(s: Socket, code: Int, msg: String) =
        respondJson(s, code, JSONObject().put("error", msg))

    /**
     * `/props` de llama-server: lo que un cliente consulta para saber si el modelo le sirve
     * (contexto, plantilla, arquitectura). Los datos salen del GGUF, no de una tabla.
     */
    private fun propsJson(): JSONObject {
        val meta = ChatCore.metaInfo()
        val preset = ModelPresets.presetFor(ChatCore.modelName)
        val params = JSONObject()
            .put("temperature", preset.temperature.toDouble())
            .put("top_p", preset.topP.toDouble())
            .put("top_k", preset.topK)
        return JSONObject()
            .put("model_path", ChatCore.modelName ?: "")
            .put("model_alias", ChatCore.modelName ?: "")
            .put("chat_template", meta?.chatTemplate ?: "")
            .put("total_slots", 1)
            .put("build_info", "yumenode · llama.cpp (android)")
            .put("default_generation_settings", JSONObject()
                .put("n_ctx", meta?.nCtxTrain ?: 0)
                .put("params", params))
            .put("model_meta", JSONObject().apply {
                put("architecture", meta?.architecture ?: preset.family)
                put("name", meta?.name ?: "")
                put("n_ctx_train", meta?.nCtxTrain ?: 0)
                put("n_embd", meta?.nEmbd ?: 0)
                put("n_vocab", meta?.nVocab ?: 0)
                put("n_params", meta?.nParams ?: 0L)
                put("size_bytes", meta?.sizeBytes ?: 0L)
                put("ftype", meta?.ftype ?: "")
                put("vision", meta?.vision ?: false)
            })
    }

    /** Detalles que Ollama espera en `tags`/`show`. */
    private fun ollamaDetails(nombre: String): JSONObject {
        val familia = ModelPresets.presetFor(nombre).family
        val params = Regex("(?i)(\\d+(?:\\.\\d+)?)b(?![a-z])").find(nombre)
            ?.groupValues?.get(1)?.let { it + "B" } ?: ""
        val quant = Regex("(?i)[-_.](q\\d[_a-z0-9]*)\\.gguf").find(nombre)
            ?.groupValues?.get(1)?.uppercase() ?: ""
        return JSONObject()
            .put("parent_model", "")
            .put("format", "gguf")
            .put("family", familia)
            .put("families", JSONArray().put(familia))
            .put("parameter_size", params)
            .put("quantization_level", quant)
    }

    /**
     * Identificador estable del modelo para los clientes. **No** es el hash del fichero (serían
     * gigabytes al abrir la lista): es un resumen de nombre y tamaño, suficiente como clave.
     */
    private fun ollamaDigest(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
            .digest((f.name + ":" + f.length()).toByteArray(Charsets.UTF_8))
        return "sha256:" + md.joinToString("") { "%02x".format(it) }
    }

    private fun ollamaModelJson(f: File): JSONObject = JSONObject()
        .put("name", f.name)
        .put("model", f.name)
        .put("modified_at", java.time.Instant.ofEpochMilli(f.lastModified()).toString())
        .put("size", f.length())
        .put("digest", ollamaDigest(f))
        .put("details", ollamaDetails(f.name))

    /** `/api/tags`: los GGUF del disco — Ollama lista lo descargado, no lo cargado. */
    private fun ollamaTags(): JSONObject {
        val lista = JSONArray()
        val vistos = HashSet<String>()
        val dirs = listOfNotNull(modelsDir, modelsDir?.let { File(it, "gguf") })
        for (dir in dirs) {
            val ficheros = dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", true) } ?: continue
            for (f in ficheros.sortedByDescending { it.lastModified() }) {
                if (vistos.add(f.name)) lista.put(ollamaModelJson(f))
            }
        }
        return JSONObject().put("models", lista)
    }

    /** `/api/ps`: lo que está cargado ahora mismo. */
    private fun ollamaPs(): JSONObject {
        val lista = JSONArray()
        val nombre = if (role == Role.CHAT) ChatCore.modelName else DrawCore.modelName
        nombre?.let {
            val f = modelsDir?.let { d -> File(d, it).takeIf { x -> x.exists() } ?: File(File(d, "gguf"), it) }
            lista.put(JSONObject()
                .put("name", it)
                .put("model", it)
                .put("size", f?.length() ?: 0)
                .put("digest", f?.let { x -> ollamaDigest(x) } ?: "")
                .put("details", ollamaDetails(it))
                .put("expires_at", java.time.Instant.now().plusSeconds(86_400).toString())
                .put("size_vram", 0))
        }
        return JSONObject().put("models", lista)
    }

    /** `/api/show`: lo que consultan los clientes antes de mandar una petición. */
    private fun ollamaShow(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val nombre = req?.optString("model").orEmpty().ifEmpty { req?.optString("name").orEmpty() }
        if (nombre.isEmpty()) return ollamaError(s, 400, "falta model")
        val cargado = (if (role == Role.CHAT) ChatCore.modelName else DrawCore.modelName) == nombre
        val caps = JSONArray().put("completion")
        if (!cargado) {
            return ollamaError(s, 404, "$nombre no está cargado: Ollama mostraría la ficha del registro, y aquí no hay registro")
        }
        val meta = ChatCore.metaInfo()
        val arch = meta?.architecture ?: ModelPresets.presetFor(nombre).family
        val info = JSONObject()
            .put("general.architecture", arch)
        if (meta != null) {
            info.put("general.parameter_count", meta.nParams)
            info.put("general.file_type", meta.ftype ?: "")
            info.put("$arch.context_length", meta.nCtxTrain)
            info.put("$arch.embedding_length", meta.nEmbd)
            info.put("$arch.vocab_size", meta.nVocab)
        }
        if (meta?.vision == true) caps.put("vision")
        respondJson(s, 200, JSONObject()
            .put("model", nombre)
            .put("modified_at", java.time.Instant.now().toString())
            .put("details", ollamaDetails(nombre))
            .put("model_info", info)
            .put("capabilities", caps)
            .put("license", "")
            .put("system", "")
            .put("template", ""))
    }

    /** Cuerpo final (o único) de `/api/chat` y `/api/generate`. */
    private fun ollamaFinal(model: String, ns: Long, u: ChatCore.Usage?): JSONObject = JSONObject()
        .put("model", model)
        .put("created_at", java.time.Instant.now().toString())
        .put("done", true)
        .put("done_reason", "stop")
        .put("total_duration", ns)
        .put("load_duration", 0L)
        .put("prompt_eval_count", u?.prompt ?: 0)
        .put("prompt_eval_duration", 0L)
        .put("eval_count", u?.completion ?: 0)
        .put("eval_duration", ns)

    /**
     * `format` de Ollama: `"json"` pide un objeto JSON válido, y un objeto es ya el esquema.
     * Se traduce al mismo `jsonSchema` que usa `response_format` en el camino OpenAI.
     */
    private fun ollamaSchema(req: JSONObject): String? = when (val f = req.opt("format")) {
        null, JSONObject.NULL -> null
        is String -> if (f.equals("json", ignoreCase = true)) "{\"type\":\"object\"}" else null
        is JSONObject -> f.toString()
        else -> null
    }

    /** Opciones de Ollama (`options`) → las nuestras. */
    private fun ollamaGenOptions(opt: JSONObject?): ChatCore.GenOptions {
        if (opt == null) return ChatCore.GenOptions()
        fun num(k: String): Number? = opt.opt(k) as? Number
        return ChatCore.GenOptions(
            topP = num("top_p")?.toFloat(),
            topK = num("top_k")?.toInt()?.takeIf { it > 0 },
            minP = num("min_p")?.toFloat(),
            seed = num("seed")?.toInt(),
            stop = opt.optJSONArray("stop")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                ?: emptyList(),
            repeatPenalty = num("repeat_penalty")?.toFloat(),
        )
    }

    /** NDJSON: cabecera + una línea por evento, con el mismo `0\r\n\r\n` final que el SSE. */
    private fun ndjsonSink(s: Socket): Pair<OutputStream, (JSONObject) -> Unit> {
        val out = s.getOutputStream()
        writeHead(out, 200, "application/x-ndjson")
        return out to { o: JSONObject ->
            writeChunk(out, o.toString() + "\n")
        }
    }

    /**
     * `/api/pull`: descarga del **catálogo de la app** lo que pida el cliente (`qwen3:1.7b`,
     * `qwen-3-1.7b-litert`…). No hay registro de Ollama: los nombres se resuelven contra el catálogo
     * y, si hay ambigüedad, se responde con las candidatas en vez de bajar gigabytes al azar.
     */
    private fun ollamaPull(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return ollamaError(s, 400, "cuerpo JSON inválido")
        val pedido = req.optString("name").ifEmpty { req.optString("model") }
        if (pedido.isEmpty()) return ollamaError(s, 400, "falta `name`")
        val ctx = appContext ?: return ollamaError(s, 501, "esta instancia no puede descargar modelos")
        val stream = req.optBoolean("stream", true)

        val clave = ModelDownloader.resolverClave(pedido) ?: run {
            // Ni una sola candidata clara: se listan para que el cliente corrija el nombre.
            val parecidas = ModelDownloader.clavesDisponibles()
                .filter { ModelCatalogMatch.normalizar(it).contains(ModelCatalogMatch.normalizar(pedido)) }
                .take(8)
            val pista = if (parecidas.isEmpty()) {
                "no está en el catálogo; prueba con: " +
                    ModelDownloader.clavesDisponibles().take(6).joinToString()
            } else {
                "hay varias que encajan; sé más concreto: " + parecidas.joinToString()
            }
            ollamaError(s, 404, "modelo «$pedido» no encontrado en el catálogo: $pista")
            return
        }
        val nombreArchivo = ModelDownloader.getModelFilePath(ctx, clave).substringAfterLast('/')

        // Ya está en disco: Ollama responde `success` sin bajar nada.
        if (ModelDownloader.isModelDownloaded(ctx, clave)) {
            if (stream) {
                val (out, linea) = ndjsonSink(s)
                served++
                lastRequest = "#$served · pull · $clave (ya descargado)"
                runCatching {
                    linea(JSONObject().put("status", "already downloaded").put("digest", clave))
                    linea(JSONObject().put("status", "success").put("digest", clave))
                    // Cierre del chunkeado: sin `0\r\n\r\n` el cliente ve la respuesta truncada.
                    out.write("0\r\n\r\n".toByteArray())
                    out.flush()
                    s.close()
                }
            } else {
                served++
                lastRequest = "#$served · pull · $clave (ya descargado)"
                respondJson(s, 200, JSONObject().put("status", "success").put("digest", clave))
            }
            return
        }

        served++
        lastRequest = "#$served · pull · $clave"
        val sink: ((JSONObject) -> Unit)?
        var out: java.io.OutputStream? = null
        if (stream) {
            val par = ndjsonSink(s)
            out = par.first
            sink = par.second
            runCatching {
                sink(JSONObject().put("status", "pulling manifest"))
                sink(JSONObject().put("status", "pulling ${nombreArchivo.substringBeforeLast('.')}"))
            }
        } else {
            sink = null
        }

        var ultimoAviso = 0L
        val resultado = runBlocking {
            ModelDownloader.downloadBlocking(clave, ctx) { info ->
                // Un aviso por segundo como mucho: 600 líneas por minuto no le sirven a nadie.
                val ahora = System.currentTimeMillis()
                if (sink != null && ahora - ultimoAviso >= 1000) {
                    ultimoAviso = ahora
                    runCatching {
                        sink(
                            JSONObject()
                                .put("status", "pulling " + info.downloadedBytes / 1048576 + " MB")
                                .put("completed", info.downloadedBytes)
                                .put("total", info.totalBytes)
                                .put("percent", (info.progress * 100).toInt()),
                        )
                    }
                }
            }
        }

        val exito = resultado is ModelDownloader.DownloadResult.Success
        val detalle = when (resultado) {
            is ModelDownloader.DownloadResult.Success -> "success"
            is ModelDownloader.DownloadResult.Failure -> resultado.error
            is ModelDownloader.DownloadResult.NetworkError -> resultado.message
            ModelDownloader.DownloadResult.Cancelled -> "descarga cancelada"
        }
        if (stream) {
            runCatching {
                val o = JSONObject()
                if (exito) {
                    o.put("status", "success")
                } else {
                    o.put("status", "error").put("error", detalle)
                }
                o.put("digest", clave)
                sink?.invoke(o)
                out!!.write("0\r\n\r\n".toByteArray())
                out.flush()
                s.close()
            }
        } else {
            if (exito) {
                respondJson(s, 200, JSONObject().put("status", "success").put("digest", clave))
            } else {
                ollamaError(s, 500, detalle)
            }
        }
    }

    private fun ollamaChat(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return ollamaError(s, 400, "cuerpo JSON inválido")
        val arr = req.optJSONArray("messages") ?: return ollamaError(s, 400, "faltan messages")
        if (!ChatCore.isReady()) return ollamaError(s, 409, "no hay modelo cargado")
        val msgs = ArrayList<ChatCore.Msg>()
        val mensajesOai = JSONArray()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val imagenes = m.optJSONArray("images")?.length() ?: 0
            val texto = if (imagenes > 0) {
                m.optString("content") + "\n\n[imágenes omitidas: este modelo no admite visión]"
            } else m.optString("content")
            msgs.add(ChatCore.Msg(m.optString("role", "user"), texto))
            mensajesOai.put(JSONObject().put("role", m.optString("role", "user")).put("content", texto))
        }
        if (msgs.isEmpty()) return ollamaError(s, 400, "sin mensajes")
        val modelo = ChatCore.modelName ?: req.optString("model", "")
        val stream = req.optBoolean("stream", true)
        val opt = req.optJSONObject("options")
        val temp = (opt?.opt("temperature") as? Number)?.toFloat()
        val numPredict = (opt?.opt("num_predict") as? Number)?.toInt()?.takeIf { it > 0 }
        val gen = ollamaGenOptions(opt)
        val esquema = ollamaSchema(req).takeIf { ChatCore.supportsJsonSchema() }
        // Open WebUI manda `tools` en el mismo formato que OpenAI: se usan si vienen.
        val herramientas = req.optJSONArray("tools")
        if (herramientas != null && herramientas.length() > 0) {
            ollamaChatTools(s, req, mensajesOai, herramientas, modelo, temp, numPredict, gen)
            return
        }
        served++
        lastRequest = "#$served · ollama chat · " + msgs.last().text.take(40)
        val t0 = System.nanoTime()
        val salida = StringBuilder()
        val promptTexto = msgs.joinToString("\n") { it.text }

        if (!stream) {
            val r = runCatching {
                runBlocking { ChatCore.generate(msgs, temp, numPredict, onDelta = { salida.append(it) }, jsonSchema = esquema, opts = gen) }
            }
            r.exceptionOrNull()?.let { e ->
                return ollamaError(s, 500, e.message ?: e.javaClass.simpleName)
            }
            val u = ChatCore.usageOfPrompt(promptTexto, salida.toString())
            respondJson(s, 200, ollamaFinal(modelo, System.nanoTime() - t0, u).put(
                "message", JSONObject().put("role", "assistant").put("content", salida.toString())))
            return
        }
        val (out, linea) = ndjsonSink(s)
        var roto = false
        try {
            runBlocking {
                ChatCore.generate(msgs, temp, numPredict, onDelta = { trozo ->
                    salida.append(trozo)
                    if (roto) return@generate
                    runCatching {
                        linea(JSONObject()
                            .put("model", modelo)
                            .put("created_at", java.time.Instant.now().toString())
                            .put("message", JSONObject().put("role", "assistant").put("content", trozo))
                            .put("done", false))
                    }.onFailure { roto = true; ChatCore.requestCancel() }
                }, jsonSchema = esquema, opts = gen)
            }
            if (!roto) {
                val u = ChatCore.usageOfPrompt(promptTexto, salida.toString())
                linea(ollamaFinal(modelo, System.nanoTime() - t0, u).put(
                    "message", JSONObject().put("role", "assistant").put("content", "")))
            }
        } catch (e: Throwable) {
            if (!roto) runCatching { linea(JSONObject().put("error", e.message ?: e.javaClass.simpleName)) }
        } finally {
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    /**
     * `/api/chat` con `tools`: se usa la plantilla nativa del modelo y, si contesta la llamada como
     * texto (modelos sin entrenamiento de herramientas), se rescata. Ollama espera los argumentos
     * como **objeto**, no como cadena.
     */
    private fun ollamaChatTools(
        s: Socket,
        req: JSONObject,
        mensajesOai: JSONArray,
        tools: JSONArray,
        modelo: String,
        temp: Float?,
        numPredict: Int?,
        gen: ChatCore.GenOptions,
    ) {
        served++
        lastRequest = "#$served · ollama tools"
        val t0 = System.nanoTime()
        val declaradas = ToolCalling.parseTools(req)
        // El camino nativo (plantilla de llama.cpp) solo existe para GGUF. Con LiteRT se usa el mismo
        // sobre JSON que `/v1/chat/completions`: antes, con LiteRT, esto devolvía un 500.
        val turno: ChatCore.NativeTurn = if (!ChatCore.usaGguf) {
            val base = ArrayList<ChatCore.Msg>()
            for (i in 0 until mensajesOai.length()) {
                val m = mensajesOai.optJSONObject(i) ?: continue
                base.add(ChatCore.Msg(m.optString("role", "user"), m.optString("content")))
            }
            val mensajes = ToolCalling.normalize(base) +
                ChatCore.Msg("system", ToolCalling.instructions(declaradas))
            val texto = runCatching {
                runBlocking {
                    ChatCore.generate(mensajes, temp, numPredict, onDelta = {}, jsonSchema = null, opts = gen)
                }
            }.getOrElse { e ->
                return ollamaError(s, 500, e.message ?: e.javaClass.simpleName)
            }
            ChatCore.NativeTurn(texto, emptyList(), ChatCore.stopReason)
        } else {
            runCatching {
                runBlocking { ChatCore.runNativeTools(mensajesOai.toString(), tools.toString(), "auto", temp, numPredict, gen) }
            }.getOrElse { e ->
                return ollamaError(s, 500, e.message ?: e.javaClass.simpleName)
            }
        }
        val llamadas: List<ToolCalling.Call> =
            turno.calls.map { ToolCalling.Call(it.name, it.arguments) }
                .ifEmpty { ToolCalling.llamadasDe(turno.content, declaradas) }
        val mensaje = JSONObject().put("role", "assistant")
        if (llamadas.isNotEmpty()) {
            mensaje.put("content", "")
            mensaje.put("tool_calls", JSONArray().apply {
                llamadas.forEach { c ->
                    put(JSONObject().put("function", JSONObject()
                        .put("name", c.name)
                        .put("arguments", runCatching { JSONObject(c.arguments) }.getOrDefault(JSONObject()))))
                }
            })
            android.util.Log.i("YumenodeTools", "ollama: ${llamadas.size} llamada(s) de herramienta")
        } else {
            mensaje.put("content", turno.content)
        }
        val u = ChatCore.usageOfPrompt(mensajesOai.toString(), turno.content)
        val final = ollamaFinal(modelo, System.nanoTime() - t0, u).put("message", mensaje)
        if (!req.optBoolean("stream", true)) {
            respondJson(s, 200, final)
            return
        }
        val (out, linea) = ndjsonSink(s)
        try {
            linea(JSONObject()
                .put("model", modelo)
                .put("created_at", java.time.Instant.now().toString())
                .put("message", mensaje)
                .put("done", false))
            linea(final.put("message", JSONObject().put("role", "assistant").put("content", "")))
        } catch (_: Throwable) {
            // el cliente colgó
        } finally {
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    private fun ollamaGenerate(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return ollamaError(s, 400, "cuerpo JSON inválido")
        val prompt = req.optString("prompt")
        if (prompt.isEmpty()) return ollamaError(s, 400, "falta prompt")
        if (!ChatCore.isReady()) return ollamaError(s, 409, "no hay modelo cargado")
        val modelo = ChatCore.modelName ?: req.optString("model", "")
        val stream = req.optBoolean("stream", true)
        val opt = req.optJSONObject("options")
        val temp = (opt?.opt("temperature") as? Number)?.toFloat()
        val numPredict = (opt?.opt("num_predict") as? Number)?.toInt()?.takeIf { it > 0 }
        val gen = ollamaGenOptions(opt)
        val esquema = ollamaSchema(req).takeIf { ChatCore.supportsJsonSchema() }
        val msgs = listOf(ChatCore.Msg("user", prompt))
        served++
        lastRequest = "#$served · ollama generate · " + prompt.take(40)
        val t0 = System.nanoTime()
        val salida = StringBuilder()

        if (!stream) {
            val r = runCatching {
                runBlocking { ChatCore.generate(msgs, temp, numPredict, onDelta = { salida.append(it) }, jsonSchema = esquema, opts = gen) }
            }
            r.exceptionOrNull()?.let { e ->
                return ollamaError(s, 500, e.message ?: e.javaClass.simpleName)
            }
            val u = ChatCore.usageOfPrompt(prompt, salida.toString())
            respondJson(s, 200, ollamaFinal(modelo, System.nanoTime() - t0, u)
                .put("response", salida.toString()))
            return
        }
        val (out, linea) = ndjsonSink(s)
        var roto = false
        try {
            runBlocking {
                ChatCore.generate(msgs, temp, numPredict, onDelta = { trozo ->
                    salida.append(trozo)
                    if (roto) return@generate
                    runCatching {
                        linea(JSONObject()
                            .put("model", modelo)
                            .put("created_at", java.time.Instant.now().toString())
                            .put("response", trozo)
                            .put("done", false))
                    }.onFailure { roto = true; ChatCore.requestCancel() }
                }, jsonSchema = esquema, opts = gen)
            }
            if (!roto) {
                val u = ChatCore.usageOfPrompt(prompt, salida.toString())
                linea(ollamaFinal(modelo, System.nanoTime() - t0, u).put("response", ""))
            }
        } catch (e: Throwable) {
            if (!roto) runCatching { linea(JSONObject().put("error", e.message ?: e.javaClass.simpleName)) }
        } finally {
            runCatching { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        }
    }

    /** `/api/embed` (nuevo, `input`) y `/api/embeddings` (viejo, `prompt`). */
    private fun ollamaEmbed(s: Socket, body: ByteArray) {
        val req = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return ollamaError(s, 400, "cuerpo JSON inválido")
        val textos = when (val entrada = req.opt("input") ?: req.opt("prompt")) {
            is String -> listOf(entrada)
            is JSONArray -> (0 until entrada.length()).map { entrada.optString(it) }
            else -> emptyList()
        }.filter { it.isNotEmpty() }
        if (textos.isEmpty()) return ollamaError(s, 400, "falta input (texto o lista de textos)")
        if (!ChatCore.isReady()) return ollamaError(s, 409, "no hay modelo cargado")
        val vectores = runCatching { runBlocking { ChatCore.embedding(textos) } }.getOrElse { e ->
            return ollamaError(s, 501, e.message ?: "este modelo no expone embeddings")
        }
        val modelo = ChatCore.modelName ?: ""
        // Ollama viejo devuelve un único vector; el nuevo, una lista.
        if (req.has("prompt") && !req.has("input")) {
            respondJson(s, 200, JSONObject()
                .put("embedding", JSONArray(vectores.first().map { it.toDouble() })))
        } else {
            respondJson(s, 200, JSONObject()
                .put("model", modelo)
                .put("embeddings", JSONArray().apply {
                    vectores.forEach { v -> put(JSONArray(v.map { it.toDouble() })) }
                })
                .put("total_duration", 0L)
                .put("load_duration", 0L)
                .put("prompt_eval_count", textos.sumOf { it.length }))
        }
    }

    private fun respondJson(s: Socket, code: Int, obj: JSONObject, extraHeaders: Map<String, String> = emptyMap()) =
        respond(s, code, "application/json; charset=utf-8", obj.toString().toByteArray(Charsets.UTF_8), extraHeaders)

    /** 429 con `Retry-After` (el cliente OpenAI reintenta solo). */
    private fun busy(s: Socket, msg: String) = respondJson(
        s, 429, OpenAiApi.error(msg, OpenAiApi.ErrorType.RATE_LIMIT),
        mapOf("Retry-After" to "1"),
    )

    /** SSE header: chunked transfer, no Content-Length upfront; send while computing */
    private fun writeHead(out: OutputStream, code: Int, contentType: String) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(" OK\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Cache-Control: no-cache\r\n")
        sb.append("Transfer-Encoding: chunked\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
        out.flush()
    }

    private fun writeChunk(out: OutputStream, text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        out.write(Integer.toHexString(b.size).toByteArray())
        out.write("\r\n".toByteArray())
        out.write(b)
        out.write("\r\n".toByteArray())
        out.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        403 -> "Forbidden"; 404 -> "Not Found"; 429 -> "Too Many Requests"; 500 -> "Internal Server Error"
        503 -> "Service Unavailable"; else -> "OK"
    }

    private fun readLine(ins: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = ins.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun readBytes(ins: InputStream, len: Int): ByteArray {
        val b = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = ins.read(b, off, len - off)
            if (n <= 0) break
            off += n
        }
        return if (off == len) b else b.copyOf(off)
    }
}
