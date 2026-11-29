// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import java.io.File
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ladenthin.llama.LlamaModel
import net.ladenthin.llama.value.StopReason
import net.ladenthin.llama.value.ChatMessage
import net.ladenthin.llama.value.ContentPart
import net.ladenthin.llama.parameters.InferenceParameters
import net.ladenthin.llama.value.Pair as LlamaPair

/**
 * Shared entry point for the chat engine: both the app UI and the "chat API" service obtain models
 * and run generation from here.
 *
 * Why this layer: the model was originally a MainActivity private field; Activity destruction closes it;
 * but the API service needs to keep serving after the app goes to background, so the model must live
 * on a process-level singleton. MainActivity just registers the reference ([attachLiteRt] / [attachGguf] /
 * [release]), while view rebuilds or theme switches don't affect it here.
 *
 * Serialization: the local model can only run one request at a time (llama.cpp's KV slot and LiteRT's
 * conversation are not thread-safe); all generation goes through [lock], exposes [busy], and UI and API
 * avoid each other.
 */
object ChatCore {

    /** OpenAI-style single message (role: system / user / assistant) */
    class Msg(val role: String, val text: String)

    @Volatile private var engine: Engine? = null
    @Volatile private var llama: LlamaModel? = null

    /** Currently loaded model name (API's /v1/models uses it as id) */
    @Volatile var modelName: String? = null

    /** Runtime + backend realmente usados ("llama.cpp CPU", "LiteRT-LM GPU", ...). */
    @Volatile var backendLabel: String? = null
        private set

    /** Whether model supports image input (currently API text-only, kept for future multimodal interface) */
    @Volatile var visionOk = false

    /** ¿El modelo cargado es un GGUF de llama.cpp? El multimodal de la API solo va por ahí. */
    val usaGguf: Boolean get() = llama != null

    /** Una imagen para el camino multimodal: bytes y tipo MIME. */
    data class Imagen(val bytes: ByteArray, val mime: String)

    /** El .litertlm cargado sabe razonar (la API lo activa salvo que el cliente lo apague). */
    @Volatile private var liteRtThinking = false
        private set

    /** Whether currently generating (UI avoids accordingly, don't fight API for the same KV slot) */
    @Volatile var busy = false
        private set

    /** User/client requested interruption of current generation */
    @Volatile private var cancelFlag = false

    /** Premium: GPU thread priority boost for inference (toggle en Ajustes, leído al cargar modelo). */
    @Volatile var gpuPriority: Boolean = false
        private set

    /** Called by the model loader to sync the preference into the engine. */
    fun setGpuPriority(on: Boolean) { gpuPriority = on }

    private val lock = Mutex()

    /** LiteRT conversation cache: the client resends full history each round; if it matches, reuse the
 * conversation, saving repeated prefill. */
    private class Cached(
        val prior: List<Msg>,
        val sys: String,
        /** Ajustes con los que se creó: si cambian, la conversación no sirve. */
        val firma: String,
        val conv: Conversation,
    )
    private var cache: Cached? = null

    fun attachLiteRt(
        eng: Engine,
        name: String,
        vision: Boolean,
        backend: String = "LiteRT-LM",
        thinkingSupported: Boolean = false,
    ) {
        clearCache()
        engine = eng
        llama = null
        liteRtThinking = thinkingSupported
        modelName = name
        backendLabel = backend
        visionOk = vision
    }

    fun attachGguf(model: LlamaModel, name: String, vision: Boolean, backend: String = "llama.cpp") {
        clearCache()
        llama = model
        engine = null
        modelName = name
        backendLabel = backend
        visionOk = vision
    }

    /**
     * Etiqueta breve para la nota de rendimiento del chat:
     * "llama.cpp CPU · qwen2.5-0.5b-instruct-q4_k_m.gguf".
     */
    fun perfMeta(): String? {
        val m = modelName ?: return null
        val b = backendLabel ?: if (llama != null) "llama.cpp" else "LiteRT-LM"
        val short = if (m.length > 28) m.take(27) + "…" else m
        return "$b · $short"
    }

    /** Model unloaded (user unloaded in UI, or process exiting) — only drops references, does not close
 * (owner closes). */
    fun release() {
        clearCache()
        engine = null
        llama = null
        modelName = null
        backendLabel = null
        visionOk = false
        gpuPriority = false
    }

    fun isReady(): Boolean = engine != null || llama != null

    fun requestCancel() {
        cancelFlag = true
    }

    private fun clearCache() {
        cache?.let { c -> runCatching { c.conv.close() } }
        cache = null
    }

