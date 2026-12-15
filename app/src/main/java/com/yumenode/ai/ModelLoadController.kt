// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import java.io.File
import android.app.Activity
import android.graphics.Color
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Engine
import com.yumenode.ai.draw.DrawPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.ladenthin.llama.LlamaModel
import android.util.Log
import net.ladenthin.llama.args.LogFormat

/**
 * Controlador de carga/descarga de modelos de lenguaje.
 *
 * Extraído de MainActivity: `toggleLoad`, `unloadModel`, `enableLlamaLog`.
 * Mantiene toda la lógica de selección de backend (LiteRT vs llama.cpp),
 * manejo de GPU, y limpieza de estado al descargar.
 */
class ModelLoadController(private val host: ModelLoadHost) : ThemeAliases {

    override val palette: YumenodeTheme get() = host.palette

    /** Cargar el modelo seleccionado o descargar si ya hay uno cargado. */
    fun toggleLoad() {
        if (host.engine != null || host.llamaModel != null) {
            unloadModel()
            return
        }
        val path = host.modelPath
            ?: run { host.toast(host.activity.getString(R.string.s_175)); return }
        val isGguf = ModelLoadDecision.isGguf(path)
        val backendName = host.backendSpinner.selectedItem.toString()
        val thinking = host.thinkCheck.isChecked
        host.applyBusy(true)
        host.setStatus(host.activity.getString(R.string.s_127), C_WARN)
        host.progressBar.visibility = android.view.View.VISIBLE
        host.progressBar.isIndeterminate = true
        host.scope.launch(Dispatchers.IO) {
            try {
                if (isGguf) {
                    host.enableLlamaLog()
                    loadGguf(path, backendName, thinking)
                } else {
                    loadLiteRt(path, backendName, thinking)
                }
                host.activity.runOnUiThread {
                    host.loadButton.text = host.activity.getString(R.string.s_062)
                    host.loadButton.background =
                        host.activity.rounded(C_SOFT_BTN2, 12, strokeDp = 1, strokeColor = C_BORDER)
                    host.loadButton.setTextColor(C_TEXT)
                    host.drawPage?.llmLoaded = true
                    host.updateThinkEnabled()
                    host.addSystemHint(host.activity.getString(R.string.s_077))
                }
            } catch (e: Throwable) {
                host.activity.runOnUiThread {
                    host.setStatus(host.activity.getString(R.string.s_058), C_ERR)
                    host.toast(host.activity.getString(R.string.v_016, e.message))
                }
            } finally {
                host.activity.runOnUiThread {
                    host.progressBar.visibility = android.view.View.GONE
                    host.progressBar.isIndeterminate = false
                    host.applyBusy(false)
                }
            }
        }
    }

    /** Descargar el modelo actualmente cargado. */
    fun unloadModel() {
        try { host.engine?.close() } catch (_: Throwable) {}
        try { host.llamaModel?.close() } catch (_: Throwable) {}
        ChatCore.release()
        host.engine = null
        host.llamaModel = null
        host.markModelUnloaded()
        host.modelSupportsThinking = true
        host.tagReturnIdx = 0
        host.conversation = null
        host.convThinking = null
        host.visionOk = false
        host.drawPage?.llmLoaded = false
        host.loadButton.text = host.activity.getString(R.string.s_060)
        host.loadButton.background = host.activity.rounded(C_PRIMARY, 12)
        host.loadButton.setTextColor(Color.WHITE)
        host.setStatus(host.activity.getString(R.string.s_079), C_IDLE)
        host.addSystemHint(host.activity.getString(R.string.s_080))
        host.updateThinkEnabled()
    }

    /** Habilitar log nativo de llama.cpp (best effort; sin fallar si el runtime no lo soporta). */
    fun enableLlamaLog() {
        try {
            LlamaModel.setLogger(LogFormat.TEXT) { _, msg ->
                Log.i("LlamaCpp", msg)
            }
        } catch (_: Throwable) {
            // Si el runtime no lo soporta, se sigue sin log.
        }
    }

    // ── carga GGUF (llama.cpp) ──

    /** Memoria disponible según el sistema (`MemAvailable`, no `MemFree`), o 0 si no se puede leer. */
    private fun availableMemoryBytes(): Long = runCatching {
        java.io.File("/proc/meminfo").readLines()
            .firstOrNull { it.startsWith("MemAvailable:") }
            ?.let { linea -> linea.filter { it.isDigit() }.toLongOrNull()?.times(1024) }
    }.getOrNull() ?: 0L

