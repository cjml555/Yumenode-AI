// Yumenode AI · (c) 2026 visitor257 · MIT License
package com.yumenode.ai

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Pantalla «Servidor local» (Ajustes): los dos bloques de la API —chat y dibujo— con su estado,
 * dirección, clave y arranque.
 *
 * Antes vivían dentro de Modelos, en una sub-pestaña «API» que nada tenía que ver con los modelos
 * y que además obligaba a refrescar cinco listas al entrar. Aquí se construyen una sola vez y se
 * refrescan cuando esta pantalla se muestra.
 */
class ServerPage(
    private val activity: Activity,
    private val ui: UiWidgets,
    private val pal: YumenodeTheme,
    private val onBuildBlock: (ApiServer.Role, List<View>, List<View>) -> ApiBlockView,
) {

    lateinit var chatApiBlock: ApiBlockView
        private set
    lateinit var drawApiBlock: ApiBlockView
        private set
    lateinit var chatApiModelTv: TextView
        private set
    lateinit var drawApiModelTv: TextView
        private set

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    fun build(): View {
        val page = ScrollView(activity).apply {
            setBackgroundColor(pal.bg)
            isFillViewport = true
        }
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(24))
        }
        page.addView(col, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        col.addView(ui.pageTitle(activity.getString(R.string.s_nav_server)))
        col.addView(
            ui.hintText(activity.getString(R.string.s_nav_server_hint)),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        // ---- Chat ----
        chatApiModelTv = TextView(activity).apply {
            textSize = 12f
            setTextColor(pal.text)
            setPadding(0, dp(6), 0, 0)
        }
        chatApiBlock = onBuildBlock(ApiServer.Role.CHAT, listOf(chatApiModelTv), emptyList())
        col.addView(chatApiBlock.card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        // ---- Dibujo ----
        drawApiModelTv = TextView(activity).apply {
            textSize = 12f
            setTextColor(pal.text)
            setPadding(0, dp(6), 0, 0)
            gravity = Gravity.START
        }
        drawApiBlock = onBuildBlock(
            ApiServer.Role.DRAW,
            listOf(drawApiModelTv),
            listOf(ui.hintText(activity.getString(R.string.s_425))),
        )
        col.addView(drawApiBlock.card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        return page
    }
}
