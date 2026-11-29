package com.yumenode.ai

/**
 * Qué funciones están disponibles.
 *
 * Hubo dos APK (free y premium) y esto discriminaba por `BuildConfig.FLAVOR`. Ahora la app es una
 * sola y **todo está incluido**: se conserva el objeto porque la interfaz pregunta por él y porque
 * deja un único sitio donde decidir si algo se limita en el futuro.
 */
object FeatureToggleManager {
    /** Ya no existen dos versiones: la única que hay trae todo. */
    val isPremium: Boolean
        get() = true

    /** --- Cloud / Sync --- */
    val enableCloudSync: Boolean
        get() = true

    /** --- Batch Generation --- */
    val enableBatchGeneration: Boolean
        get() = true

    /** --- Advanced Benchmark --- */
    val enableAdvancedBenchmark: Boolean
        get() = true

    /** --- Session Export --- */
    val enableSessionExport: Boolean
        get() = true

    /** --- Usage Analytics --- */
    val enableUsageAnalytics: Boolean
        get() = true

    /** --- Custom Prompts --- */
    val enableCustomPrompts: Boolean
        get() = true

    /** --- Multi-device API --- */
    val enableMultiDeviceAPI: Boolean
        get() = true

    /** --- Priority GPU --- */
    val enablePriorityGPU: Boolean
        get() = true

    /** --- Cluster router --- */
    val enableClusterRouter: Boolean
        get() = true
}

/** Enum para que el código sea auto-documentado y fácil de refactorizar. */
enum class Feature {
    enableCloudSync,
    enableBatchGeneration,
    enableAdvancedBenchmark,
    enableSessionExport,
    enableUsageAnalytics,
    enableCustomPrompts,
    enableMultiDeviceAPI,
    enablePriorityGPU
}
