package com.yumenode.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Model Downloader for Yumenode AI - descarga modelos GGUF y .litertlm compatibles
 * desde fuentes confiables (Hugging Face, hf-mirror, etc.)
 */
object ModelDownloader {
    private const val TAG = "ModelDownloader"
    private const val MODELS_DIR = "models"
    private const val MAX_RETRIES = 3
    private const val CHUNK_SIZE = 1024 * 1024 // 1MB buffer
    private const val PROGRESS_THROTTLE_MS = 500L
    private const val MIN_FILE_SIZE_RATIO = 0.8 // 80% del tamaño esperado
    private const val EXISTING_FILE_SIZE_RATIO = 0.9 // 90% para considerar existente

    /** Fuentes de modelos con URLs base */
    private const val HF_BASE = "https://huggingface.co"
    private const val HF_MIRROR = "https://hf-mirror.com"

    /** Control de descarga activa para cancelación */
    private val activeDownload = AtomicReference<Job?>()
    private val cancelled = AtomicBoolean(false)

    /**
     * Modelos predefinidos compatibles con Yumenode AI.
     *
     * Reglas para las URLs (verificadas con HEAD):
     *  - Solo repos públicos: los gated de Google (gemma-*-gguf) devuelven 401
     *    sin token, así que se usan mirrors abiertos (bartowski / unsloth / Qwen).
     *  - sizeBytes = Content-Length real del archivo. Si queda corto, un modelo
     *    ya descargado no se reconoce (isModelDownloaded usa el 90% del tamaño).
     *  - sha256 = hash LFS publicado por Hugging Face, no inventado. Se obtiene de
     *    `https://huggingface.co/api/models/<repo>?blobs=true` (campo
     *    `siblings[].lfs.sha256`) y se comprueba que `lfs.size` coincida con
     *    sizeBytes antes de copiarlo. Un hash de ejemplo ("a1b2c3d4e5f6...")
     *    desactiva la verificación y debe considerarse un fallo del catálogo.
     *    Si el publicador reemplaza el fichero, el hash cambia: hay que
     *    actualizarlo aquí o las descargas nuevas se rechazarán.
     */
    internal val BASE_CATALOG = mapOf(
        // GGUF models (llama.cpp)
        "gemma-2-2b-it-q4_k_m.gguf" to ModelInfo(
            name = "Gemma 2 2B Instruct Q4_K_M",
            descriptionRes = R.string.md_001,
            url = "$HF_MIRROR/bartowski/gemma-2-2b-it-GGUF/resolve/main/gemma-2-2b-it-Q4_K_M.gguf",
            sizeBytes = 1_708_582_752L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            sha256 = "e0aee85060f168f0f2d8473d7ea41ce2f3230c1bc1374847505ea599288a7787"
        ),
        "gemma-2-2b-it-q8_0.gguf" to ModelInfo(
            name = "Gemma 2 2B Instruct Q8_0",
            descriptionRes = R.string.md_002,
            url = "$HF_MIRROR/bartowski/gemma-2-2b-it-GGUF/resolve/main/gemma-2-2b-it-Q8_0.gguf",
            sizeBytes = 2_784_495_456L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q8_0",
            sha256 = "2d448a9aab894b8e8e18168cf3f490cb9f65632222f29f93514ac9ecc754debe"
        ),
        "gemma-3n-e4b-it-q4_k_m.gguf" to ModelInfo(
            name = "Gemma 3n E4B Instruct Q4_K_M",
            descriptionRes = R.string.md_003,
            url = "$HF_MIRROR/unsloth/gemma-3n-E4B-it-GGUF/resolve/main/gemma-3n-E4B-it-Q4_K_M.gguf",
            sizeBytes = 4_539_054_208L,
            format = ModelFormat.GGUF,
            supportsVision = false, // el repo público no publica mmproj; sin él no hay visión
            quantType = "Q4_K_M",
            sha256 = "43b489bb77a81bda85180e7c490d40ad7f1d5c2ce654c9b05e15e104bd3c777e"
        ),
        "phi-3-mini-4k-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Phi-3 Mini 4K Instruct Q4_K_M",
            descriptionRes = R.string.md_004,
            url = "$HF_MIRROR/microsoft/Phi-3-mini-4k-instruct-gguf/resolve/main/Phi-3-mini-4k-instruct-q4.gguf",
            sizeBytes = 2_393_231_072L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            sha256 = "8a83c7fb9049a9b2e92266fa7ad04933bb53aa1e85136b7b30f1b8000ff2edef"
        ),
        "phi-3.5-mini-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Phi-3.5 Mini Instruct Q4_K_M",
            descriptionRes = R.string.md_005,
            url = "$HF_MIRROR/bartowski/Phi-3.5-mini-instruct-GGUF/resolve/main/Phi-3.5-mini-instruct-Q4_K_M.gguf",
            sizeBytes = 2_393_232_672L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            sha256 = "e4165e3a71af97f1b4820da61079826d8752a2088e313af0c7d346796c38eff5"
        ),
        "llama-3.2-1b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Llama 3.2 1B Instruct Q4_K_M",
            descriptionRes = R.string.md_006,
            url = "$HF_MIRROR/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf",
            sizeBytes = 807_694_464L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            sha256 = "6f85a640a97cf2bf5b8e764087b1e83da0fdb51d7c9fab7d0fece9385611df83"
        ),
        "llama-3.2-3b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Llama 3.2 3B Instruct Q4_K_M",
            descriptionRes = R.string.md_007,
            url = "$HF_MIRROR/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            sizeBytes = 2_019_377_696L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            sha256 = "6c1a2b41161032677be168d354123594c0e6e67d2b9227c84f296ad037c728ff"
        ),
        "qwen2.5-1.5b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen 2.5 1.5B Instruct Q4_K_M",
            descriptionRes = R.string.md_008,
            url = "$HF_MIRROR/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            sizeBytes = 1_117_320_736L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            sha256 = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e"
        ),
        "qwen2.5-3b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen 2.5 3B Instruct Q4_K_M",
            descriptionRes = R.string.md_009,
            url = "$HF_MIRROR/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            sizeBytes = 2_104_932_768L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            sha256 = "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d"
        ),

        // ── Modelos ligeros (ideales para probar rápido) ────────────────────
        "qwen2.5-0.5b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen 2.5 0.5B Instruct Q4_K_M",
            descriptionRes = R.string.md_010,
            url = "$HF_MIRROR/bartowski/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-0.5B-Instruct-Q4_K_M.gguf",
            sizeBytes = 397_808_192L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),
        "smollm2-1.7b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "SmolLM2 1.7B Instruct Q4_K_M",
            descriptionRes = R.string.md_011,
            url = "$HF_MIRROR/bartowski/SmolLM2-1.7B-Instruct-GGUF/resolve/main/SmolLM2-1.7B-Instruct-Q4_K_M.gguf",
            sizeBytes = 1_055_609_824L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),

        // ── Modelos con razonamiento (compatibles con "Thinking mode") ──────
        "deepseek-r1-distill-qwen-1.5b-q4_k_m.gguf" to ModelInfo(
            name = "DeepSeek R1 Distill Qwen 1.5B Q4_K_M",
            descriptionRes = R.string.md_012,
            url = "$HF_MIRROR/bartowski/DeepSeek-R1-Distill-Qwen-1.5B-GGUF/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf",
            sizeBytes = 1_117_320_800L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            supportsThinking = true
        ),
        "qwen3-4b-q4_k_m.gguf" to ModelInfo(
            name = "Qwen 3 4B Q4_K_M",
            descriptionRes = R.string.md_013,
            url = "$HF_MIRROR/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            sizeBytes = 2_497_281_312L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            supportsThinking = true
        ),

        // ---- Coder (FIM): los únicos que aprovechan /infill de verdad. ----
        "qwen2.5-coder-0.5b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen2.5 Coder 0.5B Instruct Q4_K_M",
            descriptionRes = R.string.md_043,
            url = "$HF_MIRROR/Qwen/Qwen2.5-Coder-0.5B-Instruct-GGUF/resolve/main/qwen2.5-coder-0.5b-instruct-q4_k_m.gguf",
            sizeBytes = 491_400_064L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
        ),
        "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen2.5 Coder 1.5B Instruct Q4_K_M",
            descriptionRes = R.string.md_044,
            url = "$HF_MIRROR/Qwen/Qwen2.5-Coder-1.5B-Instruct-GGUF/resolve/main/qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            sizeBytes = 1_117_320_768L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
        ),
        "qwen2.5-coder-3b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen2.5 Coder 3B Instruct Q4_K_M",
            descriptionRes = R.string.md_045,
            url = "$HF_MIRROR/Qwen/Qwen2.5-Coder-3B-Instruct-GGUF/resolve/main/qwen2.5-coder-3b-instruct-q4_k_m.gguf",
            sizeBytes = 2_104_932_800L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
        ),

        // ---- Abliterados (sin rechazos aprendidos). URLs y tamaños verificados con HEAD. ----
        "qwen2.5-3b-instruct-abliterated-q4_k_m.gguf" to ModelInfo(
            name = "Qwen2.5 3B Abliterated Q4_K_M",
            descriptionRes = R.string.md_040,
            url = "$HF_MIRROR/mradermacher/Qwen2.5-3B-Instruct-abliterated-GGUF/resolve/main/Qwen2.5-3B-Instruct-abliterated.Q4_K_M.gguf",
            sizeBytes = 2_104_933_600L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
        ),
        "huihui-qwen3.5-2b-abliterated-q4_k_m.gguf" to ModelInfo(
            name = "Huihui Qwen3.5 2B Abliterated Q4_K_M",
            descriptionRes = R.string.md_041,
            url = "$HF_MIRROR/mradermacher/Huihui-Qwen3.5-2B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-2B-abliterated.Q4_K_M.gguf",
            sizeBytes = 1_270_809_024L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
            supportsThinking = true,
        ),
        "hermes-3-llama-3.2-3b-abliterated-q4_k_m.gguf" to ModelInfo(
            name = "Hermes 3 Llama 3.2 3B Abliterated Q4_K_M",
            descriptionRes = R.string.md_042,
            url = "$HF_MIRROR/mradermacher/Hermes-3-Llama-3.2-3B-abliterated-GGUF/resolve/main/Hermes-3-Llama-3.2-3B-abliterated.Q4_K_M.gguf",
            sizeBytes = 2_019_374_240L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M",
        ),

        // ── Modelos medianos ────────────────────────────────────────────────
        "gemma-3-4b-it-q4_k_m.gguf" to ModelInfo(
            name = "Gemma 3 4B IT Q4_K_M",
            descriptionRes = R.string.md_014,
            url = "$HF_MIRROR/unsloth/gemma-3-4b-it-GGUF/resolve/main/gemma-3-4b-it-Q4_K_M.gguf",
            sizeBytes = 2_489_894_016L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),
        "phi-4-mini-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Phi-4 Mini Instruct Q4_K_M",
            descriptionRes = R.string.md_015,
            url = "$HF_MIRROR/unsloth/Phi-4-mini-instruct-GGUF/resolve/main/Phi-4-mini-instruct-Q4_K_M.gguf",
            sizeBytes = 2_491_874_272L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),

        // ── Modelos grandes (necesitan 6-8 GB de RAM libre) ─────────────────
        "mistral-7b-instruct-v0.3-q4_k_m.gguf" to ModelInfo(
            name = "Mistral 7B Instruct v0.3 Q4_K_M",
            descriptionRes = R.string.md_016,
            url = "$HF_MIRROR/bartowski/Mistral-7B-Instruct-v0.3-GGUF/resolve/main/Mistral-7B-Instruct-v0.3-Q4_K_M.gguf",
            sizeBytes = 4_372_812_000L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),
        "qwen2.5-7b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen 2.5 7B Instruct Q4_K_M",
            descriptionRes = R.string.md_017,
            url = "$HF_MIRROR/bartowski/Qwen2.5-7B-Instruct-GGUF/resolve/main/Qwen2.5-7B-Instruct-Q4_K_M.gguf",
            sizeBytes = 4_683_074_240L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),
        "qwen2.5-coder-7b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Qwen 2.5 Coder 7B Instruct Q4_K_M",
            descriptionRes = R.string.md_018,
            url = "$HF_MIRROR/bartowski/Qwen2.5-Coder-7B-Instruct-GGUF/resolve/main/Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf",
            sizeBytes = 4_683_074_336L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),
        "llama-3.1-8b-instruct-q4_k_m.gguf" to ModelInfo(
            name = "Llama 3.1 8B Instruct Q4_K_M",
            descriptionRes = R.string.md_019,
            url = "$HF_MIRROR/bartowski/Meta-Llama-3.1-8B-Instruct-GGUF/resolve/main/Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf",
            sizeBytes = 4_920_739_232L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            quantType = "Q4_K_M"
        ),

        // ── LiteRT-LM (.litertlm) ───────────────────────────────────────────
        // Solo repos públicos: los de Google (google/gemma-*-it-litert-lm) son
        // gated (401 sin token) y fallarían siempre. Estos vienen de
        // litert-community, que no pide autenticación.
        "qwen-2.5-1.5b-litert-q8.litertlm" to ModelInfo(
            name = "Qwen 2.5 1.5B LiteRT Q8",
            descriptionRes = R.string.md_020,
            url = "$HF_MIRROR/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            sizeBytes = 1_597_922_856L,
            format = ModelFormat.LITERTLM,
            supportsVision = false
        ),
        "deepseek-r1-distill-1.5b-litert-q8.litertlm" to ModelInfo(
            name = "DeepSeek R1 Distill 1.5B LiteRT Q8",
            descriptionRes = R.string.md_021,
            url = "$HF_MIRROR/litert-community/DeepSeek-R1-Distill-Qwen-1.5B/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.litertlm",
            sizeBytes = 1_833_451_520L,
            format = ModelFormat.LITERTLM,
            supportsVision = false,
            supportsThinking = true
        ),
        "phi-4-mini-litert-q8.litertlm" to ModelInfo(
            name = "Phi-4 Mini LiteRT Q8",
            descriptionRes = R.string.md_022,
            url = "$HF_MIRROR/litert-community/Phi-4-mini-instruct/resolve/main/Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            sizeBytes = 3_910_090_752L,
            format = ModelFormat.LITERTLM,
            supportsVision = false
        ),

        // ── LiteRT-LM: variantes y modelos extra ────────────────────────────
        // Los repos de Gemma y Llama en litert-community son gated=auto (401),
        // por eso no están aquí. Variante f32 del Qwen: más calidad, ~6 GB.
        "qwen-2.5-1.5b-litert-f32.litertlm" to ModelInfo(
            name = "Qwen 2.5 1.5B LiteRT F32",
            descriptionRes = R.string.md_023,
            url = "$HF_MIRROR/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_f32_ekv4096.litertlm",
            sizeBytes = 6_182_436_864L,
            format = ModelFormat.LITERTLM,
            supportsVision = false
        ),
        "qwen-3-0.6b-litert.litertlm" to ModelInfo(
            name = "Qwen 3 0.6B LiteRT",
            descriptionRes = R.string.md_024,
            url = "$HF_MIRROR/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
            sizeBytes = 613_722_264L,
            format = ModelFormat.LITERTLM,
            supportsVision = false,
            supportsThinking = true
        ),
        "minicpm5-2b-litert.litertlm" to ModelInfo(
            name = "MiniCPM5 2B LiteRT",
            descriptionRes = R.string.md_026,
            url = "$HF_MIRROR/litert-community/MiniCPM5-2B/resolve/main/MiniCPM5-2B_int4.litertlm",
            sizeBytes = 1_553_670_064L,
            format = ModelFormat.LITERTLM,
            supportsVision = false
        ),
        "granite-4.0-micro-litert.litertlm" to ModelInfo(
            name = "Granite 4.0 Micro LiteRT",
            descriptionRes = R.string.md_027,
            url = "$HF_MIRROR/litert-community/granite-4.0-micro/resolve/main/granite-4.0-micro_int4.litertlm",
            sizeBytes = 2_199_732_224L,
            format = ModelFormat.LITERTLM,
            supportsVision = false
        ),
        "qwen-3-4b-litert.litertlm" to ModelInfo(
            name = "Qwen 3 4B LiteRT",
            descriptionRes = R.string.md_028,
            url = "$HF_MIRROR/litert-community/Qwen3-4B/resolve/main/qwen3_4b_mixed_int4.litertlm",
            sizeBytes = 2_272_935_936L,
            format = ModelFormat.LITERTLM,
            supportsVision = false,
            supportsThinking = true
        ),
        "qwen-3-1.7b-litert.litertlm" to ModelInfo(
            name = "Qwen 3 1.7B LiteRT",
            descriptionRes = R.string.md_046,
            url = "$HF_MIRROR/litert-community/Qwen3-1.7B/resolve/main/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
            sizeBytes = 977_184_032L,
            format = ModelFormat.LITERTLM,
            supportsVision = false,
            supportsThinking = true
        ),
        "ministral-3-8b-litert.litertlm" to ModelInfo(
            name = "Ministral 3 8B LiteRT",
            descriptionRes = R.string.md_029,
            url = "$HF_MIRROR/litert-community/Ministral-3-8B-Instruct-2512/resolve/main/Ministral-3-8B-Instruct-2512_int4.litertlm",
            sizeBytes = 5_039_210_496L,
            format = ModelFormat.LITERTLM,
            supportsVision = false
        ),
        "controlnet-sd15-canny.safetensors" to ModelInfo(
            name = "ControlNet SD1.5 Canny",
            descriptionRes = R.string.md_cn_sd15_canny,
            url = "$HF_MIRROR/comfyanonymous/ControlNet-v1-1_fp16_safetensors/resolve/main/control_v11p_sd15_canny_fp16.safetensors",
            sizeBytes = 722_601_100L,
            format = ModelFormat.SAFETENSORS,
            supportsVision = false,
            kind = ModelKind.CONTROLNET,
            remoteName = "control_v11p_sd15_canny_fp16.safetensors"
        ),
        "controlnet-sd15-depth.safetensors" to ModelInfo(
            name = "ControlNet SD1.5 Depth",
            descriptionRes = R.string.md_cn_sd15_depth,
            url = "$HF_MIRROR/comfyanonymous/ControlNet-v1-1_fp16_safetensors/resolve/main/control_v11f1p_sd15_depth_fp16.safetensors",
            sizeBytes = 722_601_100L,
            format = ModelFormat.SAFETENSORS,
            supportsVision = false,
            kind = ModelKind.CONTROLNET,
            remoteName = "control_v11f1p_sd15_depth_fp16.safetensors"
        ),
        "controlnet-sdxl-canny.safetensors" to ModelInfo(
            name = "ControlNet SDXL Canny",
            descriptionRes = R.string.md_cn_sdxl_canny,
            url = "$HF_MIRROR/xinsir/controlnet-canny-sdxl-1.0/resolve/main/diffusion_pytorch_model.safetensors",
            sizeBytes = 2_502_139_104L,
            format = ModelFormat.SAFETENSORS,
            supportsVision = false,
            kind = ModelKind.CONTROLNET,
            remoteName = "diffusion_pytorch_model.safetensors"
        ),

    )

    /**
     * SHA-256 de cada fichero, indexado por la clave del catálogo. Solo se
     * copiaron hashes verificados contra el blob LFS de Hugging Face con el
     * tamaño coincidente.
     */
    private val MODEL_SHA256: Map<String, String> = mapOf(
        "deepseek-r1-distill-1.5b-litert-q8.litertlm" to "69b35f01759eed765641ab4af589bbe98131fd2825662a086d9037409b8c1295",
        "deepseek-r1-distill-qwen-1.5b-q4_k_m.gguf" to "1741e5b2d062b07acf048bf0d2c514dadf2a48f94e2b4aa0cfe069af3838ee2f",
        "gemma-2-2b-it-q4_k_m.gguf" to "e0aee85060f168f0f2d8473d7ea41ce2f3230c1bc1374847505ea599288a7787",
        "gemma-2-2b-it-q8_0.gguf" to "2d448a9aab894b8e8e18168cf3f490cb9f65632222f29f93514ac9ecc754debe",
        "gemma-3-4b-it-q4_k_m.gguf" to "04a43a22e8d2003deda5acc262f68ec1005fa76c735a9962a8c77042a74a7d19",
        "gemma-3n-e4b-it-q4_k_m.gguf" to "43b489bb77a81bda85180e7c490d40ad7f1d5c2ce654c9b05e15e104bd3c777e",
        "hermes-3-llama-3.2-3b-abliterated-q4_k_m.gguf" to "d615e591caa346a07814684daa6fd4b52fc2b254b3e50a02c007f42289bb3c8e",
        "huihui-qwen3.5-2b-abliterated-q4_k_m.gguf" to "aa25eea787afe56a097268f7ed3460cb623e1901d2e89cd2b654cabb42f80636",
        "hyper-sd-sd15-1step.safetensors" to "a04fd9a535c1e56d38f7590ee72a13fd5ca0409853b4fff021e5a9482cf1ca3b",
        "llama-3.1-8b-instruct-q4_k_m.gguf" to "7b064f5842bf9532c91456deda288a1b672397a54fa729aa665952863033557c",
        "llama-3.2-1b-instruct-q4_k_m.gguf" to "6f85a640a97cf2bf5b8e764087b1e83da0fdb51d7c9fab7d0fece9385611df83",
        "llama-3.2-3b-instruct-q4_k_m.gguf" to "6c1a2b41161032677be168d354123594c0e6e67d2b9227c84f296ad037c728ff",
        "minicpm5-2b-litert.litertlm" to "05b78bb57dd5ded8a76907cc953cbc57d6261ee9fa66fbfca21ae677a897da45",
        "ministral-3-8b-litert.litertlm" to "1a7bcdb55f762dbd695e8108160132b1ee04547422872a52bc971f9876a402f6",
        "mistral-7b-instruct-v0.3-q4_k_m.gguf" to "1270d22c0fbb3d092fb725d4d96c457b7b687a5f5a715abe1e818da303e562b6",
        "mmproj-qwen2-vl-2b-f16.gguf" to "05cc3ae461a7b6aa4023312ccab549ecab77cf8677efee04f049fcbab55b8bc3",
        "phi-3-mini-4k-instruct-q4_k_m.gguf" to "8a83c7fb9049a9b2e92266fa7ad04933bb53aa1e85136b7b30f1b8000ff2edef",
        "phi-3.5-mini-instruct-q4_k_m.gguf" to "e4165e3a71af97f1b4820da61079826d8752a2088e313af0c7d346796c38eff5",
        "phi-4-mini-instruct-q4_k_m.gguf" to "88c00229914083cd112853aab84ed51b87bdf6b9ce42f532d8c85c7c63b1730a",
        "phi-4-mini-litert-q8.litertlm" to "7764d4deb53800578307be33039476b38a6c370fff71bedb3c0552563e23ab02",
        "qwen-2.5-1.5b-litert-f32.litertlm" to "708483abb477c10dd8db8cc6b4995bbd9cd2deda5539249a37c218028a669391",
        "qwen-2.5-1.5b-litert-q8.litertlm" to "c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e",
        "qwen-3-0.6b-litert.litertlm" to "c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108",
        "qwen-3-1.7b-litert.litertlm" to "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8",
        "qwen-3-4b-litert.litertlm" to "4877b236f09c0b519958612afeb3c6fc6575c7ce56080d0d3a5406150e0ff9ce",
        "qwen2.5-0.5b-instruct-q4_k_m.gguf" to "6eb923e7d26e9cea28811e1a8e852009b21242fb157b26149d3b188f3a8c8653",
        "qwen2.5-1.5b-instruct-q4_k_m.gguf" to "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
        "qwen2.5-3b-instruct-abliterated-q4_k_m.gguf" to "d0b449b22bc346ab75c63d91447e3a65e7735bbcbf102b5e008d8c75028cbb3f",
        "qwen2.5-3b-instruct-q4_k_m.gguf" to "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",
        "qwen2.5-7b-instruct-q4_k_m.gguf" to "65b8fcd92af6b4fefa935c625d1ac27ea29dcb6ee14589c55a8f115ceaaa1423",
        "qwen2.5-coder-0.5b-instruct-q4_k_m.gguf" to "1d9614638d18024d0fbb36575a15f1302a3adf044df10345688ec4f6e1c4ff32",
        "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf" to "cc324af070c2ecbfd324a30884d2f951a7ff756aba85cb811a6ec436933bb046",
        "qwen2.5-coder-3b-instruct-q4_k_m.gguf" to "724fb256bec1ff062b2f65e4569e871ad2e95ab2a3989723d1769c54294730b7",
        "qwen2.5-coder-7b-instruct-q4_k_m.gguf" to "1664fccab734674a50763490a8c6931b70e3f2f8ec10031b54806d30e5f956b6",
        "qwen3-4b-q4_k_m.gguf" to "f6f851777709861056efcdad3af01da38b31223a3ba26e61a4f8bf3a2195813a",
        "realvisxl-v5-q4_0.gguf" to "12d51f81039aa956ecf096d1a8b955127cf507724f8ef669aeb690c769e795f6",
        "sd-turbo-q8_0.gguf" to "d50be7655f0a554cf8041c145d88b210bd5f3c545423119dee62ae08cae51580",
        "sd15-emaonly-q4_0.gguf" to "b8944e9fe0b69b36ae1b5bb0185b3a7b8ef14347fe0fa9af6c64c4829022261f",
        "sd15-emaonly-q8_0.gguf" to "d0555243938c62faeefb4ac93f6c7a053ad373a4290c5256bce229aeb193bf94",
        "sd21-q4_0.gguf" to "934c951a12233fb8c5034731372748942b503de52206b53b3666900e95db78ae",
        "sdxl-lightning-2step-q4_0.gguf" to "d42399afdf6cbef9d358c59d29e7fd395b45177fdc7680f09278d91dae83234f",
        "smollm2-1.7b-instruct-q4_k_m.gguf" to "77665ea4815999596525c636fbeb56ba8b080b46ae85efef4f0d986a139834d7",
        "wd14-moat-onnx" to "b8cef913be4c9e8d93f9f903e74271416502ce0b4b04df0ff1e2f00df488aa03",
        "granite-4.0-micro-litert.litertlm" to "7ae099650ece657727346a4acba8a91f66a344786086b92af3aedb5c7051b26a",

        "controlnet-sd15-canny.safetensors" to "8932b66e15aae835b3490dbf989f56c253104cee08a88bf21283762f557c9f10",
        "controlnet-sd15-depth.safetensors" to "1c4a79aa52fb63f607cb9ff479ea5aa1923b6ceb21267bd14b69bd05d7b617be",
        "controlnet-sdxl-canny.safetensors" to "bf47cd757ceaf2572c53321329ef819ea38c09a6e3783588387913cd94dff47c",
    )

    /**
     * Catálogo público con los hashes aplicados; ausente = sin verificar
     * (la descarga se acepta como UNVERIFIED).
     */
    internal val MODEL_CATALOG: Map<String, ModelInfo> =
        BASE_CATALOG.mapValues { (key, info) ->
            val sha = MODEL_SHA256[key]
            info.copy(sha256 = sha, verified = sha != null)
        }

    /**
     * Modelos que no son de chat: proyector de visión, difusión y etiquetador.
     * URLs verificadas contra los repos de Hugging Face (vía el mirror).
     */
    private val EXTRA_CATALOG = mapOf(
        "mmproj-qwen2-vl-2b-f16.gguf" to ModelInfo(
            name = "mmproj Qwen2-VL 2B f16",
            descriptionRes = R.string.md_046,
            url = "$HF_MIRROR/bartowski/Qwen2-VL-2B-Instruct-GGUF/resolve/main/mmproj-Qwen2-VL-2B-Instruct-f16.gguf",
            sizeBytes = 1_331_656_192L,
            format = ModelFormat.GGUF,
            supportsVision = true,
            kind = ModelKind.MMPROJ,
            remoteName = "mmproj-Qwen2-VL-2B-Instruct-f16.gguf",
        ),
        "sd15-emaonly-q4_0.gguf" to ModelInfo(
            name = "Stable Diffusion 1.5 Q4_0",
            descriptionRes = R.string.md_031,
            url = "$HF_MIRROR/second-state/stable-diffusion-v1-5-GGUF/resolve/main/stable-diffusion-v1-5-pruned-emaonly-Q4_0.gguf",
            sizeBytes = 1_566_768_416L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.DRAW,
            remoteName = "stable-diffusion-v1-5-pruned-emaonly-Q4_0.gguf",
        ),
        "sd15-emaonly-q8_0.gguf" to ModelInfo(
            name = "Stable Diffusion 1.5 Q8_0",
            descriptionRes = R.string.md_032,
            url = "$HF_MIRROR/second-state/stable-diffusion-v1-5-GGUF/resolve/main/stable-diffusion-v1-5-pruned-emaonly-Q8_0.gguf",
            sizeBytes = 1_763_578_176L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.DRAW,
            remoteName = "stable-diffusion-v1-5-pruned-emaonly-Q8_0.gguf",
        ),
        "sd21-q4_0.gguf" to ModelInfo(
            name = "Stable Diffusion 2.1 Q4_0",
            descriptionRes = R.string.md_033,
            url = "$HF_MIRROR/second-state/stable-diffusion-2-1-GGUF/resolve/main/v2-1_768-nonema-pruned-Q4_0.gguf",
            sizeBytes = 1_699_714_336L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.DRAW,
            remoteName = "v2-1_768-nonema-pruned-Q4_0.gguf",
        ),
        "realvisxl-v5-q4_0.gguf" to ModelInfo(
            name = "RealVisXL V5.0 Q4_0",
            descriptionRes = R.string.md_034,
            url = "$HF_MIRROR/hum-ma/SDXL-models-GGUF/resolve/main/RealVisXL_V5.0-Q4_0.gguf",
            sizeBytes = 1_491_356_224L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.DRAW,
            remoteName = "RealVisXL_V5.0-Q4_0.gguf",
        ),
        "hyper-sd-sd15-1step.safetensors" to ModelInfo(
            name = "Hyper-SD 1-step LoRA (SD 1.5)",
            descriptionRes = R.string.md_035,
            url = "$HF_MIRROR/rupeshs/hypersd-sd1-5-1-step-lora/resolve/main/pytorch_lora_weights.safetensors",
            sizeBytes = 269_127_096L,
            format = ModelFormat.SAFETENSORS,
            supportsVision = false,
            kind = ModelKind.LORA,
            remoteName = "hyper-sd-sd15-1step.safetensors",
        ),
        "sd-turbo-q8_0.gguf" to ModelInfo(
            name = "SD Turbo Q8_0 (1-4 pasos)",
            descriptionRes = R.string.md_036,
            url = "$HF_MIRROR/Green-Sky/SD-Turbo-GGUF/resolve/main/sd_turbo-f16-q8_0.gguf",
            sizeBytes = 2_023_745_376L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.DRAW,
            remoteName = "sd_turbo-f16-q8_0.gguf",
        ),
        "sdxl-lightning-2step-q4_0.gguf" to ModelInfo(
            name = "SDXL Lightning 2-step Q4_0",
            descriptionRes = R.string.md_037,
            url = "$HF_MIRROR/mzwing/SDXL-Lightning-GGUF/resolve/main/sdxl_lightning_2step.q4_0.gguf",
            sizeBytes = 2_584_858_432L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.DRAW,
            remoteName = "sdxl_lightning_2step.q4_0.gguf",
        ),
        "wd14-moat-onnx" to ModelInfo(
            name = "WD14 Moat Tagger (ONNX)",
            descriptionRes = R.string.md_038,
            url = "$HF_MIRROR/SmilingWolf/wd-v1-4-moat-tagger-v2/resolve/main/model.onnx",
            sizeBytes = 326_197_340L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.TAGGER,
            remoteName = "wd14-moat.onnx",
        ),
        "wd14-moat-tags" to ModelInfo(
            name = "WD14 Moat tags (CSV)",
            descriptionRes = R.string.md_039,
            url = "$HF_MIRROR/SmilingWolf/wd-v1-4-moat-tagger-v2/resolve/main/selected_tags.csv",
            sizeBytes = 253_906L,
            format = ModelFormat.GGUF,
            supportsVision = false,
            kind = ModelKind.TAGGER,
            remoteName = "selected_tags.csv",
        ),
    )

    private val ALL_MODELS = MODEL_CATALOG + EXTRA_CATALOG

    /**
     * Resuelve un modelo por clave de catálogo o por nombre visible.
     * La UI pasaba `info.name` como clave, lo que hacía fallar la búsqueda.
     */
    private fun resolveInfo(modelKey: String): ModelInfo? =
        ALL_MODELS[modelKey]
            ?: ALL_MODELS.values.firstOrNull { it.name == modelKey || it.displayName == modelKey }

    data class ModelInfo(
        val name: String,
        /** Descripción traducida: vive en los strings.xml de cada idioma. */
        val descriptionRes: Int,
        val url: String,
        val sizeBytes: Long,
        val format: ModelFormat,
        val supportsVision: Boolean,
        val quantType: String? = null,
        /** El modelo puede emitir razonamiento (compatible con "Thinking mode"). */
        val supportsThinking: Boolean = false,
        val mmprojFile: String? = null,
        val sha256: String? = null, // checksum para verificación de integridad
        /** Tipo de modelo: decide la carpeta de destino y la pestaña del downloader. */
        val kind: ModelKind = ModelKind.CHAT,
        /** Nombre de archivo remoto cuando no se deriva del nombre visible. */
        val remoteName: String? = null,
        /**
         * El catálogo puede verificar la integridad de este modelo: hay un
         * SHA-256 real disponible. No afirma que el modelo cargue ni funcione
         * con esta implementación; eso es una comprobación aparte.
         */
        val verified: Boolean = sha256 != null,
    ) {
        val displayName: String
            get() = "$name (${format.displayName}${quantType?.let { " - $it" } ?: ""})"

        /** Carpeta base de destino según el tipo. */
        fun baseDir(context: Context): File = when (kind) {
            ModelKind.CHAT -> File(context.filesDir, MODELS_DIR)
            ModelKind.MMPROJ -> File(context.filesDir, "mmproj")
            ModelKind.DRAW -> File(context.filesDir, "draw")
            ModelKind.TAGGER -> File(context.filesDir, "tagger")
            // Las LoRA viven donde las busca el motor de dibujo (DrawPage.loraDir)
            ModelKind.LORA -> File(context.filesDir, "draw/lora")
            ModelKind.CONTROLNET -> File(context.filesDir, "draw/controlnet")
        }.apply { mkdirs() }

        val fileName: String
            get() = remoteName ?: when (format) {
                ModelFormat.GGUF -> "gguf/${this@ModelInfo.name.lowercase().replace(' ', '-')}.gguf"
                ModelFormat.LITERTLM -> "litertlm/${this@ModelInfo.name.lowercase().replace(' ', '-')}.litertlm"
                ModelFormat.SAFETENSORS -> "lora/${this@ModelInfo.name.lowercase().replace(' ', '-')}.safetensors"
            }

        val expectedSize: Long get() = sizeBytes
    }

    enum class ModelKind { CHAT, MMPROJ, DRAW, TAGGER, LORA, CONTROLNET }

    enum class ModelFormat(val displayName: String) {
        GGUF("GGUF (llama.cpp)"),
        LITERTLM(".litertlm (LiteRT-LM)"),
        SAFETENSORS(".safetensors (LoRA)")
    }

    sealed class DownloadResult {
        data class Success(val modelPath: String, val modelName: String) : DownloadResult()
        data class Failure(val error: String) : DownloadResult()
        object Cancelled : DownloadResult()
        data class NetworkError(val message: String) : DownloadResult()
    }

    data class ProgressInfo(
        val progress: Double,           // 0.0 a 1.0
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Double,
        val etaSeconds: Long? = null
    )

    typealias ProgressCallback = (ProgressInfo) -> Unit
    typealias CompletionCallback = (DownloadResult) -> Unit

    /** Directorio de modelos en almacenamiento interno de la app */
    private fun getModelsDir(context: Context): File {
        return File(context.filesDir, MODELS_DIR).apply { mkdirs() }
    }

    /** Obtiene la ruta completa donde se guardará el modelo */
    fun getModelFilePath(context: Context, modelKey: String): String {
        val info = resolveInfo(modelKey) ?: return ""
        return File(info.baseDir(context), info.fileName).absolutePath
    }

    /** Obtiene la URL de descarga para un modelo */
    fun getModelUrl(modelKey: String): String? {
        return MODEL_CATALOG[modelKey]?.url
    }

    /** Lista todos los modelos disponibles en el catálogo */
    fun getAvailableModels(): List<ModelInfo> = ALL_MODELS.values.toList()

    /** Claves del catálogo, para sugerencias cuando un `pull` no acierta. */
    fun clavesDisponibles(): List<String> = ALL_MODELS.keys.toList()

    /**
     * Resuelve lo que escribe un cliente de Ollama al key del catálogo:
     * `qwen3:1.7b` → `qwen-3-1.7b-litert`, `qwen-3-1.7b-litert` → él mismo,
     * `Qwen3-4B-LiteRT.litertlm` → `qwen-3-4b-litert`. Devuelve null si no hay uno claro.
     */
    fun resolverClave(consulta: String): String? {
        if (consulta.isBlank()) return null
        val entradas = ALL_MODELS.map { (clave, info) -> clave to info.fileName }
        // Se pasa la consulta ORIGINAL: la talla (`qwen3:1.7b`) es la que desempata.
        return ModelCatalogMatch.mejor(consulta, entradas)
    }

    /** Filtra modelos por formato */
    fun getModelsByFormat(format: ModelFormat): List<ModelInfo> =
        MODEL_CATALOG.values.filter { it.format == format }.toList()

    /** Tamaño esperado (Content-Length del catálogo) para un nombre de archivo. */
    /**
     * Fichero que anota que tramos de una descarga por rangos ya se han
     * completado. Mientras exista, la descarga esta INCOMPLETA: el fichero
     * de modelo esta preasignado a su tamano total (para poder escribir en
     * cualquier offset), asi que su tamano NO dice si esta completo.
     *
     * Al terminar la descarga, este fichero se borra: su ausencia es la
     * senal de "todo descargado".
     */
    fun partialMarkerFor(file: File): File =
        File(file.parentFile, file.name + ".parts")

    /**
     * ¿Esta el modelo descargado de verdad?
     *
     * Un fichero preasignado por una descarga por rangos tiene el tamano
     * final aunque le falten bytes, asi que ademas de mirar el tamano hay
     * que comprobar que no queda ninguna descarga parcial pendiente.
     */
    fun isModelDownloaded(context: Context, modelKey: String): Boolean {
        val info = resolveInfo(modelKey) ?: return false
        val modelFile = File(info.baseDir(context), info.fileName)
        if (partialMarkerFor(modelFile).exists()) return false
        return modelFile.exists() && modelFile.length() > info.sizeBytes * EXISTING_FILE_SIZE_RATIO
    }

    fun expectedSizeForFileName(fileName: String): Long? =
        MODEL_CATALOG.values
            .firstOrNull { it.fileName.substringAfterLast('/') == fileName }
            ?.sizeBytes

    /**
     * true si el archivo quedó incompleto respecto al tamaño del catálogo.
     * Un modelo importado a mano (no catalogado) se considera completo: no hay
     * con qué compararlo.
     */
    fun isIncomplete(file: File): Boolean {
        // Una descarga por rangos en curso deja el marcador `.parts`: el
        // fichero esta preasignado y su tamano no dice nada.
        if (partialMarkerFor(file).exists()) return true
        return DownloadIntegrity.isIncomplete(file, expectedSizeForFileName(file.name), EXISTING_FILE_SIZE_RATIO)
    }

    /** Verifica integridad del archivo descargado. Delegado en [DownloadIntegrity]. */
    private fun verifyChecksum(file: File, expectedSha256: String?): Integrity =
        DownloadIntegrity.verify(file, expectedSha256)

    /** Avisa cuando el catalogo no trae hash real: el fichero se acepta sin probar. */
    private fun warnIfUnverified(modelKey: String, result: Integrity) {
        if (result == Integrity.UNVERIFIED) {
            Log.w(TAG, "Sin SHA-256 de confianza en el catálogo para $modelKey: integridad no verificada")
        }
    }

    /** Verifica si mmproj está disponible para modelos multimodales GGUF */
    fun isMmprojAvailable(context: Context, modelKey: String): Boolean {
        val info = resolveInfo(modelKey)
        if (info?.mmprojFile == null) return true // no requiere mmproj
        val mmprojFile = File(getModelsDir(context), "gguf/${info.mmprojFile}")
        return mmprojFile.exists()
    }

    /** Verifica conectividad de red */
    private fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
               caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** Cancela la descarga activa si existe */
    fun cancelActiveDownload() {
        cancelled.set(true)
        activeDownload.getAndSet(null)?.cancel()
    }

    /** Indica si hay una descarga en progreso */
    fun isDownloading(): Boolean = activeDownload.get()?.isActive == true

    /** Descarga un modelo con reintentos, progreso, cancelación y verificación. */
    fun downloadModel(
        modelKey: String,
        context: Context,
        onProgress: ProgressCallback,
        onComplete: CompletionCallback
    ) {
        val job = CoroutineScope(Dispatchers.IO).launch {
            onComplete(downloadBlocking(modelKey, context, onProgress))
        }
        activeDownload.set(job)
    }

    /**
     * Igual que [downloadModel] pero suspendida y devolviendo el resultado.
     *
     * Es la que usa [ModelDownloadWorker]: al no depender de un scope de la app,
     * WorkManager puede relanzarla si Android mata el proceso y la descarga
     * continúa desde el `.parts` en vez de empezar de cero.
     */
    suspend fun downloadBlocking(
        modelKey: String,
        context: Context,
        onProgress: ProgressCallback,
    ): DownloadResult {
        // Verificar red antes de empezar
        if (!isNetworkAvailable(context)) {
            return DownloadResult.NetworkError("Sin conexión a internet")
        }

        val info = resolveInfo(modelKey)
            ?: return DownloadResult.Failure("Modelo no encontrado en catálogo: $modelKey")

        cancelled.set(false)
        val modelsDir = info.baseDir(context)
        val modelFile = File(modelsDir, info.fileName)
        modelFile.parentFile?.mkdirs()

        // Si ya existe y tiene tamaño razonable, saltar.
        // PERO: si hay una descarga parcial en curso (fichero `.parts`), el
        // modelo NO esta descargado: el fichero esta preasignado a su tamano
        // final y su tamano no dice nada. En ese caso se reanuda.
        val hasPartial = partialMarkerFor(modelFile).exists()
        if (!hasPartial && modelFile.exists() && modelFile.length() > info.sizeBytes * EXISTING_FILE_SIZE_RATIO) {
            Log.i(TAG, "Modelo ya existe: ${modelFile.absolutePath}")
            val existingCheck = verifyChecksum(modelFile, info.sha256)
            if (existingCheck != Integrity.MISMATCH) {
                warnIfUnverified(modelKey, existingCheck)
                DownloadNotifier.complete(context, info.name)
                return DownloadResult.Success(modelFile.absolutePath, modelKey)
            } else {
                modelFile.delete()
                // Continuar con descarga
            }
        }

        // Notificación de progreso: se actualiza en sitio (mismo id) y sobrevive
        // a que el usuario cambie de pestaña o mande la app a segundo plano.
        DownloadNotifier.progress(context, info.name, 0, "Preparando…")
        val notifyProgress: ProgressCallback = { p ->
            onProgress(p)
            val pct = (p.progress * 100).toInt().coerceIn(0, 100)
            val speed = Formatters.speed(p.speedBytesPerSec)
            val eta = p.etaSeconds?.takeIf { it > 0 }?.let { " · ETA ${Formatters.eta(it)}" } ?: ""
            DownloadNotifier.progress(context, info.name, pct, "$pct% · $speed$eta")
        }

        // Reintentos en línea (el worker de WorkManager manda el ciclo de vida)
        var attempt = 0
            var lastError: String? = null

            while (attempt < MAX_RETRIES && !cancelled.get()) {
                attempt++
                try {
                    Log.i(TAG, "Descargando $modelKey (intento $attempt/$MAX_RETRIES)")
                    val result = downloadWithProgress(info, modelFile, context, modelsDir, notifyProgress)
                    
                    if (result is DownloadResult.Success) {
                        // Verificar checksum si está disponible
                        val check = verifyChecksum(modelFile, info.sha256)
                        if (check != Integrity.MISMATCH) {
                            warnIfUnverified(modelKey, check)
                            DownloadNotifier.complete(context, info.name)
                            return result
                        } else {
                            lastError = "Checksum inválido"
                            modelFile.delete()
                            // El marcador tambien: si no, la proxima vez se
                            // creeria que hay una descarga parcial valida.
                            partialMarkerFor(modelFile).delete()
                        }
                    } else if (result is DownloadResult.Cancelled) {
                        return result
                    } else {
                        lastError = (result as DownloadResult.Failure).error
                    }

                } catch (e: Exception) {
                    lastError = "Excepción: ${e.message}"
                    Log.e(TAG, "Error en intento $attempt: $lastError", e)
                    // NO se borra el fichero ni el marcador `.parts`: los
                    // tramos ya descargados se conservan y el siguiente
                    // intento los continua en vez de repetir el fichero
                    // entero desde cero.
                }

                // Reintento con backoff exponencial
                if (DownloadProgress.shouldRetry(attempt, MAX_RETRIES, cancelled.get())) {
                    val delayMs = DownloadProgress.retryDelayMs(attempt) // 1s, 2s, 4s...
                    Log.i(TAG, "Reintentando en ${delayMs}ms...")
                    delay(delayMs)
                }
            }

            // Todos los intentos fallaron
            if (cancelled.get()) {
                DownloadNotifier.cancel(context)
                return DownloadResult.Cancelled
            }
            val err = lastError ?: "Error desconocido tras $MAX_RETRIES intentos"
            DownloadNotifier.failed(context, info.name, err)
        return DownloadResult.Failure(err)
    }

    /** Descarga un archivo único con progreso y soporte de cancelación */
    private suspend fun downloadWithProgress(
        info: ModelInfo,
        destFile: File,
        context: Context,
        modelsDir: File,
        onProgress: ProgressCallback
    ): DownloadResult = withContext(Dispatchers.IO) {
        try {
            // Descarga por rangos: el fichero se pide en varios tramos en
            // paralelo y se ensambla. Si se interrumpe, se reanuda desde el
            // ultimo tramo completo (queda anotado en un `.parts` al lado).
            //
            // Si el servidor no admite rangos, `RangedDownloader` cae por su
            // cuenta a la descarga de un solo flujo: el resultado es el
            // mismo, solo que sin paralelismo.
            val startTime = System.currentTimeMillis()
            var lastProgressTime = 0L

            val downloader = RangedDownloader(
                bufferSize = CHUNK_SIZE,
                connectTimeoutMs = 30000,
                readTimeoutMs = 60000,
                // Hilos de descarga en prioridad de fondo: la UI manda.
                onThreadStart = { android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_BACKGROUND) },
                // Dos conexiones y una pausa mínima por trozo: con 4 hilos y sin
                // respiro, este equipo perdía la respuesta a toques durante la
                // descarga (ANR por Input dispatching). Coste medido: ~3 % menos
                // de velocidad, y la UI sigue viva.
                MAX_PARALLEL = 2,
            )
            val result = downloader.download(
                url = info.url,
                destFile = destFile,
                totalBytes = info.sizeBytes,
                onProgress = { downloaded, total ->
                    val now = System.currentTimeMillis()
                    // Se limita la frecuencia del callback: con 4 tramos en
                    // paralelo llegan Updates muchisimos y cada uno
                    // repinta la interfaz.
                    if (now - lastProgressTime < PROGRESS_THROTTLE_MS && downloaded < total) return@download
                    lastProgressTime = now
                    val snap = DownloadProgress.compute(downloaded, total, now - startTime)
                    onProgress(ProgressInfo(
                        progress = snap.progress,
                        downloadedBytes = snap.downloadedBytes,
                        totalBytes = snap.totalBytes,
                        speedBytesPerSec = snap.speedBytesPerSec,
                        etaSeconds = snap.etaSeconds
                    ))
                },
                isCancelled = { cancelled.get() },
            )

            if (cancelled.get()) {
                // NO se borra el fichero: los tramos ya descargados quedan
                // en el `.parts` y la proxima vez se reanuda.
                return@withContext DownloadResult.Cancelled
            }

            if (!result.success) {
                return@withContext DownloadResult.Failure(result.error ?: "Error de descarga")
            }

            // Verificar tamaño mínimo
            val totalSize = destFile.length()
            if (!DownloadProgress.isSizeAcceptable(totalSize, info.sizeBytes, MIN_FILE_SIZE_RATIO)) {
                destFile.delete()
                return@withContext DownloadResult.Failure(
                    "Descarga incompleta: $totalSize / ${info.sizeBytes} bytes"
                )
            }

            // Descargar mmproj si es necesario
            if (info.mmprojFile != null && !cancelled.get()) {
                val mmprojUrl = "$HF_MIRROR/google/gemma-3n-e4b-it-gguf/resolve/main/${info.mmprojFile}"
                val mmprojFile = File(modelsDir, "gguf/${info.mmprojFile}")
                mmprojFile.parentFile?.mkdirs()
                downloadFile(mmprojUrl, mmprojFile)
            }

            DownloadResult.Success(destFile.absolutePath, info.name)

        } catch (e: java.net.SocketTimeoutException) {
            DownloadResult.NetworkError("Tiempo de conexión agotado: ${e.message}")
        } catch (e: java.io.IOException) {
            DownloadResult.Failure("Error de red: ${e.message}")
        } catch (e: Exception) {
            DownloadResult.Failure("Error inesperado: ${e.message}")
        }
    }

    private suspend fun downloadFile(urlString: String, destFile: File) {
        withContext(Dispatchers.IO) {
            var connection: java.net.HttpURLConnection? = null
            var input: java.io.InputStream? = null
            var output: FileOutputStream? = null

            try {
                val url = URL(urlString)
                connection = url.openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 30000
                connection.readTimeout = 60000

                val responseCode = connection.responseCode
                if (responseCode != 200) {
                    Log.w(TAG, "mmproj HTTP $responseCode")
                    return@withContext
                }

                input = connection.getInputStream()
                output = FileOutputStream(destFile)
                val buffer = ByteArray(CHUNK_SIZE)

                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                }
                input.close()
                output.flush()
                output.close()

            } catch (e: Exception) {
                Log.w(TAG, "No se pudo descargar archivo adicional: ${e.message}")
            } finally {
                try { input?.close() } catch (_: Exception) {}
                try { output?.close() } catch (_: Exception) {}
                try { connection?.disconnect() } catch (_: Exception) {}
            }
        }
    }
}