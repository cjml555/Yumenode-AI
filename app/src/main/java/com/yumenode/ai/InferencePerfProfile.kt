// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

/**
 * Perfil de inferencia puro (decisiones sin estado, sin UI, sin prefs).
 *
 * Contiene el núcleo lógico de qué backend usar, cuántas capas enviar, si
 * realmente queda corriendo en GPU y si hay que avisar al usuario de un
 * fallback (GPU -> CPU). Mover aquí todas las decisiones puras elimina la
 * dispersión y facilita el seguimiento de la lógica.
 */
internal object InferencePerfProfile {

    /** Nombres de backend que el spinner de la página Modelos ofrece. */
    const val BACKEND_GPU = "GPU"
    const val BACKEND_CPU = "CPU"

    /** llama.cpp usa -1 para "todas las capas a la GPU". */
    const val GPU_LAYERS_ALL = -1

    /** ¿El archivo es un GGUF (llama.cpp) o un LiteRT-LM (.litertlm)? */
    fun isGguf(path: String): Boolean = path.endsWith(".gguf", ignoreCase = true)

    // ---- Memoria: cuánto ocupa de verdad cada motor, medido en el Edge 50 Fusion ----
    // LiteRT mete los pesos en memoria además de los búferes del delegado: un 4B de 2,17 GB dejó
    // 3,9 GB de PSS en CPU y mató el proceso del sistema en GPU. GGUF va por mmap y ocupa menos.
    // 2,2 no bastó: el 4B (2,17 GB) murió con 4,5 GB libres. Con 3,0 el 4B queda fuera de la GPU en
    // este equipo y el 0,6B sigue entrando, que es exactamente lo que dice la medida.
    const val LITERT_GPU_FACTOR = 3.0
    const val LITERT_CPU_FACTOR = 1.9
    const val GGUF_FACTOR = 1.3

    /** Margen que se deja libre para el sistema: sin él, el motor entra y el LMK se lleva la app. */
    const val MEMORY_RESERVE_BYTES = 512L * 1024 * 1024

    /**
     * ¿Cabe un modelo del tamaño [modelBytes] con [availableBytes] disponibles (`MemAvailable`)?
     *
     * Sin datos (0) no se bloquea: es preferible intentar la carga a negarla por no poder leer
     * `/proc/meminfo`.
     */
    fun fitsInMemory(
        modelBytes: Long,
        availableBytes: Long,
        isGguf: Boolean,
        onGpu: Boolean,
    ): Boolean {
        if (modelBytes <= 0L || availableBytes <= 0L) return true
        val factor = when {
            isGguf -> GGUF_FACTOR
            onGpu -> LITERT_GPU_FACTOR
            else -> LITERT_CPU_FACTOR
        }
        return availableBytes >= (modelBytes * factor).toLong() + MEMORY_RESERVE_BYTES
    }

    /** ¿El usuario pidió el backend GPU? */
    fun wantsGpu(backendName: String): Boolean = backendName == BACKEND_GPU

    /**
     * Capas a enviarle a llama.cpp.
     * -1 = todas las capas; 0 = solo CPU.
     */
    fun gpuLayers(backendName: String, gpuAllowed: Boolean): Int =
        if (wantsGpu(backendName) && gpuAllowed) GPU_LAYERS_ALL else 0

    /**
     * ¿El modelo realmente quedó corriendo en GPU?
     * Solo verdadero si: (a) el usuario pidió GPU, (b) el binario incluye Vulkan,
     * (c) la via experimental esta habilitada.
     */
    fun actuallyOnGpu(
        backendName: String,
        vulkanBuiltIn: Boolean,
        gpuAllowed: Boolean,
    ): Boolean = wantsGpu(backendName) && vulkanBuiltIn && gpuAllowed

    /**
     * ¿Hay que avisar al usuario de que pidió GPU pero obtuvo CPU?
     * Casos con aviso:
     *   - el build no trae Vulkan;
     *   - la via experimental esta deshabilitada;
     *   - el usuario pidió GPU.
     */
    fun shouldWarnGpuFallback(
        backendName: String,
        vulkanBuiltIn: Boolean,
        gpuAllowed: Boolean,
    ): Boolean = wantsGpu(backendName) && (!vulkanBuiltIn || !gpuAllowed)

    /**
     * Nombre del modelo para registros/logs: el archivo sin la ruta.
     */
    fun modelName(path: String): String = path.substringAfterLast('/')
}