    /**
     * Generate once. messages are in OpenAI style; system is extracted separately (LiteRT uses systemInstruction,
     * gguf has no system role, so it merges into the first user message).
     * Returns full answer; streaming fragments are passed via the [onDelta] callback (thinking content already stripped).
     */
    /**
     * Ajustes de muestreo por petición (los que manda un cliente OpenAI).
     * null = usar el valor por defecto de la app.
     */
    data class GenOptions(
        val topP: Float? = null,
        val topK: Int? = null,
        val minP: Float? = null,
        val seed: Int? = null,
        val stop: List<String> = emptyList(),
        val frequencyPenalty: Float? = null,
        val presencePenalty: Float? = null,
        val repeatPenalty: Float? = null,
        val cachePrompt: Boolean? = null,
        /** `n_probs` de llama.cpp: nº de alternativas por token (0/null = sin logprobs). */
        val nProbs: Int? = null,
        /** Muestreo por entropía ordenada: alternativa suave a top_p. */
        val typicalP: Float? = null,
        /** XTC: excluye tokens "aburridos" con probabilidad p (0 = off). */
        val xtcProbability: Float? = null,
        val xtcThreshold: Float? = null,
        /** DRY: penaliza repeticiones de secuencias largas. 0 = off. */
        val dryMultiplier: Float? = null,
        /** `logit_bias` de OpenAI tal cual ({"token_id": sesgo}) en JSON. */
        val logitBias: String? = null,
        val topNSigma: Float? = null,
        /** Imágenes de la última pregunta (visión, solo GGUF con mmproj). */
        val images: List<Imagen> = emptyList(),
        /** `reasoning_effort:"none"` (o `thinking:false`) apaga el razonamiento en LiteRT. */
        val thinking: Boolean? = null,
    )

    suspend fun generate(
        messages: List<Msg>,
        temperature: Float?,
        maxTokens: Int?,
        onDelta: (String) -> Unit,
        /** JSON Schema para decodificación restringida (solo GGUF llama.cpp). */
        jsonSchema: String? = null,
        opts: GenOptions = GenOptions(),
        /** Se invoca por cada token generado cuando el cliente pidió logprobs. */
        onLogprob: ((net.ladenthin.llama.value.TokenLogprob) -> Unit)? = null,
        /**
         * Texto de **respuesta** ya separado del razonamiento, con los logprobs del token que lo
         * produjo. Es lo que necesita un streaming con `logprobs`: las probabilidades tienen que
         * corresponderse con los deltas que recibe el cliente, no con los tokens del pensamiento.
         */
        onAnswerToken: ((String, List<net.ladenthin.llama.value.TokenLogprob>) -> Unit)? = null,
    ): String = lock.withLock {
        busy = true
        cancelFlag = false
        try {
            withContext(Dispatchers.IO) {
                val eng = engine
                if (eng != null) runLiteRt(eng, messages, temperature, maxTokens, opts, onDelta)
                else {
                    val lm = llama ?: throw IllegalStateException("未加载对话模型")
                    runGguf(lm, messages, temperature, maxTokens, onDelta, jsonSchema, opts,
                        onLogprob, onAnswerToken)
                }
            }
        } finally {
            busy = false
        }
    }

    /**
     * Motivo por el que termino la ultima generacion, en el vocabulario de OpenAI
     * ("stop" o "length"). Se reinicia en cada llamada a [generate].
     */
    @Volatile
    var stopReason: String = "stop"
        private set

    /**
     * Último fallo al pedir decodificación restringida (null si fue bien).
     * Se expone para que la API pueda avisar en vez de degradar en silencio.
     */
    @Volatile
    var constraintError: String? = null
        private set

    // ==================== Slots persistentes (KV en disco) ====================

    /** Directorio de estados de slot; null si no hay GGUF cargado. */
    @Volatile private var slotDir: File? = null

    /** Clave del estado: modelo + versión del motor. Otro modelo/versión no sirve. */
    @Volatile private var slotStamp: String? = null

    /** Sesiones cuyo KV ya se restauró en esta carga de modelo. */
    private val slotRestored = java.util.Collections.synchronizedSet(HashSet<Long>())

    /**
     * Conversación activa: de ella se restaura/guarda el KV. La fija la UI (MainActivity) y la
     * usan los dos caminos de generación, el chat de la UI y las peticiones de la API.
     */
    @Volatile var slotSessionId: Long? = null

    /**
     * Prepara el guardado de KV: el motor escribe en [dir] y sólo se aceptan estados de este
     * modelo y esta versión (el formato depende de `LLAMA_STATE_SEQ_VERSION`). Los estados de
     * otras versiones o modelos se borran: no cargarían y ocupan espacio.
     */
    fun attachSlotDir(dir: File, modelFileName: String) {
        slotDir = dir.apply { mkdirs() }
        slotStamp = modelFileName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(32) +
            "-v" + BuildConfig.VERSION_CODE
        synchronized(slotRestored) { slotRestored.clear() }
        val prefix = "chat-${slotStamp}-"
        runCatching {
            slotDir?.listFiles { f -> f.name.startsWith("chat-") && !f.name.startsWith(prefix) }
                ?.forEach { it.delete() }
        }
    }

    private fun slotName(sessionId: Long): String? = slotStamp?.let { "chat-$it-$sessionId.slot" }

