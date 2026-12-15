package com.yumenode.ai

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

internal const val CONNECTION_WORKERS = 4
internal const val CONNECTION_QUEUE_CAPACITY = 16

/** Bounded executor; callers close accepted sockets when execute() rejects a task. */
internal fun newApiConnectionExecutor(
    threadFactory: java.util.concurrent.ThreadFactory,
): java.util.concurrent.ThreadPoolExecutor = java.util.concurrent.ThreadPoolExecutor(
    CONNECTION_WORKERS,
    CONNECTION_WORKERS,
    0L,
    TimeUnit.MILLISECONDS,
    java.util.concurrent.ArrayBlockingQueue(CONNECTION_QUEUE_CAPACITY),
    threadFactory,
    java.util.concurrent.ThreadPoolExecutor.AbortPolicy(),
)

/** Authentication helpers for the LAN API. */
object ApiSecurity {
    private const val KEY_PREFIX = "sk-yumenode-"
    private val secureRandom = SecureRandom()

    /** Creates a 256-bit bearer key using URL-safe Base64 without padding. */
    fun newApiKey(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Ensures a nonblank key exists and persists a generated one before the server binds. */
    fun ensureApiKey(configuredKey: String?, persist: (String) -> Boolean): String? {
        configuredKey?.takeIf { it.isNotBlank() }?.let { return it }
        val generated = newApiKey()
        return generated.takeIf(persist)
    }

    /** Only a minimal health check and CORS preflight are public. */
    fun isAuthorized(method: String, path: String, authorization: String?, configuredKey: String?): Boolean {
        if (method.equals("OPTIONS", ignoreCase = true)) return true
        if (method.equals("GET", ignoreCase = true) && path == "/health") return true

        val expected = configuredKey?.takeIf { it.isNotBlank() } ?: return false
        val header = authorization?.trim() ?: return false
        if (header.length <= 7 || !header.regionMatches(0, "Bearer ", 0, 7, ignoreCase = true)) return false
        val supplied = header.substring(7).trim()
        if (supplied.isEmpty() || supplied.any(Char::isWhitespace)) return false

        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            supplied.toByteArray(Charsets.UTF_8),
        )
    }
}
