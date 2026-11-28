// Yumenode AI · (c) 2026 visitor257 · MIT License
package com.yumenode.ai

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EngineConfig
import net.ladenthin.llama.args.CacheType
import net.ladenthin.llama.args.FlashAttn
import net.ladenthin.llama.args.PoolingType
import net.ladenthin.llama.parameters.ModelParameters
import java.io.File

/**
 * Construcción de los parámetros de carga de modelos, separada de la UI.
 *
 * Antes vivía dentro de `MainActivity.toggleLoad` mezclada con el estado de la
 * pantalla; aquí son funciones puras: mismas entradas → misma configuración.
 */
internal object ModelLoadSpecs {

    /**
     * Parámetros de llama.cpp para un `.gguf`.
     *
     * Un solo slot con `cache_prompt`: el prefijo KV de la conversación se
     * reutiliza y los turnos largos solo calculan los tokens nuevos.
     *
     * @param gpuLayers cuántas capas se descargan a la GPU. 0 = solo CPU;
     *   -1 = todas (lo que usa llama.cpp para "gpu layers = all"). Si el
     *   binario no trae backend Vulkan, ggml lo ignora y sigue en CPU.
     * @param cacheTypeK cuantización del cache K (F16 = sin cuantizar).
     * @param cacheTypeV cuantización del cache V.
     * @param embeddings true = modo embeddings (sin KV cache, pooling OAI-compatible).
     * @param poolingType tipo de pooling ("mean", "cls", "last") — solo usado si embeddings=true.
     * @param loraPath ruta a un .gguf LoRA, o null.
     * @param loraScale factor de escala (alpha) para el LoRA.
     */
    fun llamaParams(
        path: String,
        ctxSize: Int,
        maxOut: Int,
        threads: Int,
        mmprojPath: String?,
        gpuLayers: Int = 0,
        cacheTypeK: CacheType = CacheType.Q8_0,
        cacheTypeV: CacheType = CacheType.Q8_0,
        embeddings: Boolean = false,
        poolingType: String = "mean",
        loraPath: String? = null,
        loraScale: Float = 1.0f,
        slotSavePath: String? = null,
        jinja: Boolean = true,
        /** GGUF «draft» para decodificación especulativa (misma familia y tokenizador). */
        draftPath: String? = null,
        draftMax: Int = 4,
        draftMin: Int = 0,
    ): ModelParameters {
        val params = ModelParameters()
            .setModel(path)
            .setCtxSize(ctxSize)
            .setPredict(maxOut)
            .setThreads(threads)
            .setThreadsBatch(threads)
            .setBatchSize(512)
            .setParallel(1)
            .setKeep(64)
            .setGpuLayers(gpuLayers)
            // FlashAttention acelera prefill y decode; el pipeline de draw ya
            // lo usa con ganancia medida de ~28% por paso.
            // API 6.0.0: setFlashAttn(FlashAttn.ON) — antes era enableFlashAttn().
            .setFlashAttn(FlashAttn.ON)
            // Cuantizar el cache K/V: en F16 ocupa el doble de RAM que en
            // Q8_0 y no se nota en la calidad. Con contexto largo (32k) la
            // diferencia es de gigas: es lo que permite que un modelo grande
            // quepa en un movil.
            .setCacheTypeK(cacheTypeK)
            .setCacheTypeV(cacheTypeV)
        // Embeddings: llama.cpp desactiva la atención causal y el KV cache en
        // este modo, por eso es opt-in (solo si vas a usar /v1/embeddings).
        if (embeddings) {
            // llama.cpp exige un pooling OAI-compatible: con NONE (el default)
            // /v1/embeddings falla con "Pooling type 'none' is not OAI compatible".
            params.enableEmbedding()
            when (poolingType.lowercase()) {
                "cls" -> params.setPoolingType(PoolingType.CLS)
                "last" -> params.setPoolingType(PoolingType.LAST)
                else -> params.setPoolingType(PoolingType.MEAN)
            }
            // La normalización L2 no existe en ModelParameters 6.0.0: el backend del AAR
            // ya devuelve vectores normalizados y ChatCore.embedding() lo reafirma.
        }
        // LoRA adapter: merge at load time via addLoraScaledAdapter (path, scale).
        loraPath?.let { if (File(it).isFile) params.addLoraScaledAdapter(it, loraScale) }
        // Herramientas nativas: el servidor embebido exige el motor de plantillas jinja para
        // aceptar `tools` (si no, rechaza la petición con "requires --jinja flag").
        if (jinja) params.enableJinja()
        // Reranker: llama.cpp exige activarlo al cargar; se detecta por el nombre del fichero, que
        // es lo único que sabemos sin abrir metadatos («bge-reranker…», «…-rerank.gguf»).
        val fileName = File(path).name.lowercase()
        if (fileName.contains("rerank")) params.enableReranking()
        // Decodificación especulativa: si hay un draft emparejado, se usa.
        draftPath?.let { d ->
            if (File(d).isFile) {
                params.setModelDraft(d)
                params.setDraftMax(draftMax)
                params.setDraftMin(draftMin)
            }
        }
        // Slots: directorio donde guardar/restaurar el estado del KV (reanudar sin re-prefill).
        slotSavePath?.let { params.setSlotSavePath(it) }
        // Multimodal: sin el proyector de visión el gguf no acepta imágenes.
        mmprojPath?.let { if (File(it).isFile) params.setMmproj(it) }
        return params
    }

    /**
     * Configuración de LiteRT-LM.
     *
     * `visionBackend` debe pasarse explícitamente cuando el modelo es
     * multimodal: el default (null) deja el executor de visión sin crear y el
     * primer envío de imagen falla.
     */
    fun engineConfig(
        path: String,
        maxTokens: Int,
        gpuWanted: Boolean,
        visionOk: Boolean,
        maxImages: Int,
        cacheDir: String,
    ): EngineConfig = EngineConfig(
        modelPath = path,
        maxNumTokens = maxTokens,
        backend = backendFor(gpuWanted),
        visionBackend = if (visionOk) backendFor(gpuWanted) else null,
        maxNumImages = if (visionOk) maxImages else null,
        cacheDir = cacheDir,
    )

    /** Configuración equivalente forzada a CPU (fallback cuando la GPU falla). */
    fun cpuEngineConfig(
        path: String,
        maxTokens: Int,
        visionOk: Boolean,
        maxImages: Int,
        cacheDir: String,
    ): EngineConfig = engineConfig(
        path = path,
        maxTokens = maxTokens,
        gpuWanted = false,
        visionOk = visionOk,
        maxImages = maxImages,
        cacheDir = cacheDir,
    )

    private fun backendFor(gpu: Boolean) = if (gpu) Backend.GPU() else Backend.CPU()
}
