// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
package com.yumenode.ai

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ThinkingConfig
import com.yumenode.ai.draw.DrawPage
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Lógica de sesiones de chat y render de turnos (borbujas, tarjetas de respuesta).
 *
 * Extraída tal cual de MainActivity: mismo orden de mensajes, mismos textos e IDs
 * de vistas. Solo recibe [ChatSessionHost]; el resto de la Activity queda fuera.
 * [ChatCore] ya cubre texto/stream: aquí no se duplica ninguna lógica de él.
 */

class ChatSessionController(private val host: ChatSessionHost) : ThemeAliases {
    override val palette: YumenodeTheme get() = host.palette

    private val activity get() = host.activity

    // ---- delegación al host: MainActivity conserva las vistas y el estado ----
    private val sessionManager get() = host.sessionsManager
    private val sessions get() = host.sessionItems
    private var current get() = host.currentSession
        set(v) { host.currentSession = v }
    private var engine get() = host.loadedEngine
        set(v) { host.loadedEngine = v }
    private var conversation get() = host.loadedConversation
        set(v) { host.loadedConversation = v }
    private val llamaModel get() = host.loadedLlama
    private val inferenceParamsBuilder get() = host.inferenceBuilder
    private val chatParams get() = host.modelChatParams
    private val attachmentHandler get() = host.attachments
    private val markwonFull get() = host.markdownFull
    private val chatContainer get() = host.chatViews
    private val chatScrollManager get() = host.scrollManager
    private val thinkCheck get() = host.thinkingBox
    private val sendButton get() = host.sendView
    private val loadButton get() = host.loadView
    private val inputEdit get() = host.chatInput
    private var busy get() = host.isBusy
        set(v) { host.isBusy = v }
    private var convThinking get() = host.thinkingState
        set(v) { host.thinkingState = v }
    private var convDrawCapable get() = host.drawCapableState
        set(v) { host.drawCapableState = v }
    private val drawerOpen get() = host.drawerIsOpen
    private val canDrawFromChat get() = host.drawCapable
    private val markwonStream get() = host.markwonStream
    private var genJob get() = host.genJob
        set(v) { host.genJob = v }
    private val scope get() = host.scope

    private fun getString(id: Int, vararg args: Any?) = activity.getString(id, *args)
    private fun toast(msg: String) = host.toast(msg)
    private fun dp(v: Int) = activity.dp(v)
    private fun rounded(color: Int, radiusDp: Int, strokeDp: Int = 0, strokeColor: Int = 0) =
        activity.rounded(color, radiusDp, strokeDp, strokeColor)
    private fun matchWrap(top: Int = 0) = activity.matchWrap(top)
    private fun refreshDrawer() = host.refreshSessionDrawer()
    private fun doSend() = host.sendMessage()
    private fun readChatImage(name: String) = host.readChatImageAt(name)
    private fun bitmapToJpeg(bmp: Bitmap, quality: Int = 88) = host.bitmapToJpegFor(bmp, quality)
    private fun showImageFullscreen(bmp: Bitmap) = host.showChatFullscreen(bmp)
    private fun showImageMenu(bmp: Bitmap, name: String) = host.showChatImageMenuFor(bmp, name)
    private fun attachImageBubble(ai: AiArea, bmp: Bitmap, name: String) = host.attachChatBubble(ai, bmp, name)

    /** Pull text out of a LiteRT message (delegates to ChatCore, no duplication). */
    fun extractText(m: Message): String = ChatCore.messageText(m)

    /**
     * LiteRT's streaming fragment semantics differ across versions (incremental vs. cumulative); compatibility logic lives in ChatCore.
     * (Comment matches the original MainActivity version.)
     */
    fun mergeStreamDelta(cur: String, delta: String): String = ChatCore.mergeStream(cur, delta)

