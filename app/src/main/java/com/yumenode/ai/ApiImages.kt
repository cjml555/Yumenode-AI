package com.yumenode.ai

import java.util.Base64

/**
 * Imágenes que llegan por la API (`image_url` de OpenAI, bloques `image` de Anthropic).
 *
 * El servidor no puede adivinar: si el modelo cargado no ve, se responde **400 con el motivo** en vez
 * de descartar la imagen en silencio y contestar sobre nada.
 */
internal object ApiImages {

    /** Tipos que el proyector visual de llama.cpp acepta sin conversión. */
    val MIMES = setOf("image/jpeg", "image/png", "image/webp")

    /** Tope por imagen. Una foto de móvil en base64 ronda 2–4 MB; más que esto es un error. */
    const val MAX_BYTES = 8L * 1024 * 1024

    /** Tope de imágenes por petición: cada una ocupa su parte del contexto visual. */
    const val MAX_POR_PETICION = 4

    data class Cabecera(val mime: String, val base64: String)

    /**
     * Parte una data URL (`data:image/png;base64,AAAA…`) en tipo y carga.
     * Devuelve null si no es una data URL de imagen que sepamos decodificar.
     */
    fun cabecera(url: String): Cabecera? {
        val s = url.trim()
        if (!s.startsWith("data:", ignoreCase = true)) return null
        val coma = s.indexOf(',')
        if (coma <= 5) return null
        val meta = s.substring(5, coma)
        val datos = s.substring(coma + 1)
        if (!meta.endsWith(";base64", ignoreCase = true)) return null
        val mime = meta.dropLast(";base64".length).lowercase().trim()
        if (!valida(mime) || datos.isBlank()) return null
        return Cabecera(mime, datos)
    }

    fun valida(mime: String): Boolean = mime.lowercase() in MIMES

    /** Decodifica la carga de una cabecera ya validada. Lanza si el base64 está roto. */
    fun decodificar(base64: String): ByteArray = Base64.getMimeDecoder().decode(base64)

    /**
     * ¿Se puede usar esta imagen? Devuelve el motivo del rechazo o null si está bien.
     * Se comprueba el tamaño **después** de decodificar: en base64 no se sabe leyendo la cabecera.
     */
    fun problema(bytes: ByteArray, mime: String): String? = when {
        !valida(mime) -> "tipo de imagen no soportado: $mime (admite ${MIMES.joinToString()})"
        bytes.isEmpty() -> "la imagen llegó vacía"
        bytes.size > MAX_BYTES ->
            "imagen demasiado grande: ${bytes.size / 1048576} MB (máximo ${MAX_BYTES / 1048576} MB)"
        else -> null
    }
}