    /**
     * Decide en qué backend se carga de verdad: si lo pedido no cabe en memoria, se baja a CPU y se
     * avisa; si no cabe ni en CPU, se cancela. Morir a mitad de la respuesta es peor que un aviso.
     *
     * @return el backend con el que cargar, o null si no cabe de ninguna forma
     */
    private fun backendConMemoria(path: String, backendName: String, isGguf: Boolean): String? {
        val bytes = java.io.File(path).length()
        val libre = availableMemoryBytes()
        val quiereGpu = ModelLoadDecision.wantsGpu(backendName)
        if (ModelLoadDecision.fitsInMemory(bytes, libre, isGguf, quiereGpu)) return backendName
        if (quiereGpu && ModelLoadDecision.fitsInMemory(bytes, libre, isGguf, onGpu = false)) {
            android.util.Log.w(
                "YumenodeMem",
                "no cabe en GPU (${bytes / 1048576} MB, libre ${libre / 1048576} MB): se usa CPU",
            )
            val mbModelo = (bytes / 1048576).toInt()
            val mbLibres = (libre / 1048576).toInt()
            host.activity.runOnUiThread {
                host.toast(host.activity.getString(R.string.s_mem_gpu_fallback, mbModelo, mbLibres))
            }
            return InferencePerfProfile.BACKEND_CPU
        }
        android.util.Log.e(
            "YumenodeMem",
            "no cabe ni en CPU (${bytes / 1048576} MB, libre ${libre / 1048576} MB)",
        )
        host.activity.runOnUiThread {
            host.toast(host.activity.getString(
                R.string.s_mem_no_cabe, (bytes / 1048576).toInt(), (libre / 1048576).toInt(),
            ))
        }
        return null
    }

    /**
     * Busca un GGUF «draft» emparejado con el modelo: mismo directorio, nombre con `draft` y **misma
     * familia** (un draft de otra familia no comparte tokenizador y solo añade errores). Si no hay
     * ninguno, se carga sin decodificación especulativa — nunca se adivina.
     */
    /**
     * Proyector visual emparejado con el modelo, si el usuario no eligió uno: se busca en
     * `files/mmproj` un `mmproj*.gguf` cuya familia coincida con la del modelo **y solo uno**.
     * Con dos candidatos no se adivina: cargar el proyector equivocado da respuestas inventadas.
     */
    private fun mmprojAuto(modelPath: String): String? {
        val dir = File(host.activity.filesDir, "mmproj")
        val candidatos = dir.listFiles { f: File -> f.isFile && f.name.endsWith(".gguf", true) }
            ?.filter { ModelPresets.coincideMmproj(modelPath.substringAfterLast('/'), it.name) }
            ?.sortedBy { it.name }
            .orEmpty()
        if (candidatos.isEmpty()) return null
        if (candidatos.size > 1) {
            android.util.Log.w(
                "YumenodeVision",
                "varios mmproj encajan con el modelo: ${candidatos.joinToString { it.name }}; no se elige ninguno",
            )
            return null
        }
        android.util.Log.i("YumenodeVision", "mmproj emparejado: ${candidatos[0].name}")
        return candidatos[0].absolutePath
    }

    private fun draftFor(modelPath: String): String? {
        val m = File(modelPath)
        val candidato = m.parentFile?.listFiles { f ->
            f.isFile && f.name.endsWith(".gguf", true) &&
                ModelPresets.isCompatibleDraft(m.name, f.name)
        }?.firstOrNull()
        if (candidato != null) {
            android.util.Log.i("YumenodeDraft", "draft emparejado: ${candidato.name} para ${m.name}")
        }
        return candidato?.absolutePath
    }

