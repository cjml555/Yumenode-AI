// Yumenode AI · (c) 2026 visitor257 · MIT License
package com.yumenode.ai

/**
 * Presets de muestreo por familia de modelo.
 *
 * Un Qwen y un Gemma no quieren la misma temperatura: los valores que hacen brillar a uno vuelven
 * repetitivo o incoherente al otro. Estos son puntos de partida razonables —los que publican las
 * propias familias o la comunidad de llama.cpp— no verdades: se pueden sobrescribir campo a campo
 * en cada petición.
 *
 * Solo se aplican a lo que el cliente **no** especifica. Si la petición trae `temperature`, ese
 * manda. Y `dry_multiplier: 0` desactiva DRY, que aquí viene encendido por defecto.
 */
object ModelPresets {

    /** Valores de muestreo de una familia. */
    data class Preset(
        val family: String,
        val temperature: Float,
        val topP: Float,
        val topK: Int,
        val minP: Float,
        val repeatPenalty: Float,
        /** DRY: 0 = desactivado. */
        val dryMultiplier: Float,
        val typicalP: Float? = null,
    )

    /** Nombre legible de la familia detectada, para mostrarlo en la UI. */
    fun familyOf(modelFileName: String?): String = presetFor(modelFileName).family

    /**
     * Familia por nombre de fichero. Es lo único que sabemos con certeza antes de leer metadatos,
     * así que se busca por subcadena sin distinguir mayúsculas; lo desconocido cae en `generic`.
     */
    fun presetFor(modelFileName: String?): Preset {
        val n = (modelFileName ?: "").lowercase()
        return when {
            n.contains("qwen3") -> Preset("Qwen3", 0.6f, 0.95f, 20, 0.0f, 1.05f, 0.8f)
            n.contains("qwen") -> Preset("Qwen2.5", 0.7f, 0.8f, 20, 0.0f, 1.05f, 0.8f)
            n.contains("gemma") -> Preset("Gemma", 1.0f, 0.95f, 64, 0.0f, 1.0f, 0.0f)
            n.contains("llama") -> Preset("Llama 3", 0.6f, 0.9f, 40, 0.0f, 1.1f, 0.8f)
            n.contains("mistral") || n.contains("mixtral") ->
                Preset("Mistral", 0.7f, 0.95f, 40, 0.0f, 1.1f, 0.8f)
            n.contains("phi") -> Preset("Phi", 0.7f, 0.9f, 40, 0.0f, 1.1f, 0.8f)
            n.contains("smollm") -> Preset("SmolLM", 0.7f, 0.95f, 40, 0.0f, 1.1f, 0.8f)
            else -> Preset("genérico", 0.7f, 0.95f, 40, 0.0f, 1.1f, 0.8f)
        }
    }

    /**
     * ¿Sirve [candidate] como draft de [target]? Solo si se llama «draft» y es de la **misma
     * familia**: un draft de otra familia no comparte tokenizador y la decodificación especulativa
     * solo produce rechazos o basura.
     */
    /**
     * ¿Este `mmproj` corresponde a este modelo? Se compara la **familia** del nombre: el proyector
     * de Qwen2-VL no sirve para Qwen2.5, y cargarlo mal produce respuestas inventadas.
     */
    fun coincideMmproj(modelo: String, mmproj: String): Boolean {
        if (!mmproj.startsWith("mmproj", true)) return false
        val m = normalizar(modelo)
        // "qwen2-vl-2b-instruct-q4_k_m" vs "mmproj-qwen2-vl-2b-f16": basta con que compartan la
        // familia y el tamaño; se exige familia + talla para no cruzar 2B con 7B.
        val familia = Regex("(qwen2-vl|qwen2\\.5-vl|llava|smolvlm|gemma-?3|minicpm-v|internvl)").find(m)?.value
            ?: return false
        if (!normalizar(mmproj).contains(familia)) return false
        val talla = Regex("(\\d+(?:\\.\\d+)?b)").find(m)?.value ?: return true
        return normalizar(mmproj).contains(talla)
    }

    private fun normalizar(s: String): String = s.lowercase().replace('_', '-')

    fun isCompatibleDraft(target: String?, candidate: String?): Boolean {
        if (target.isNullOrBlank() || candidate.isNullOrBlank()) return false
        if (!candidate.contains("draft", ignoreCase = true)) return false
        return presetFor(target).family == presetFor(candidate).family
    }

    /**
     * Dos números que la UI puede enseñar sin abrir un panel: qué familia se detectó y con qué se
     * está generando cuando el cliente no pide nada.
     */
    fun summary(modelFileName: String?): String {
        val p = presetFor(modelFileName)
        return "${p.family} · temp ${p.temperature} · top_p ${p.topP} · top_k ${p.topK}" +
            if (p.dryMultiplier > 0f) " · DRY ${p.dryMultiplier}" else ""
    }
}