    /**
     * Restaura el KV de la sesión si hay estado guardado, una sola vez por carga de modelo.
     * Nunca lanza: si el estado no carga (versión distinta o fichero roto) se descarta.
     */
    fun restoreSlotFor(sessionId: Long): Boolean {
        val lm = llama ?: return false
        val dir = slotDir ?: return false
        val name = slotName(sessionId) ?: return false
        if (synchronized(slotRestored) { sessionId in slotRestored }) return false
        val f = File(dir, name)
        if (!f.isFile) return false
        synchronized(slotRestored) { slotRestored.add(sessionId) }
        return runCatching {
            lm.restoreSlot(0, name)
            Log.i("YumenodeSlot", "KV restaurado (sesión $sessionId, ${f.length() / 1024} KB)")
            true
        }.getOrElse {
            Log.w("YumenodeSlot", "no se pudo restaurar $name: ${it.message}")
            f.delete()
            false
        }
    }

    /** Guarda el KV de la sesión. No espera a una generación en curso: se reintenta luego. */
    fun saveSlotFor(sessionId: Long): Boolean {
        val lm = llama ?: return false
        if (busy) return false
        val name = slotName(sessionId) ?: return false
        return runCatching {
            lm.saveSlot(0, name)
            Log.i("YumenodeSlot", "KV guardado (sesión $sessionId)")
            true
        }.getOrElse {
            Log.w("YumenodeSlot", "no se pudo guardar: ${it.message}")
            false
        }
    }

    /**
     * Obliga a restaurar de disco la próxima vez que se use esta sesión. Se llama al **volver**
     * a una conversación: el KV en memoria es el de la otra, y su estado está en el fichero.
     */
    fun invalidateSlotRestore(sessionId: Long) {
        synchronized(slotRestored) { slotRestored.remove(sessionId) }
    }

    /** Estado de una sesión eliminada: ya no sirve para nada. */
    fun dropSlotFor(sessionId: Long) {
        val dir = slotDir ?: return
        slotName(sessionId)?.let { File(dir, it).delete() }
    }

    /** true si el backend cargado admite decodificación restringida (GGUF). */
    fun supportsJsonSchema(): Boolean = llama != null

    /**
     * Rerank: ordena [documents] por relevancia respecto a [query]. Necesita un modelo cargado con
     * reranking activado (el cargador lo hace solo si el fichero parece un reranker).
     *
     * Devuelve pares (documento, puntuación) tal cual los da el motor; el orden de los índices lo
     * resuelve la capa de API.
     */
    suspend fun rerank(query: String, documents: List<String>): List<Pair<String, Float>> =
        withContext(Dispatchers.IO) {
            val lm = llama ?: throw IllegalStateException("No hay modelo GGUF cargado")
            if (documents.isEmpty()) return@withContext emptyList()
            // El binding devuelve su propio Pair (getKey/getValue); se normaliza a kotlin.Pair.
            lm.rerank(true, query, *documents.toTypedArray()).map { it.key to it.value }
        }

    /**
     * Tokeniza texto con el tokenizador **del modelo cargado**. No es decorativo: es la única forma
     * de saber cuántos tokens ocupa un prompt de verdad —la app estima con 4 caracteres por token,
     * que en español y en código se queda corto— y de depurar plantillas.
     */
    suspend fun tokenize(content: String, addSpecial: Boolean = true, withPieces: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val lm = llama ?: throw IllegalStateException("No hay modelo GGUF cargado")
            lm.handleTokenize(content, addSpecial, withPieces)
        }

    /** Devuelve el texto de una lista de ids. Inversa de [tokenize], para comprobar que cuadra. */
    suspend fun detokenize(tokens: IntArray): String = withContext(Dispatchers.IO) {
        val lm = llama ?: throw IllegalStateException("No hay modelo GGUF cargado")
        lm.handleDetokenize(*tokens)
    }

    /**
     * Infill (FIM): completa el hueco entre [prefix] y [suffix].
     *
     * Necesita un modelo con tokens de fill-in-the-middle (Qwen2.5-Coder, DeepSeek-Coder, CodeLlama,
     * StarCoder…). Con un modelo de chat normal el motor lo rechaza y se propaga el motivo: es más
     * útil decir «este modelo no sirve para FIM» que devolver texto inventado.
     */
    suspend fun infill(
        prefix: String,
        suffix: String,
        maxTokens: Int? = null,
        temperature: Float? = null,
        opts: GenOptions = GenOptions(),
    ): String = lock.withLock {
        val lm = llama ?: throw IllegalStateException("No hay modelo GGUF cargado")
        busy = true
        cancelFlag = false
        try {
            withContext(Dispatchers.IO) {
                val preset = ModelPresets.presetFor(modelName)
                val req = JSONObject()
                    .put("input_prefix", prefix)
                    .put("input_suffix", suffix)
                    .put("n_predict", maxTokens ?: 128)
                    .put("temperature", temperature ?: preset.temperature)
                    .put("top_k", opts.topK ?: preset.topK)
                    .put("top_p", opts.topP ?: preset.topP)
                if (opts.stop.isNotEmpty()) {
                    req.put("stop", JSONArray().apply { opts.stop.forEach { put(it) } })
                }
                val raw = lm.handleInfill(req.toString())
                JSONObject(raw).optString("content")
            }
        } finally {
            busy = false
        }
    }

