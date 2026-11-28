package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Characterization tests for ModelLoadDecision — pin the decision layer of
 * toggleLoad() exactly as it behaved before the extraction, so a refactor that
 * changes which backend wins, how many layers llama.cpp gets, or when the
 * "GPU unavailable" toast fires fails here.
 */
class ModelLoadDecisionTest {

    // ── isGguf: file extension decides the backend path ─────────────────────
    @Test fun gguf_lowercase_is_gguf() =
        assertTrue(ModelLoadDecision.isGguf("/models/llama-3.2-3b.gguf"))

    @Test fun gguf_uppercase_is_gguf() =
        assertTrue(ModelLoadDecision.isGguf("/models/MODEL.GGUF"))

    @Test fun litertlm_is_not_gguf() =
        assertFalse(ModelLoadDecision.isGguf("/models/gemma-3n.litertlm"))

    @Test fun extension_must_be_at_the_end() =
        assertFalse(ModelLoadDecision.isGguf("/models/model.gguf.tmp"))

    // ── wantsGpu / gpuLayers ────────────────────────────────────────────────
    @Test fun gpu_backend_is_wanted() =
        assertTrue(ModelLoadDecision.wantsGpu("GPU"))

    @Test fun cpu_backend_is_not_wanted() =
        assertFalse(ModelLoadDecision.wantsGpu("CPU"))

    @Test fun unknown_backend_is_not_gpu() =
        assertFalse(ModelLoadDecision.wantsGpu("NNAPI"))

    @Test fun gpu_backend_means_all_layers() =
        assertEquals(GpuSupport.GPU_LAYERS_ALL, ModelLoadDecision.gpuLayers("GPU", gpuAllowed = true))

    @Test fun cpu_backend_means_zero_layers() =
        assertEquals(0, ModelLoadDecision.gpuLayers("CPU", gpuAllowed = true))

    // ── La via experimental: sin ella, pedir GPU no mete capas en la GPU ───
    // Un SIGSEGV del driver no se puede catchar: pedir capas en la GPU sin
    // estar verificado mataria la app. Por eso el flag va implicito.
    @Test fun without_the_experimental_flag_gpu_means_zero_layers() =
        assertEquals(0, ModelLoadDecision.gpuLayers("GPU", gpuAllowed = false))

    // La via experimental ahora lee el setting (KEY_GPU_EXPERIMENTAL, default
    // OFF): ver GpuTrialFlagTest para gpuAllowed desde prefs. Aqui el
    // parametro se pasa explicito, sin default.
    @Test fun gpu_layers_with_setting_off_is_zero() =
        assertEquals(0, ModelLoadDecision.gpuLayers("GPU", gpuAllowed = false))

    @Test fun gpu_layers_with_setting_on_is_all() =
        assertEquals(GpuSupport.GPU_LAYERS_ALL, ModelLoadDecision.gpuLayers("GPU", gpuAllowed = true))

    // ── actuallyOnGpu: pedir GPU no basta, el build debe traer Vulkan ──────
    @Test fun on_gpu_only_when_requested_and_vulkan_present() =
        assertTrue(ModelLoadDecision.actuallyOnGpu("GPU", vulkanBuiltIn = true, gpuAllowed = true))

    @Test fun requested_gpu_but_no_vulkan_is_cpu_at_runtime() =
        assertFalse(ModelLoadDecision.actuallyOnGpu("GPU", vulkanBuiltIn = false, gpuAllowed = true))

    @Test fun vulkan_present_but_cpu_requested_is_not_on_gpu() =
        assertFalse(ModelLoadDecision.actuallyOnGpu("CPU", vulkanBuiltIn = true, gpuAllowed = true))

    @Test fun vulkan_present_but_experimental_off_is_not_on_gpu() =
        assertFalse(ModelLoadDecision.actuallyOnGpu("GPU", vulkanBuiltIn = true, gpuAllowed = false))

    // ── shouldWarnGpuFallback: solo avisa si pidió GPU y no lo consiguió ────
    @Test fun warns_when_gpu_requested_but_vulkan_missing() =
        assertTrue(ModelLoadDecision.shouldWarnGpuFallback("GPU", vulkanBuiltIn = false, gpuAllowed = true))

    @Test fun does_not_warn_when_gpu_worked() =
        assertFalse(ModelLoadDecision.shouldWarnGpuFallback("GPU", vulkanBuiltIn = true, gpuAllowed = true))

    @Test fun does_not_warn_on_cpu_backend() =
        assertFalse(ModelLoadDecision.shouldWarnGpuFallback("CPU", vulkanBuiltIn = false, gpuAllowed = true))

    @Test fun warns_when_gpu_requested_but_experimental_is_off() =
        assertTrue(ModelLoadDecision.shouldWarnGpuFallback("GPU", vulkanBuiltIn = true, gpuAllowed = false))

    // ── modelName: etiqueta sin ruta ───────────────────────────────────────
    @Test fun model_name_drops_directory() =
        assertEquals("model.gguf", ModelLoadDecision.modelName("/home/user/models/model.gguf"))

    @Test fun model_name_of_bare_file() =
        assertEquals("model.gguf", ModelLoadDecision.modelName("model.gguf"))

    // ---- guardián de memoria (factores medidos en el Edge 50 Fusion, 8 GB) ----

    private val GB = 1024L * 1024 * 1024

    @Test
    fun un_4b_no_cabe_en_gpu_con_4_5_gb_libres() {
        // Medido: 2,17 GB en GPU mataron el proceso con ~4,5 GB disponibles.
        assertFalse(ModelLoadDecision.fitsInMemory((2.17 * GB).toLong(), (4.5 * GB).toLong(), isGguf = false, onGpu = true))
    }

    @Test
    fun el_mismo_4b_si_cabe_en_cpu() {
        assertTrue(ModelLoadDecision.fitsInMemory((2.17 * GB).toLong(), (5.0 * GB).toLong(), isGguf = false, onGpu = false))
    }

    @Test
    fun gguf_necesita_menos_porque_usa_mmap() {
        val modelo = (2.17 * GB).toLong()
        val libre = (3.4 * GB).toLong()
        assertTrue(ModelLoadDecision.fitsInMemory(modelo, libre, isGguf = true, onGpu = true))
        assertFalse(ModelLoadDecision.fitsInMemory(modelo, libre, isGguf = false, onGpu = false))
    }

    @Test
    fun sin_datos_de_memoria_no_se_bloquea_la_carga() {
        assertTrue(ModelLoadDecision.fitsInMemory((2.17 * GB).toLong(), 0L, isGguf = false, onGpu = true))
        assertTrue(ModelLoadDecision.fitsInMemory(0L, (1.0 * GB).toLong(), isGguf = false, onGpu = true))
    }

    @Test
    fun un_modelo_pequeno_cabe_siempre() {
        assertTrue(ModelLoadDecision.fitsInMemory((0.58 * GB).toLong(), (3.0 * GB).toLong(), isGguf = false, onGpu = true))
    }
}
