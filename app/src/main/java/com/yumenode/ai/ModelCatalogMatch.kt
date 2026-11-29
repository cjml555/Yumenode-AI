package com.yumenode.ai

/**
 * Emparejar el nombre que pide un cliente (`ollama run qwen3:1.7b`) con el key del catálogo.
 *
 * Reglas, en este orden: coincidencia exacta (clave o nombre de archivo) y, si no, **una única**
 * coincidencia por contenido. Con varias candidatas no se elige: adivinar descargaría el modelo
 * equivocado, y son gigabytes.
 *
 * La comparación ignora mayúsculas, guiones, puntos y guiones bajos: `qwen3:1.7b` y
 * `qwen-3-1.7b-litert` tienen que encontrarse aunque se escriban distinto.
 */
internal object ModelCatalogMatch {

    /** Forma canónica: minúsculas, sin separadores ni extensión. */
    fun compacto(s: String): String = s.lowercase().trim()
        .removeSuffix(".gguf")
        .removeSuffix(".litertlm")
        .filter { it.isLetterOrDigit() }

    fun normalizar(s: String): String = compacto(s.substringBefore(':'))

    /** @param entradas pares (clave, nombreDelArchivo) */
    fun mejor(consulta: String, entradas: List<Pair<String, String>>): String? {
        val q = normalizar(consulta)
        if (q.isEmpty()) return null
        entradas.firstOrNull { (clave, archivo) ->
            compacto(clave) == q || compacto(archivo) == q
        }?.let { return it.first }

        // `qwen3:1.7b` pierde la talla al cortar en ':' — se usa como pista para desempatar.
        val talla = compacto(consulta.substringAfter(':', ""))
        val candidatos = entradas.filter { (clave, _) ->
            val n = compacto(clave)
            n.contains(q) && (talla.isEmpty() || n.contains(talla))
        }
        return if (candidatos.size == 1) candidatos[0].first else null
    }
}