    /**
     * Embeddings de una lista de textos (solo GGUF: el bind de llama.cpp expone
     * `LlamaModel.embed(Collection<String>)`).
     *
     * Lanza IllegalStateException si no hay modelo o si es LiteRT-LM.
     */
    suspend fun embedding(inputs: List<String>): List<FloatArray> = lock.withLock {
        val lm = llama ?: throw IllegalStateException(
            if (engine != null) "El modelo LiteRT-LM no expone embeddings; carga un .gguf"
            else "No hay modelo de chat cargado"
        )
        busy = true
        cancelFlag = false
        try {
            val raw = withContext(Dispatchers.IO) { lm.embed(inputs) }
            // Invariante de la API: vectores listos para similitud coseno. En el AAR 6.0.0
            // el backend ya normaliza (comprobado en dispositivo: norma 1.0 exacta incluso
            // con la normalización de la app desactivada), así que esto es idempotente y
            // sirve de red si una versión futura del bind dejara de hacerlo.
            raw.map(EmbeddingMath::l2Normalize)
        } finally {
            busy = false
        }
    }

    // ==================== LiteRT-LM path ====================

    private suspend fun runLiteRt(
        eng: Engine,
        messages: List<Msg>,
        temperature: Float?,
        maxTokens: Int?,
        opts: GenOptions,
        onDelta: (String) -> Unit,
    ): String {
        val sys = messages.filter { it.role == "system" }.joinToString("\n") { it.text }.trim()
        val turns = messages.filter { it.role != "system" && it.text.isNotEmpty() }
        require(turns.isNotEmpty()) { "请求里没有 user 消息" }
        val last = turns.last()
        val prior = turns.dropLast(1)

        // Los ajustes salen de la petición y del preset de la familia, no de constantes: antes el
        // camino de la API ignoraba top_k/top_p/seed y el razonamiento del modelo.
        val preset = ModelPresets.presetFor(modelName)
        val effTopK = opts.topK ?: preset.topK
        val effTopP = (opts.topP ?: preset.topP).toDouble()
        val effTemp = (temperature ?: preset.temperature).toDouble()
        val effSeed = opts.seed ?: (System.nanoTime() and 0x7FFFFFFF).toInt()
        val razona = opts.thinking ?: liteRtThinking
        val firma = "k=$effTopK|p=$effTopP|t=$effTemp|s=$effSeed|r=$razona|m=$maxTokens"
        val conv = cache?.takeIf { it.prior == prior && it.sys == sys && it.firma == firma }?.conv ?: run {
            clearCache()
            val initial = ArrayList<Message>()
            prior.forEach { m ->
                initial.add(if (m.role == "assistant") Message.model(m.text) else Message.user(m.text))
            }
            eng.createConversation(
                ConversationConfig(
                    systemInstruction = if (sys.isEmpty()) null else Contents.of(sys),
                    initialMessages = initial,
                    samplerConfig = SamplerConfig(
                        topK = effTopK,
                        topP = effTopP,
                        temperature = effTemp,
                        seed = effSeed,
                    ),
                    // Presupuesto -1 = sin límite (lo mismo que la UI cuando el ajuste es 0).
                    // Con 0 el motor cierra el razonamiento al instante y el modelo no escribe nada.
                    thinkingConfig = ThinkingConfig(
                        enableThinking = razona,
                        thinkingTokenBudget = if (razona) -1 else 0,
                    ),
                    maxOutputToken = maxTokens,
                )
            ).also { cache = Cached(prior, sys, firma, it) }
        }
        android.util.Log.i(
            "YumenodeSampling",
            "litert: top_k=$effTopK top_p=$effTopP temp=$effTemp seed=$effSeed thinking=$razona",
        )

        val sb = StringBuilder()
        // Aquí estaba el segundo cerrojo: la llamada volvía a forzar el razonamiento a false con
        // presupuesto 0, así que un modelo de razonamiento contestaba con el canal vacío.
        val flow: Flow<Message> = conv.sendMessageAsync(
            last.text,
            thinkingConfig = ThinkingConfig(
                enableThinking = razona,
                thinkingTokenBudget = if (razona) -1 else 0,
            ),
        )
        // El motor no acepta cadenas de parada: se cortan aquí, en el texto, y se detiene la
        // generación — es lo que promete la API cuando el cliente manda `stop`.
        val stops = opts.stop.filter { it.isNotEmpty() }
        var vistos = 0
        try {
            flow.collect { msg ->
                if (cancelFlag) throw InterruptedException("cancelled")
                // Diagnóstico: con modelos de razonamiento el texto puede no venir en `contents`.
                vistos++
                if (vistos <= 3) {
                    android.util.Log.d(
                        "YumenodeLiteRt",
                        "msg#$vistos partes=${msg.contents.contents.size} " +
                            "canales=${msg.channels.mapValues { it.value.length }} " +
                            "texto=${messageText(msg).length} tools=${msg.toolCalls.size}",
                    )
                }
                val delta = mergeStream(sb.toString(), messageText(msg))
                if (delta.length > sb.length) {
                    val previo = sb.length
                    var add = delta.substring(previo)
                    sb.setLength(0); sb.append(delta)
                    var corte = -1
                    for (st in stops) {
                        val i = delta.indexOf(st)
                        if (i in 0 until (if (corte < 0) delta.length else corte)) corte = i
                    }
                    if (corte >= 0) {
                        val hasta = corte.coerceAtLeast(previo)
                        add = delta.substring(previo, hasta)
                        sb.setLength(0); sb.append(delta.substring(0, corte))
                        if (add.isNotEmpty()) onDelta(add)
                        throw Cancelled
                    }
                    if (add.isNotEmpty()) onDelta(add)
                }
            }
        } catch (_: Cancelled) {
            // parada pedida por el cliente
        }
        android.util.Log.i(
            "YumenodeLiteRt",
            "fin: trozos=$vistos chars=${sb.length} maxOutput=$maxTokens",
        )
        return sb.toString()
    }

