// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresión del catálogo de modelos.
 *
 * Los hashes y las URLs viven en código fuente y el compilador no los valida, así
 * que un hash de ejemplo (`a1b2c3d4e5f6...`) o una URL que no apunta al fichero
 * de la clave pasarían desapercibidos y las descargas fallarían con un mensaje
 * confuso. Estas comprobaciones se ejecutan en cada build.
 */
class ModelCatalogTest {

    private val sha256 = Regex("^[0-9a-f]{64}$")

    /** Token que usaron los hashes de ejemplo hasta 2026. */
    private val placeholderToken = "a1b2c3d4e5f6"

    private val catalog: Map<String, ModelDownloader.ModelInfo>
        get() = ModelDownloader.MODEL_CATALOG

    /** Nombre de fichero esperado para cada entrada, respetando remoteName. */
    private fun expectedFilename(filename: String, info: ModelDownloader.ModelInfo): String =
        info.remoteName ?: filename

    @Test
    fun theCatalogIsNotEmpty() {
        assertTrue("el catálogo está vacío: se romperían todas las descargas", catalog.isNotEmpty())
    }

    @Test
    fun everyChecksumIsASha256LowercaseHex() {
        val invalid = catalog.filterValues { info ->
            info.sha256 != null && !sha256.matches(info.sha256)
        }
        assertTrue(
            "checksums no válidos (deben ser 64 hex en minúsculas, o nulos): " +
                invalid.map { "${it.key} -> ${it.value.sha256}" },
            invalid.isEmpty(),
        )
    }

    @Test
    fun noPlaceholderTokenAppearsAnywhere() {
        val hits = catalog.entries.filter { (filename, info) ->
            listOf(filename, info.name, info.url, info.quantType, info.sha256, info.mmprojFile)
                .any { it?.contains(placeholderToken, ignoreCase = true) == true }
        }.map { it.key }
        assertTrue("quedan hashes o cadenas de ejemplo en el catálogo: $hits", hits.isEmpty())
    }

    @Test
    fun declaredRemoteNamesMatchTheirUrl() {
        // La clave del mapa es un identificador estable, no necesariamente el
        // nombre del fichero remoto (por eso existe remoteName). Cuando está
        // declarado, la URL debe terminar en él.
        val bad = catalog.entries.filter { (filename, info) ->
            val remote = info.remoteName ?: return@filter false
            !info.url.substringAfterLast('/').equals(remote, ignoreCase = true)
        }.map { it.key }
        assertTrue(
            "remoteName no coincide con el final de la URL: " +
                bad.map { "$it -> ${catalog.getValue(it).url}" },
            bad.isEmpty(),
        )
    }

    @Test
    fun everyEntryHasANonEmptyFileNameWithoutParentTraversal() {
        val bad = catalog.entries.filter { (_, info) ->
            info.url.isBlank() ||
                info.url.substringAfterLast('/').isBlank() ||
                info.url.contains("..")
        }.map { it.key }
        assertTrue("URLs vacías o con rutas inyectadas: $bad", bad.isEmpty())
    }

    @Test
    fun everyUrlIsOnAnAllowedHost() {
        val bad = catalog.filterValues { info ->
            val host = info.url.substringAfter("://", "").substringBefore('/')
            host !in setOf("huggingface.co", "hf-mirror.com")
        }.keys
        assertTrue(
            "host no permitido en el catálogo: " +
                bad.map { "$it -> ${catalog.getValue(it).url}" },
            bad.isEmpty(),
        )
    }

    @Test
    fun everyUrlHasAResolvePath() {
        val bad = catalog.filterValues { info -> "/resolve/" !in info.url }.keys
        assertTrue(
            "URL sin /resolve/ (no sería un fichero del repo): " +
                bad.map { "$it -> ${catalog.getValue(it).url}" },
            bad.isEmpty(),
        )
    }

    @Test
    fun everySizeIsPlausibleForAWeightsFile() {
        val bad = catalog.filterValues { info -> info.sizeBytes <= 100_000_000L }.keys
        assertTrue(
            "sizeBytes demasiado bajo (probable error de copia): " +
                bad.map { "$it -> ${catalog.getValue(it).sizeBytes}" },
            bad.isEmpty(),
        )
    }

    @Test
    fun noTwoEntriesShareTheSameUrl() {
        val duplicates = catalog.values.groupBy { it.url }.filterValues { it.size > 1 }.keys
        assertTrue("URLs duplicadas: $duplicates", duplicates.isEmpty())
    }

    @Test
    fun theVerifiedFlagMatchesTheHash() {
        // La bandera no puede afirmar integridad sin un hash real de 64 hex,
        // ni renunciar a él cuando existe.
        val bad = catalog.filter { (key, info) ->
            info.verified != (info.sha256 != null) ||
                (info.verified && !sha256.matches(info.sha256!!))
        }.map { it.key }
        assertTrue("flag de verificación inconsistente: $bad", bad.isEmpty())
    }

    @Test
    fun theCatalogIsMainlyVerified() {
        // Si alguien deja la mayoría de entradas sin hash, el build avisa aunque
        // cada checksum individual sea válido.
        val verified = catalog.values.count { it.sha256 != null }
        assertTrue("solo $verified de ${catalog.size} entradas con SHA-256", verified >= 30)
    }

    @Test
    fun theCatalogIsNotEmptyOrTruncated() {
        // Suelo, no cifra exacta: si alguien elimina entradas por accidente el
        // build falla; si añade modelos, no hay que tocar el test.
        assertTrue("el catálogo se ha reducido a ${catalog.size} entradas", catalog.size >= 30)
    }
}
