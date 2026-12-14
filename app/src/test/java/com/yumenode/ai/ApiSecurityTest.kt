package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiSecurityTest {
    @Test
    fun onlyGetHealthAndOptionsArePublic() {
        assertTrue(ApiSecurity.isAuthorized("GET", "/health", null, null))
        assertTrue(ApiSecurity.isAuthorized("OPTIONS", "/v1/chat/completions", null, null))
        assertFalse(ApiSecurity.isAuthorized("POST", "/health", null, null))
        assertFalse(ApiSecurity.isAuthorized("GET", "/", null, null))
        assertFalse(ApiSecurity.isAuthorized("GET", "/health/", null, null))
        assertFalse(ApiSecurity.isAuthorized("GET", "/v1/models", null, null))
    }

    @Test
    fun protectedRouteRequiresConfiguredKeyAndBearerHeader() {
        assertFalse(ApiSecurity.isAuthorized("POST", "/v1/chat/completions", null, null))
        assertFalse(ApiSecurity.isAuthorized("POST", "/v1/chat/completions", null, ""))
        assertFalse(ApiSecurity.isAuthorized("POST", "/v1/chat/completions", "secret", "secret"))
        assertFalse(ApiSecurity.isAuthorized("POST", "/v1/chat/completions", "Basic secret", "secret"))
        assertFalse(ApiSecurity.isAuthorized("POST", "/v1/chat/completions", "Bearer wrong", "secret"))
        assertTrue(ApiSecurity.isAuthorized("POST", "/v1/chat/completions", "Bearer secret", "secret"))
        assertTrue(ApiSecurity.isAuthorized("POST", "/v1/chat/completions", "bearer secret", "secret"))
    }

    @Test
    fun ensuresMissingOrBlankKeyIsPersistedButExistingKeyIsPreserved() {
        var persisted: String? = null
        val generated = ApiSecurity.ensureApiKey(null) { persisted = it; true }
        assertEquals(generated, persisted)
        assertTrue(generated != null && generated.length >= 50)

        persisted = null
        assertEquals(null, ApiSecurity.ensureApiKey(null) { false })
        assertTrue(persisted == null)

        persisted = null
        val fromBlank = ApiSecurity.ensureApiKey("  ") { persisted = it; true }
        assertEquals(fromBlank, persisted)

        persisted = null
        assertEquals("existing", ApiSecurity.ensureApiKey("existing") { persisted = it; true })
        assertTrue(persisted == null)
    }

    @Test
    fun failedPersistenceDoesNotReturnAnActiveKey() {
        assertEquals(null, ApiSecurity.ensureApiKey(null) { false })
    }

    @Test
    fun connectionExecutorHasFiniteQueueAndRejectsOverflow() {
        val executor = newApiConnectionExecutor { task -> Thread(task).apply { isDaemon = true } }
        val releaseWorkers = java.util.concurrent.CountDownLatch(1)
        val workersStarted = java.util.concurrent.CountDownLatch(CONNECTION_WORKERS)
        try {
            repeat(CONNECTION_WORKERS) {
                executor.execute {
                    workersStarted.countDown()
                    releaseWorkers.await()
                }
            }
            assertTrue(workersStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
            repeat(CONNECTION_QUEUE_CAPACITY) { executor.execute {} }
            assertEquals(CONNECTION_QUEUE_CAPACITY, executor.queue.size)
            try {
                executor.execute {}
                throw AssertionError("overflow task must be rejected")
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // Expected: the queue is bounded and the caller closes the accepted socket.
            }
        } finally {
            releaseWorkers.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun generatedKeysAreStrongAndUnique() {
        val first = ApiSecurity.newApiKey()
        val second = ApiSecurity.newApiKey()
        assertTrue(first.startsWith("sk-yumenode-"))
        assertTrue(first.length >= 50)
        assertFalse(first == second)
    }
}