    // ==================== gguf (llama.cpp) path ====================

    /**
     * Historial tal y como lo ve el motor: la plantilla de chat sólo entiende user/assistant,
     * así que el mensaje de sistema se fusiona con el primer turno de usuario.
     */
    internal fun buildMsgs(messages: List<Msg>): List<LlamaPair<String, String>> {
        val sys = messages.filter { it.role == "system" }.joinToString("\n") { it.text }.trim()
        val turns = messages.filter { it.role != "system" && it.text.isNotEmpty() }
        require(turns.isNotEmpty()) { "请求里没有 user 消息" }
        val msgs = ArrayList<LlamaPair<String, String>>()
        turns.forEachIndexed { i, m ->
            val role = if (m.role == "assistant") "assistant" else "user"
            var text = m.text
            if (i == 0 && sys.isNotEmpty()) text = "$sys\n\n$text"
            msgs.add(LlamaPair(role, text))
        }
        return msgs
    }

    /** Turno generado con las herramientas del propio modelo. */
    data class NativeTurn(val content: String, val calls: List<NativeToolCall>, val finish: String?)

    /**
     * Generación con herramientas en formato OAI usando la **plantilla del modelo** (requiere
     * `enableJinja` al cargar). A diferencia del sobre JSON que arma `ToolCalling`, aquí el nombre
     * y los argumentos los produce el parser de herramientas de llama.cpp.
     *
     * Lanza si el backend no soporta herramientas: el llamante decide el respaldo (el sobre).
     */
    suspend fun runNativeTools(
        messagesJson: String,
        toolsJson: String,
        toolChoice: String?,
        temperature: Float?,
        maxTokens: Int?,
        opts: GenOptions = GenOptions(),
    ): NativeTurn = lock.withLock {
        val lm = llama ?: throw IllegalStateException("No hay modelo GGUF cargado")
        slotSessionId?.let { restoreSlotFor(it) }
        // Preset de la familia cargada: rellena lo que el cliente no pida.
        val preset = ModelPresets.presetFor(modelName)
        val effTemp = temperature ?: preset.temperature
        val effTopP = opts.topP ?: preset.topP
        val effTopK = opts.topK ?: preset.topK
        var params = InferenceParameters.empty()
            .withMessagesJson(messagesJson)
            .withCachePrompt(opts.cachePrompt ?: true)
            .withSlotId(0)
            .withNPredict(maxTokens ?: 1024)
            .withTemperature(effTemp)
            .withTopK(effTopK)
            .withTopP(effTopP)
            .withRepeatPenalty(opts.repeatPenalty ?: preset.repeatPenalty)
            .withSeed(opts.seed ?: (System.nanoTime() and 0x7FFFFFFF).toInt())
            .withToolsJson(toolsJson)
        toolChoice?.let { params = params.withToolChoice(it) }
        (opts.minP ?: preset.minP).takeIf { it > 0f }?.let { params = params.withMinP(it) }
        opts.frequencyPenalty?.let { params = params.withFrequencyPenalty(it) }
        opts.presencePenalty?.let { params = params.withPresencePenalty(it) }
        if (opts.stop.isNotEmpty()) params = params.withStopStrings(*opts.stop.toTypedArray())
        // Los mismos samplers y sesgos que el camino normal: una petición con herramientas no debe
        // ignorar `logit_bias` ni DRY.
        (opts.typicalP ?: preset.typicalP)?.let { params = params.withTypicalP(it) }
        opts.xtcProbability?.let { params = params.withXtcProbability(it) }
        opts.xtcThreshold?.let { params = params.withXtcThreshold(it) }
        (opts.dryMultiplier ?: preset.dryMultiplier).takeIf { it > 0f }
            ?.let { params = params.withDryMultiplier(it) }
        opts.topNSigma?.let { params = params.withTopNSigma(it) }
        opts.logitBias?.let { params = params.withLogitBiasJson(it) }
        busy = true
        cancelFlag = false
        if (gpuPriority) Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        stopReason = "stop"
        val acc = ToolStreamAccumulator()
        try {
            withContext(Dispatchers.IO) {
                lm.streamChatCompletion(params) { chunk ->
                    if (cancelFlag) throw Cancelled
                    acc.feed(chunk)
                }
            }
        } catch (_: Cancelled) {
            // detenido por el usuario: se devuelve lo que haya
        } finally {
            busy = false
        }
        val calls = acc.calls()
        stopReason = when {
            calls.isNotEmpty() -> "tool_calls"
            acc.finishReason == "length" -> "length"
            else -> "stop"
        }
        NativeTurn(acc.content.toString(), calls, acc.finishReason)
    }

