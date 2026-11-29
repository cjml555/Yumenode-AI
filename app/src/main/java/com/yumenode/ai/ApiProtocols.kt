package com.yumenode.ai

/**
 * Familias de protocolo que sirve el servidor local.
 *
 * Todas comparten **el mismo** servidor y el mismo `when` de despacho: apagar una no ahorra CPU —el
 * coste es comparar cadenas por petición—, pero cierra superficie y evita que un cliente use un
 * camino que el usuario no quiere.
 */
internal object ApiProtocols {

    enum class Familia { OPENAI, LLAMACPP, OLLAMA, ANTHROPIC, RESPONSES }

    /** Familia de una ruta. Lo que no se reconoce se trata como OpenAI-compatible. */
    fun familia(path: String): Familia = when {
        path == "/api" || path.startsWith("/api/") -> Familia.OLLAMA
        path == "/v1/messages" || path.startsWith("/v1/messages/") -> Familia.ANTHROPIC
        path == "/v1/responses" || path.startsWith("/v1/responses/") -> Familia.RESPONSES
        path == "/infill" || path == "/tokenize" || path == "/detokenize" || path == "/props" ->
            Familia.LLAMACPP
        else -> Familia.OPENAI
    }

    /**
     * ¿Se atiende esta ruta con los interruptores actuales?
     *
     * `/health` y `/` nunca se apagan: son el latido que usan la app y cualquier comprobación de que
     * el servicio vive. OpenAI-compatible tampoco, que es la base de todo lo demás.
     */
    fun permitido(
        method: String,
        path: String,
        ollama: Boolean = true,
        anthropic: Boolean = true,
        responses: Boolean = true,
        llamacpp: Boolean = true,
    ): Boolean {
        if (path == "/health" || path == "/") return true
        return when (familia(path)) {
            Familia.OPENAI -> true
            Familia.LLAMACPP -> llamacpp
            Familia.OLLAMA -> ollama
            Familia.ANTHROPIC -> anthropic
            Familia.RESPONSES -> responses
        }
    }
}
