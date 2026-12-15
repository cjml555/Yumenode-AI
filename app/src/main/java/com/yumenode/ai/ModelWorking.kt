// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import android.content.Context

/**
 * Registro persistente de modelos cargados con éxito.
 *
 * Se escribe al terminar una carga correcta y se consulta para marcar como
 * "verificado en esta instalación" a un modelo. No sustituye al hash del
 * catálogo: eso es integridad del fichero, esto es uso real.
 */
object ModelWorking {
    private const val PREFS = "model_working"
    private const val KEY = "paths"

    /** Registra que [modelPath] se cargó sin error. */
    fun markWorking(context: Context, modelPath: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = ModelWorkingSet.from(prefs.getStringSet(KEY, null)).add(modelPath.substringAfterLast('/'))
        prefs.edit().putStringSet(KEY, ModelWorkingSet.encode(next)).apply()
    }

    fun isWorking(context: Context, modelPath: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ModelWorkingSet.from(prefs.getStringSet(KEY, null)).contains(modelPath.substringAfterLast('/'))
    }

    /** Borra el registro (útil al depurar o al cambiar de instalación). */
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