    /** Conteo exacto con el tokenizador del modelo; null si no hay GGUF o el binding falla. */
    fun countTokens(text: String): Int? {
        val lm = llama ?: return null
        if (text.isEmpty()) return 0
        return TokenCounts.fromTokenizeJson(runCatching { lm.handleTokenize(text, false, false) }.getOrNull())
    }

    /** Cifras de una respuesta: tokens de prompt (con plantilla) y de la respuesta. */
    data class Usage(val prompt: Int, val completion: Int)

    /**
     * Uso real de una generación de chat. El prompt se cuenta **ya renderizado con la plantilla
     * del modelo** (no la suma de los mensajes), y la respuesta con el mismo tokenizador.
     * Devuelve null si no hay GGUF cargado o si el conteo no es posible: el llamante decide
     * entonces si cae a la heurística.
     */
    fun usageOf(messages: List<Msg>, answer: String): Usage? {
        val lm = llama ?: return null
        return runCatching {
            val msgs = buildMsgs(messages)
            val prompt = runCatching {
                lm.applyTemplate(InferenceParameters.empty().withMessages(null, msgs))
            }.getOrNull()?.let { countTokens(it) }
                // Sin plantilla aplicable: suma de los mensajes + 4 tokens de marcas por turno.
                ?: (msgs.sumOf { countTokens(it.value) ?: 0 } + msgs.size * 4)
            Usage(prompt, countTokens(answer) ?: 0)
        }.getOrNull()
    }

    /** Uso de una petición sin plantilla (prompt crudo) — /v1/completions. */
    fun usageOfPrompt(prompt: String, answer: String): Usage? {
        if (llama == null) return null
        val pc = countTokens(prompt) ?: return null
        return Usage(pc, countTokens(answer) ?: 0)
    }

    /** Metadatos del GGUF cargado: los que publica `/props` y `/api/show`. */
    data class ModelMetaInfo(
        val architecture: String?,
        val name: String?,
        val nCtxTrain: Int,
        val nEmbd: Int,
        val nVocab: Int,
        val nParams: Long,
        val sizeBytes: Long,
        val ftype: String?,
        val chatTemplate: String?,
        val vision: Boolean,
    )

    /** Metadatos del modelo cargado, o null si no hay GGUF (LiteRT no los expone así). */
    fun metaInfo(): ModelMetaInfo? = llama?.let { lm ->
        runCatching {
            val m = lm.modelMeta
            ModelMetaInfo(
                architecture = m.architecture,
                name = m.modelName,
                nCtxTrain = m.nCtxTrain,
                nEmbd = m.nEmbd,
                nVocab = m.nVocab,
                nParams = m.nParams,
                sizeBytes = m.size,
                ftype = m.ftype,
                // La plantilla puede ser enorme o fallar al materializarse: nunca debe tumbar /props.
                chatTemplate = runCatching { m.chatTemplate }.getOrNull(),
                vision = m.supportsVision(),
            )
        }.getOrNull()
    }

    /** JSON de métricas del servidor embebido (timings, slots, caché de prompt) o null. */
    fun metricsJson(): String? = llama?.let { runCatching { it.metrics }.getOrNull() }