    private fun loadGguf(path: String, backendNameIn: String, thinking: Boolean) {
        val backendName = backendConMemoria(path, backendNameIn, isGguf = true) ?: return
        host.enableLlamaLog()
        val cpus = InferConfig.threads(host.activity)
        val gpuWanted = ModelLoadDecision.wantsGpu(backendName)
        val gpuAllowed = GpuSupport.gpuAllowed(host.chatPrefs())
        val gpuLayers = ModelLoadDecision.gpuLayers(backendName, gpuAllowed)
        if (gpuLayers != 0) GpuTrial.begin(host.chatPrefs())
        val params = ModelLoadSpecs.llamaParams(
            path = path,
            ctxSize = host.chatParams.ctx(),
            maxOut = host.chatParams.maxOut(),
            threads = cpus,
            mmprojPath = host.mmprojPath ?: mmprojAuto(path),
            gpuLayers = gpuLayers,
            cacheTypeK = KvCacheConfig.type(host.activity),
            cacheTypeV = KvCacheConfig.type(host.activity),
            embeddings = host.prefBool(KEY_CHAT_EMBEDDINGS, false),
            poolingType = host.chatEmbPooling,
            loraPath = host.chatLoraPath,
            loraScale = host.chatLoraScale,
            slotSavePath = File(host.activity.filesDir, "slots").apply { mkdirs() }.absolutePath,
            draftPath = draftFor(path),
        )
        val m = LlamaModel(params)
        val vok = try { m.supportsVision() } catch (_: Throwable) { false }
        val onGpu =
            ModelLoadDecision.actuallyOnGpu(backendName, GpuSupport.isVulkanBuiltIn(), gpuAllowed)
        host.activity.runOnUiThread {
            host.llamaModel = m
            GpuTrial.clear(host.chatPrefs())
            host.visionOk = vok
            ChatCore.attachGguf(
                m, path.substringAfterLast('/'), vok,
                backend = "llama.cpp " + if (onGpu) "Vulkan" else "CPU",
            )
            ChatCore.attachSlotDir(File(host.activity.filesDir, "slots"), path.substringAfterLast('/'))
            ChatCore.setGpuPriority(host.prefBool(KEY_GPU_PRIORITY, false))
            host.modelSupportsThinking =
                host.guessSupportsThinking(path.substringAfterLast('/'))
            host.markModelLoaded(path)
            ModelWorking.markWorking(host.activity, path)
            host.tagReturnIdx = 0
            host.conversation = null
            host.convThinking = null
            host.setStatus(
                when {
                    onGpu -> host.activity.getString(R.string.s_078_gpu)
                    host.prefBool(KEY_CHAT_EMBEDDINGS, false) ->
                        host.activity.getString(R.string.s_078_emb)
                    else -> host.activity.getString(R.string.s_078)
                },
                C_OK,
            )
            if (gpuWanted && !onGpu) {
                host.toast(
                    host.activity.getString(
                        if (GpuSupport.isVulkanBuiltIn()) R.string.s_560 else R.string.s_016,
                    )
                )
            }
        }
    }

    // ── carga LiteRT (Engine) ──

    private fun loadLiteRt(path: String, backendNameIn: String, thinking: Boolean) {
        val backendName = backendConMemoria(path, backendNameIn, isGguf = false) ?: return
        val gpuWanted = ModelLoadDecision.wantsGpu(backendName)
        // Cinturón y tirantes: el motor rechaza la carga si el directorio no existe.
        val cacheDir = host.appCacheDir.apply { mkdirs() }
        if (!cacheDir.isDirectory) {
            android.util.Log.e("YumenodeLiteRt", "caché no utilizable: ${cacheDir.absolutePath}")
        }
        android.util.Log.i("YumenodeLiteRt", "cargando con caché en ${cacheDir.absolutePath}")
        var usedBackendName = backendName
        val vok = host.probeVision(path)
        val cfg = ModelLoadSpecs.engineConfig(
            path = path,
            maxTokens = host.chatParams.ctx(),
            gpuWanted = gpuWanted,
            visionOk = vok,
            maxImages = AttachmentHandler.MAX_ATTACH,
            cacheDir = cacheDir.absolutePath,
        )
        val eng: Engine = try {
            val g = Engine(cfg)
            g.initialize()
            g
        } catch (e: Throwable) {
            if (!gpuWanted) throw e
            host.activity.runOnUiThread {
                host.toast(host.activity.getString(R.string.s_335))
            }
            usedBackendName = "CPU"
            val cpu = Engine(
                ModelLoadSpecs.cpuEngineConfig(
                    path = path,
                    maxTokens = host.chatParams.ctx(),
                    visionOk = vok,
                    maxImages = AttachmentHandler.MAX_ATTACH,
                    cacheDir = cacheDir.absolutePath,
                )
            )
            cpu.initialize()
            cpu
        }
        val conv =
            eng.createConversation(host.inferenceBuilder.configFor(host.currentSession, thinking))
        host.activity.runOnUiThread {
            host.engine = eng
            host.llamaModel = null
            ChatCore.attachLiteRt(
                eng, path.substringAfterLast('/'), vok,
                backend = "LiteRT-LM " + usedBackendName,
                thinkingSupported = host.probeThinking(path),
            )
            ChatCore.setGpuPriority(host.prefBool(KEY_GPU_PRIORITY, false))
            host.modelSupportsThinking = host.probeThinking(path)
            host.markModelLoaded(path)
            ModelWorking.markWorking(host.activity, path)
            host.tagReturnIdx = 0
            host.conversation = conv
            host.convThinking = thinking
            host.visionOk = vok
            host.convDrawCapable = host.drawCapable
            host.setStatus(
                host.activity.getString(R.string.v_015, usedBackendName),
                C_OK,
            )
        }
    }
}