// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

/**
 * Shared request codes, preference keys and agent caps.
 *
 * Single source of truth — previously duplicated with identical values across
 * MainActivity, VisionManager, DownloadPage, SettingsPage and ChatParams.
 * All are internal to the module; none are user-facing branding.
 */

// ---- Activity result request codes ----
internal const val REQ_PICK_MODEL = 1001
internal const val REQ_PICK_DRAW_MODEL = 1002
internal const val REQ_PICK_LORA = 1003
internal const val REQ_TAGGER_ONNX = 1004
internal const val REQ_TAGGER_CSV = 1005
internal const val REQ_TAKE_PHOTO = 1006
// REQ_PICK_CHAT_IMAGE and REQ_PICK_FILE now handled by AttachmentHandler
internal const val REQ_PICK_MMPROJ = 1008
internal const val REQ_PERM_STORAGE = 1009
// 1010 = AttachmentHandler.REQ_PICK_FILE
internal const val REQ_PICK_CHAT_LORA = 1011
/** Android 13+ persistent notification permission (used by the chat API) */
internal const val REQ_NOTIF = 1020

// ---- Preference keys (collapsible sections + chat think) ----
internal const val KEY_UI_SETTINGS_OPEN = "uiSettingsOpen"
internal const val KEY_UI_ABOUT_OPEN = "uiAboutOpen"
/** Max images the tagger may see per turn (agent loop cap). */
internal const val MAX_TAG_ROUNDS = 2
// ---- think-mode toggle (global pref, model-independent) ----
internal const val KEY_CHAT_THINK = "chatThink"
/** Backend elegido en «Modo de backend» (false = CPU, true = GPU). Último usado (respaldo). */
internal const val KEY_BACKEND_GPU = "chatBackendGpu"
// ---- protocolos servidos por el servidor local (por defecto, todos) ----
internal const val KEY_API_OLLAMA = "apiProtoOllama"
internal const val KEY_API_ANTHROPIC = "apiProtoAnthropic"
internal const val KEY_API_RESPONSES = "apiProtoResponses"
internal const val KEY_API_LLAMACPP = "apiProtoLlamaCpp"

/** Prefijo de la preferencia **por modelo**: `chatBackendGpu:<archivo>`. */
internal const val KEY_BACKEND_GPU_PREFIX = "chatBackendGpu:"

/**
 * Backend recordado **por cada archivo de modelo**: elegir GPU para un modelo no debe imponerlo a
 * los demás. Si un modelo nunca se ha tocado se hereda el último backend usado, para no perder la
 * elección que había antes de existir esta preferencia.
 */
internal object BackendPrefs {
    fun clave(nombreArchivo: String): String = KEY_BACKEND_GPU_PREFIX + nombreArchivo

    /** `null` = este modelo no tiene preferencia propia. */
    fun elegido(porModelo: Boolean?, global: Boolean): Boolean = porModelo ?: global
}
// ---- modo embeddings (carga el GGUF con setEmbedding; sin KV cache) ----
internal const val KEY_CHAT_EMBEDDINGS = "chatEmbeddings"
// ---- embeddings: pooling type (MEAN/CLS/LAST) + normalize ----
internal const val KEY_CHAT_EMB_POOLING = "chatEmbPooling"
// ---- LoRA adapter para chat (.gguf) ----
internal const val KEY_CHAT_LORA_PATH = "chatLoraPath"
internal const val KEY_CHAT_LORA_SCALE = "chatLoraScale"

// ---- GPU experimental (Vulkan) opt-in + trial crash marker ----
internal const val KEY_GPU_EXPERIMENTAL = "gpuExperimental"
internal const val KEY_GPU_TRIAL = "gpuTrial"
internal const val KEY_GPU_TRIAL_AT = "gpuTrialAt"
/** Premium: GPU thread priority boost (THREAD_PRIORITY_URGENT_DISPLAY). */
internal const val KEY_GPU_PRIORITY = "gpuPriority"

// ---- Benchmark: endpoint por defecto (hardcoded) + override en Ajustes ----
internal const val DEFAULT_BENCH_ENDPOINT = "https://yumenode-bench.cjml555.workers.dev/api/report"
internal const val KEY_BENCH_ENDPOINT = "bench_endpoint"
internal const val KEY_APP_LANG = "appLang"