    private fun runGguf(
        lm: LlamaModel,
        messages: List<Msg>,
        temperature: Float?,
        maxTokens: Int?,
        onDelta: (String) -> Unit,
        jsonSchema: String? = null,
        opts: GenOptions = GenOptions(),
        /** Se invoca por cada token generado cuando el cliente pidió logprobs. */
        onLogprob: ((net.ladenthin.llama.value.TokenLogprob) -> Unit)? = null,
        onAnswerToken: ((String, List<net.ladenthin.llama.value.TokenLogprob>) -> Unit)? = null,
    ): String {
        // Estado persistido de la conversación: se restaura una vez por carga de modelo, de modo
        // que ni la UI ni la API vuelven a procesar el historial completo tras reiniciar.
        slotSessionId?.let { restoreSlotFor(it) }
        val msgs = buildMsgs(messages)
        // Mismo historial en formato OAI: lo necesita el camino chat del binding.
        val messagesJson = JSONArray().apply {
            msgs.forEach { m ->
                put(JSONObject().put("role", m.key).put("content", m.value))
            }
        }.toString()
        // Ojo: los withXxx devuelven una COPIA; descartar el valor no aplica nada.
        // Preset de la familia cargada: rellena lo que el cliente no pida.
        val preset = ModelPresets.presetFor(modelName)
        val effTemp = temperature ?: preset.temperature
        val effTopP = opts.topP ?: preset.topP
        val effTopK = opts.topK ?: preset.topK
        val effDry = opts.dryMultiplier ?: preset.dryMultiplier
        // Diagnóstico sin contenido del usuario: qué muestreo se aplicó de verdad.
        android.util.Log.d("YumenodeSampling",
            "${preset.family}: temp=$effTemp top_p=$effTopP top_k=$effTopK dry=$effDry")
        // Ojo: los withXxx devuelven una COPIA; descartar el valor no aplica nada.
        var params = InferenceParameters.empty()
            .withMessages(null, msgs)
            // cache_prompt + fixed slot: client resends history prefix each round, llama.cpp reuses it, no repeat prefill
            .withCachePrompt(opts.cachePrompt ?: true)
            .withSlotId(0)
            .withNPredict(maxTokens ?: 1024)
            .withTemperature(temperature ?: preset.temperature)
            .withTopK(opts.topK ?: preset.topK)
            .withTopP(opts.topP ?: preset.topP)
            .withRepeatPenalty(opts.repeatPenalty ?: preset.repeatPenalty)
            .withSeed(opts.seed ?: (System.nanoTime() and 0x7FFFFFFF).toInt())
        // Penalizaciones y topes opcionales: solo se fijan si el cliente los pide.
        (opts.minP ?: preset.minP).takeIf { it > 0f }?.let { params = params.withMinP(it) }
        opts.frequencyPenalty?.let { params = params.withFrequencyPenalty(it) }
        opts.presencePenalty?.let { params = params.withPresencePenalty(it) }
        if (opts.stop.isNotEmpty()) params = params.withStopStrings(*opts.stop.toTypedArray())
        // n_probs > 0 → llama.cpp devuelve, por token, el logprob elegido y sus alternativas.
        opts.nProbs?.takeIf { it > 0 }?.let { params = params.withNProbs(it) }
        // Samplers y sesgos: mismo aviso que arriba, cada withXxx devuelve una copia.
        (opts.typicalP ?: preset.typicalP)?.let { params = params.withTypicalP(it) }
        opts.xtcProbability?.let { params = params.withXtcProbability(it) }
        opts.xtcThreshold?.let { params = params.withXtcThreshold(it) }
        // DRY encendido por defecto: el cliente lo apaga con `dry_multiplier: 0`.
        (opts.dryMultiplier ?: preset.dryMultiplier).takeIf { it > 0f }
            ?.let { params = params.withDryMultiplier(it) }
        opts.topNSigma?.let { params = params.withTopNSigma(it) }
        opts.logitBias?.let { params = params.withLogitBiasJson(it) }
        // Visión: la **última pregunta** pasa a multimodal (texto + imágenes); el resto del historial
        // sigue en texto, que es lo que espera la plantilla del modelo.
        val imagenes = opts.images
        if (imagenes.isNotEmpty()) {
            val ultimoUsuario = msgs.indexOfLast { it.key == "user" }
            val chat = msgs.mapIndexed { i, m ->
                if (i == ultimoUsuario) {
                    val partes = ArrayList<ContentPart>()
                    if (m.value.isNotEmpty()) partes.add(ContentPart.text(m.value))
                    imagenes.forEach { partes.add(ContentPart.imageBytes(it.bytes, it.mime)) }
                    ChatMessage.userMultimodal(*partes.toTypedArray())
                } else {
                    ChatMessage(m.key, m.value)
                }
            }
            params = params.withMessages(chat)
            android.util.Log.i("YumenodeVision", "multimodal: ${imagenes.size} imagen(es), msgs=${chat.size}")
        }

        // Decodificación restringida REAL. El campo que el binding entiende es
        // `json_schema` (lo convierte el propio motor a GBNF): el constructor de
        // peticiones nativo no conoce `grammar` y lo descarta sin error, así que
        // `withGrammar(LlamaModel.jsonSchemaToGrammar(...))` no restringía nada
        // (verificado en dispositivo: enum/pattern/min-max se salían del schema).
        if (!jsonSchema.isNullOrBlank()) {
            runCatching { params.withJsonSchema(jsonSchema) }
                .onFailure {
                    constraintError = it.message ?: it.javaClass.simpleName
                    // Si el schema no se puede convertir, la petición sale SIN restricción:
                    // eso hay que verlo en logcat, no descubrirlo por la calidad de la salida.
                    Log.w("YumenodeGrammar", "json_schema rechazado: $constraintError\n$jsonSchema")
                }
        }

        val sb = StringBuilder()
        // gguf thinking content is mixed into the main stream; use the same state machine as the UI to split, only pass main text to client
        // Lo que el splitter emite como respuesta en cada feed: sirve para emparejar el texto con
        // los logprobs del token que lo produjo.
        val emitidoAhora = StringBuilder()
        val splitter = ReasoningSplitter(
            onThought = {},
            onAnswer = { d ->
                if (d.isNotEmpty()) {
                    sb.append(d)
                    emitidoAhora.append(d)
                    onDelta(d)
                }
            },
        )
        // Priority GPU: boost thread priority on inference (only when premium+enabled)
        if (gpuPriority) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        }
        stopReason = "stop"
        val constrained = !jsonSchema.isNullOrBlank()
        if (constrained) {
            // `generateChat` va por el endpoint /completion, que DESCARTA los campos de chat
            // (response_format / json_schema / tools) sin avisar. El camino OAI
            // (`streamChatCompletion`) es el que los aplica: el servidor embebido convierte
            // el schema en gramática y restringe la decodificación.
            try {
                streamChatConstrained(lm, params, splitter, messagesJson, jsonSchema!!)
            } catch (e: Cancelled) {
                // El usuario pulsó detener: el stream nativo ya se canceló.
            } catch (e: Throwable) {
                // Degradar a texto libre sólo si el camino OAI falla de verdad; se deja rastro.
                constraintError = e.message ?: e.javaClass.simpleName
                Log.w("YumenodeGrammar", "camino restringido falló, se sigue sin restricción", e)
                runUnconstrained(lm, params, splitter, onLogprob, emitidoAhora, onAnswerToken)
            }
        } else {
            runUnconstrained(lm, params, splitter, onLogprob, emitidoAhora, onAnswerToken)
        }
        splitter.finish()
        return sb.toString()
    }

    /** Generación normal: texto crudo del endpoint de completion. */
    private fun runUnconstrained(
        lm: LlamaModel,
        params: InferenceParameters,
        splitter: ReasoningSplitter,
        onLogprob: ((net.ladenthin.llama.value.TokenLogprob) -> Unit)? = null,
        emitidoAhora: StringBuilder? = null,
        onAnswerToken: ((String, List<net.ladenthin.llama.value.TokenLogprob>) -> Unit)? = null,
    ) {
        val it = lm.generateChat(params).iterator()
        try {
            while (it.hasNext()) {
                if (cancelFlag) break
                val piece = it.next()
                if (onLogprob != null) piece.logprobs.forEach(onLogprob)
                if (piece.text.isNotEmpty()) {
                    emitidoAhora?.setLength(0)
                    splitter.feed(piece.text)
                    // Texto de respuesta de ESTE token, con sus probabilidades: el razonamiento se
                    // queda fuera, así que los deltas del cliente y los logprobs se corresponden.
                    val salida = emitidoAhora?.toString().orEmpty()
                    if (onAnswerToken != null && salida.isNotEmpty()) onAnswerToken(salida, piece.logprobs)
                }
                // llama.cpp dice por que termino: se traduce al contrato OpenAI
                // ("length" cuando se agoto max_tokens, "stop" en el resto).
                if (piece.stop) {
                    stopReason = if (piece.stopReason == StopReason.MAX_TOKENS) "length" else "stop"
                }
            }
        } finally {
            runCatching { it.close() }
        }
    }

    /**
     * Generación con decodificación restringida por el JSON Schema de la petición.
     * Los chunks del camino OAI llegan ya formateados; de cada uno tomamos el delta de
     * texto y el `finish_reason` final. El contenido de razonamiento (`reasoning_content`)
     * se ignora a propósito: con gramática el modelo no puede divagar fuera del JSON.
     */
    private fun streamChatConstrained(
        lm: LlamaModel,
        params: InferenceParameters,
        splitter: ReasoningSplitter,
        messagesJson: String,
        schema: String,
    ) {
        var finish: String? = null
        // El parser del servidor lee `response_format.json_schema.schema`; el campo suelto
        // `json_schema` también vale, así que se mandan los dos (sin `grammar`, que junto a
        // `json_schema` hace que la petición se rechace).
        val responseFormat = runCatching {
            JSONObject().put("type", "json_schema")
                .put("json_schema", JSONObject().put("name", "yumenode").put("schema", JSONObject(schema)))
                .toString()
        }.getOrNull()
        val body = params.withMessagesJson(messagesJson)
            .let { p -> responseFormat?.let { p.withResponseFormat(it) } ?: p }
        // No se vuelca el cuerpo: lleva el prompt del usuario. Sólo el tamaño del schema.
        Log.d("YumenodeGrammar", "restricción activa (schema ${schema.length} B)")
        lm.streamChatCompletion(body) { chunk ->
            if (cancelFlag) throw Cancelled
            runCatching {
                val choice = JSONObject(chunk).optJSONArray("choices")?.optJSONObject(0) ?: return@runCatching
                val text = choice.optJSONObject("delta")?.optString("content").orEmpty()
                if (text.isNotEmpty() && text != "null") splitter.feed(text)
                val fr = choice.optString("finish_reason")
                if (fr.isNotEmpty() && fr != "null") finish = fr
            }
        }
        if (cancelFlag) return
        finish?.let { stopReason = if (it == "length") "length" else "stop" }
    }

    /** Señal interna para cortar el stream nativo cuando el usuario pulsa detener. */
    private object Cancelled : RuntimeException("cancelado")

    // ==================== Two small utilities shared with UI ====================

    /** Extracts text from one LiteRT message */
    fun messageText(m: Message): String =
        m.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }

    /**
     /** Compatible with LiteRT stream fragment semantics (incremental / cumulative snapshot), avoiding
      * "Hello, how can I help you?" being repeatedly appended:
      *   - Identical to accumulated → discard;
      *   - New fragment starts with accumulated → full snapshot, replace;
      *   - Accumulated ends with new fragment → tail duplicate, discard;
      *   - Otherwise → append. */
     */
    fun mergeStream(cur: String, delta: String): String {
        if (cur.isEmpty() || delta.isEmpty()) return cur + delta
        if (delta == cur) return cur
        if (delta.startsWith(cur)) return delta
        if (cur.endsWith(delta)) return cur
        val t = delta.trim()
        if (t.isNotEmpty() && cur.endsWith(t)) return cur
        return cur + delta
    }
}