    fun setStoppingUi(stop: Boolean) {
        sendButton.contentDescription =
            activity.getString(if (stop) R.string.s_a11y_stop else R.string.s_a11y_send)
        if (stop) {
            sendButton.text = "■"
            sendButton.textSize = 16f
            sendButton.background = rounded(C_ERR, 22)
        } else {
            sendButton.text = "↑"
            sendButton.textSize = 19f
            sendButton.background = rounded(C_PRIMARY, 22)
        }
        sendButton.isEnabled = true
        sendButton.alpha = 1f
    }
    fun newSession() {
        if (busy) { toast(getString(R.string.s_144)); return }
        sessionManager.save()
        val s = ChatSession(System.currentTimeMillis(), getString(R.string.s_109))
        sessions += s
        current = s
        ChatCore.slotSessionId = s.id
        restoreSession()
        // Un chat nuevo empieza en blanco: el borrador (o el texto compartido)
        // que quedó en la caja de entrada pertenece a la conversación anterior.
        if (inputEdit.text?.isNotEmpty() == true) inputEdit.setText("")
        sessionManager.save()
        toast(getString(R.string.s_095))
    }
    fun switchTo(s: ChatSession) {
        if (s === current) return
        if (busy) { toast(getString(R.string.s_144)); return }
        // Al cambiar de conversación se guarda el KV de la anterior: al volver, se restaura.
        if (ChatCore.supportsJsonSchema()) {
            val leaving = current.id
            host.scope.launch(kotlinx.coroutines.Dispatchers.IO) { ChatCore.saveSlotFor(leaving) }
        }
        sessionManager.save()
        current = s
        ChatCore.slotSessionId = s.id
        // El KV en memoria es el de la conversación anterior: al volver, se restaura el suyo.
        ChatCore.invalidateSlotRestore(s.id)
        restoreSession()
        sessionManager.save()
    }
    fun confirmDeleteSession(s: ChatSession) {
        if (sessions.size <= 1) {
            AlertDialog.Builder(activity)
                .setTitle(getString(R.string.s_139))
                .setMessage(getString(R.string.s_187))
                .setPositiveButton(getString(R.string.s_136)) { _, _ ->
                    s.turns.clear()
                    s.title = getString(R.string.s_109)
                    restoreSession()
                    sessionManager.save()
                    if (drawerOpen) refreshDrawer()
                    toast(getString(R.string.s_101))
                }
                .setNegativeButton(getString(R.string.s_066), null)
                .show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(getString(R.string.s_054))
            .setMessage(s.title)
            .setPositiveButton(getString(R.string.s_050)) { _, _ ->
                val wasCurrent = s === current
                sessions.remove(s)
                if (wasCurrent) {
                    current = sessions.last()
                    ChatCore.slotSessionId = current.id
                    restoreSession()
                }
                sessionManager.save()
                if (drawerOpen) refreshDrawer()
                toast(getString(R.string.s_086))
            }
            .setNegativeButton(getString(R.string.s_066), null)
            .show()
    }
    fun rebuildConversation(silent: Boolean = false, dropLast: Boolean = false) {
        val eng = engine ?: return
        val thinking = thinkCheck.isChecked
        try { conversation?.close() } catch (_: Throwable) {}
        conversation = try {
            eng.createConversation(inferenceParamsBuilder.configFor(current, thinking, dropLast = dropLast))
        } catch (e: Throwable) {
            toast(getString(R.string.v_017, (e.message)))
            eng.createConversation(
                ConversationConfig(
                    thinkingConfig = ThinkingConfig(enableThinking = thinking, thinkingTokenBudget = chatParams.thinkBudgetOrUnlimited())
                )
            )
        }
        convThinking = thinking
        convDrawCapable = canDrawFromChat
        if (!silent) {
            addSystemHint(
                if (thinking) getString(R.string.s_204)
                else getString(R.string.s_085)
            )
        }
    }
    fun restoreSession(showHint: Boolean = true) {
        try { conversation?.close() } catch (_: Throwable) {}
        conversation = null
        convThinking = null
        val eng = engine
        if (eng != null && llamaModel == null) {
            val thinking = thinkCheck.isChecked
            conversation = eng.createConversation(inferenceParamsBuilder.configFor(current, thinking))
            convThinking = thinking
            convDrawCapable = canDrawFromChat
        }
        chatContainer.removeAllViews()
        chatScrollManager?.resetForRebuild()
        if (current.turns.isEmpty()) {
            if (showHint) {
                addSystemHint(getString(R.string.s_032) +
                    getString(R.string.s_033))
            }
        } else {
            for (t in current.turns) renderTurn(t)
        }
        chatScrollManager?.scrollToBottom(force = true)
    }
    fun regenerate(turn: QaTurn) {
        if (busy) {
            toast(getString(R.string.s_144))
            return
        }
        val idx = current.turns.indexOf(turn)
        if (idx < 0) return
        val text = turn.user
        // Faithful resend: restore the images and files this round carried, otherwise "regenerate" degenerates to a text-only question
        val imgNames = turn.userImage?.split("|")?.filter { it.isNotEmpty() } ?: emptyList()
        val imgPairs = imgNames.mapNotNull { n ->
            readChatImage(n)?.let { bmp -> bmp to bitmapToJpeg(bmp) }
        }
        val fNames = turn.userFile?.split("|")?.filter { it.isNotEmpty() } ?: emptyList()
        val dropped = current.turns.size - idx - 1
        while (current.turns.size > idx) current.turns.removeAt(current.turns.size - 1)
        restoreSession(showHint = false)
        if (dropped > 0) toast(getString(R.string.v_018, (dropped)))
        attachmentHandler.clearPendingImages()
        attachmentHandler.clearPendingFiles()
        for (p in imgPairs) attachmentHandler.addPendingImage(p.first, p.second)
        // Files: restore the previous round's raw content into the attachment bar (same path as a normal send)
        val restored = attachmentHandler.restoreFiles(turn.fileStore)
        if (restored > 0) toast(getString(R.string.s_320, (restored)))
        else if (fNames.isNotEmpty()) toast(getString(R.string.s_321))
        inputEdit.setText(text)
        doSend()
    }
    fun renderTurn(t: QaTurn) {
        val names = t.userImage?.split("|")?.filter { it.isNotEmpty() } ?: emptyList()
        val files = t.userFile?.split("|")?.filter { it.isNotEmpty() } ?: emptyList()
        if (names.isEmpty()) {
            addUserBubble(t.user, emptyList(), files)
        } else {
            addUserBubble(t.user, names.mapNotNull { readChatImage(it) }, files)
        }
        val ai = addAiArea { regenerate(t) }
        val imgName = t.image
        if (imgName != null) {
            val bmp = readChatImage(imgName)
            if (bmp != null) attachImageBubble(ai, bmp, imgName) else ai.answer.text = getString(R.string.s_003)
        }
        if (t.thought.isNotEmpty()) {
            ai.thoughtBox.visibility = View.VISIBLE
            ai.thoughtBody.text = t.thought
            ai.thoughtHeader.text = getString(R.string.s_205)
        }
        if (t.answer.isNotEmpty()) {
            markwonFull.setMarkdown(ai.answer, t.answer)
        } else {
            ai.answer.text = getString(R.string.s_005)
            ai.answer.setTextColor(C_SUBTEXT)
        }
    }
    fun addAiArea(onRegen: (() -> Unit)? = null): AiArea {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(C_CARD, 16)
            elevation = dp(1).toFloat()
        }

        val thoughtBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(C_THOUGHT_BG, 10)
            visibility = View.GONE
        }
        val thoughtHeader = TextView(activity).apply {
            text = getString(R.string.s_205)
            textSize = 12.5f
            setTextColor(C_THOUGHT_TEXT)
            typeface = Typeface.DEFAULT_BOLD
            isClickable = true
        }
        val thoughtBody = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(C_THOUGHT_TEXT)
            setLineSpacing(dp(2).toFloat(), 1f)
            visibility = View.GONE
        }
        thoughtHeader.setOnClickListener {
            val show = thoughtBody.visibility != View.VISIBLE
            thoughtBody.visibility = if (show) View.VISIBLE else View.GONE
            thoughtHeader.text = if (show) getString(R.string.s_206) else getString(R.string.s_205)
            if (show) chatScrollManager?.scrollToBottom()
        }
        thoughtBox.addView(thoughtHeader, matchWrap())
        thoughtBox.addView(thoughtBody, matchWrap().apply { topMargin = dp(6) })
        wrap.addView(thoughtBox, matchWrap())

        val answer = TextView(activity).apply {
            textSize = 16f
            setTextColor(C_TEXT)
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
            // Do not set isFocusable = false: that would override the focus attributes set by setTextIsSelectable,
            // breaking long-press select/copy. Keyboard-focus stealing is handled by the focus guards in renderAnswer/renderThought.
        }
        wrap.addView(answer, matchWrap().apply { topMargin = dp(4) })

        // "Regenerate": drop this round (and everything after it) and re-ask
        val regenButton = TextView(activity).apply {
            text = getString(R.string.s_031)
            textSize = 12.5f
            setTextColor(C_PRIMARY)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, 0)
            isClickable = true
            isFocusable = false
            visibility = if (onRegen != null) View.VISIBLE else View.GONE
            setOnClickListener { onRegen?.invoke() }
        }
        wrap.addView(regenButton, matchWrap())

        chatContainer.addView(wrap, matchWrap().apply {
            topMargin = dp(8)
            bottomMargin = dp(2)
        })
        chatScrollManager?.scrollToBottom()
        return AiArea(wrap, thoughtBox, thoughtHeader, thoughtBody, answer, regenButton)
    }
    fun addUserBubble(text: String, images: List<Bitmap> = emptyList(), files: List<String> = emptyList()) {
        if (files.isNotEmpty()) {
            val strip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            for (nm in files) {
                strip.addView(TextView(activity).apply {
                    // Must write this.text: the function's `text` parameter would shadow TextView.text
                    this.text = "📄 $nm"
                    textSize = 12f
                    setTextColor(C_TEXT)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    background = rounded(C_PRIMARY_SOFT, 12)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) })
            }
            chatContainer.addView(strip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
        }
        if (images.isNotEmpty()) {
            val strip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val w = if (images.size == 1) dp(160) else dp(112)
            for (b in images) {
                strip.addView(ImageView(activity).apply {
                    setImageBitmap(b)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    isClickable = true
                    setOnClickListener { showImageFullscreen(b) }
                    setOnLongClickListener {
                        showImageMenu(b, "ponko_${System.currentTimeMillis()}.png"); true
                    }
                }, LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(6)
                })
            }
            chatContainer.addView(strip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
        }
        if (text.isEmpty()) {
            chatScrollManager?.scrollToBottom()
            return
        }
        val tv = TextView(activity).apply {
            this.text = text
            textSize = 15.5f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = rounded(C_PRIMARY, 16)
            elevation = dp(1).toFloat()
        }
        chatContainer.addView(tv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END
            leftMargin = dp(56)
            topMargin = dp(8)
            bottomMargin = dp(2)
        })
        chatScrollManager?.scrollToBottom()
    }
    fun addSystemHint(text: String) {
        chatContainer.addView(TextView(activity).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(C_SUBTEXT)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }, matchWrap())
        chatScrollManager?.scrollToBottom()
    }
    fun applyBusy(b: Boolean) {
        busy = b
        loadButton.isEnabled = !b
        loadButton.alpha = if (b) 0.5f else 1f
        // Input box is not disabled during generation: keep typing (the send button then reads "stop", just not sending)
    }

    /** Set status with color (e.g., WARN, OK, IDLE, ERROR) */
    fun setStatus(text: String, color: Int) {
        host.setStatus(text, color)
    }

    /** Draw chat response from prompt, using host for UI and host for rendering */
    fun doDrawFromChat(prompt: String, dpg: DrawPage) {
        if (busy) { toast(getString(R.string.s_133)); return }
        val turn = QaTurn(prompt)
        current.turns += turn
        if (ChatSendLogic.isPlaceholderTitle(current.title, getString(R.string.s_109))) {
            current.title = ChatSendLogic.computeSeedTitle(
                text = prompt,
                firstFileName = null,
                defaultTitle = current.title,
                isPlaceholderTitle = true,
            )
            refreshDrawer()
        }

        inputEdit.setText("")
        addUserBubble(prompt)
        chatScrollManager?.jumpToBottom()
        applyBusy(true)
        setStoppingUi(true)
        setStatus(getString(R.string.s_166), C_WARN)

        val ai = addAiArea()
        ai.regenButton.visibility = View.GONE
        markwonStream.setMarkdown(ai.answer, getString(R.string.s_202))

        genJob = scope.launch {
            var curStep = 0
            var totalStep = 0
            val drawStartedAt = System.currentTimeMillis()
            val ticker = scope.launch {
                while (true) {
                    kotlinx.coroutines.delay(1000)
                    val sec = (System.currentTimeMillis() - drawStartedAt) / 1000
                    val stepInfo = if (totalStep > 0) getString(R.string.v_019, curStep, totalStep) else ""
                    markwonStream.setMarkdown(ai.answer, getString(R.string.v_020, stepInfo, sec))
                }
            }
            try {
                val img = dpg.generateImage(
                    prompt,
                    onProgress = { cur, total ->
                        curStep = cur
                        totalStep = total
                        host.activity.runOnUiThread {
                            if (cur == total || cur % 2 == 0) setStatus(getString(R.string.v_021, cur, total), C_WARN)
                        }
                    },
                    onPreview = { st, w, h, rgb -> dpg.previewFrame(st, w, h, rgb) },
                )
                ticker.cancel()
                val bmp = dpg.toBitmap(img)
                val name = "ponko_${System.currentTimeMillis()}.png"
                val saved = withContext(kotlinx.coroutines.Dispatchers.IO) { writeChatImage(bmp, name) }
                turn.image = if (saved) name else null
                turn.answer = "🎨 seed=${img.seed}"
                markwonStream.setMarkdown(ai.answer, "")
                attachImageBubble(ai, bmp, name)
                setStatus(getString(R.string.s_153), C_OK)
            } catch (e: com.yumenode.ai.draw.GenerationCancelledException) {
                ticker.cancel()
                turn.answer = getString(R.string.s_004)
                markwonStream.setMarkdown(ai.answer, getString(R.string.s_004))
                setStatus(getString(R.string.s_082), C_IDLE)
            } catch (e: CancellationException) {
                ticker.cancel()
                turn.answer = getString(R.string.s_004)
                markwonStream.setMarkdown(ai.answer, getString(R.string.s_004))
                setStatus(getString(R.string.s_082), C_IDLE)
                throw e
            } catch (e: Throwable) {
                ticker.cancel()
                turn.answer = getString(R.string.v_022, e.message)
                markwonStream.setMarkdown(ai.answer, getString(R.string.v_023, e.message))
                setStatus(getString(R.string.s_152), C_ERR)
            } finally {
                ticker.cancel()
                ai.regenButton.visibility = View.VISIBLE
                sessionManager.save()
                applyBusy(false)
                setStoppingUi(false)
                chatScrollManager?.scrollToBottom()
            }
        }
    }

    /** Write an image into the app's private directory; returns whether it succeeded */
    private fun writeChatImage(bmp: Bitmap, name: String): Boolean = try {
        val dir = File(host.activity.filesDir, "chatimg").apply { mkdirs() }
        File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        true
    } catch (_: Throwable) {
        false
    }
}
