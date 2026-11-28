# Rework de navegación — plan

Estado: **opción B elegida**. F1 (navegación de 4 raíces, rastro y «atrás») implementada y verificada en dispositivo; F2 (reparto: servidor fuera de Modelos) implementada y verificada. Base: lectura del árbol actual (`MainActivity.kt`, 2 398 líneas) y
medidas tomadas en el Edge 50 Fusion.

## 1. Diagnóstico (lo que hay hoy)

- **Barra inferior de 6 destinos planos**: Chat · Modelos/API · Dibujar · Modelos libres · Galería ·
  Ajustes (`buildBottomNav`, `MainActivity.kt:1317`). Iconos = emoji en `TextView` a 17 sp, etiquetas
  a 10 sp con hasta 2 líneas. El estado seleccionado es solo color (`C_PRIMARY` / `C_SUBTEXT`).
- **Un destino que no es un destino**: «Modelos/API» mezcla modelos de chat y de dibujo, LoRA,
  embeddings con pooling, tagger ONNX y el servidor OpenAI. Al entrar dispara **cinco refrescos
  síncronos** (`refreshDrawModelsInternal(); refreshLoraUi(); refreshTaggerUi(); refreshApiUi();
  refreshDrawApiUi()`, `MainActivity.kt:1367`).
- **Seis páginas construidas al arrancar** y alternadas con `View.GONE`. Frío en release: 330–430 ms;
  PSS 44,9 MB. Nada se crea bajo demanda.
- **Sin pila de navegación**: no hay `onBackPressed`; desde cualquier pestaña, «atrás» sale de la app.
- **Acciones del chat fuera de sitio**: buscar, exportar, renombrar y borrar viven en el cajón
  lateral; el input bar (155 líneas) carga además adjuntos, voz y previews.
- Se conserva la pestaña activa entre arranques (`restoreTab`), eso ya funciona.

## 2. Objetivo

Que el usuario llegue a cualquier función en **un toque** desde su pestaña, que cada pestaña tenga
**un solo propósito**, y que «atrás» haga lo que se espera. Sin reescribir la app: las páginas ya
están separadas por interfaces (`ChatSessionHost`, `ModelsHost`, `ApiHost`…), así que el rework es de
composición, no de arquitectura.

## 3. Dos opciones

### Opción A — Quirúrgica (recomendada)

Mantener el esquema de `View`s y reorganizar:

| Pestaña | Contenido |
|---|---|
| 💬 **Chat** | conversaciones (sin cambios de fondo) |
| 🧩 **Modelos** | instalados de chat y dibujo, LoRA, embeddings/pooling, tagger + **«Buscar modelos»** (hoy «Modelos libres») como acción dentro |
| 🎨 **Dibujar** | generación (sin cambios), con acceso a la galería de imágenes |
| 🖼 **Galería** | biblioteca visual |
| ⚙️ **Ajustes** | apariencia, rendimiento, idioma, diagnóstico + **«Servidor local»** (API OpenAI: puerto, rol, estado, clientes) |

- Iconos vectoriales (5 nuevos `drawable`), etiqueta a 12 sp en una línea, área táctil ≥ 48 dp,
  `ripple` y estado `selected`.
- «Atrás»: primero vuelve a Chat; el segundo sale.
- Creación perezosa: cada página se construye la primera vez que se muestra.

Coste: medio. Riesgo: bajo (todo detrás de las interfaces actuales). Ganancia: 6 → 5 destinos, cada
uno con un propósito, y el arranque deja de construir cinco pantallas que quizá no se abran.

### Opción B — Profunda (elegida)

Fragments + Navigation Component con 4 raíces (Chat · Modelos · Dibujar · Ajustes) y subnavegación
(Descargas dentro de Modelos, Galería dentro de Dibujar, Servidor dentro de Ajustes), pila real y
deep links.

Coste: alto (toca el ciclo de vida de todas las páginas). Ganancia: la navegación «correcta» para
crecer, pero no resuelve nada que la opción A no resuelva ya con menos superficie de fallo.

## 4. Fases (opción A)

| Fase | Qué se hace | Criterio de aceptación (medido) |
|---|---|---|
| **F0** | Instrumentar arranque y cambio de pestaña con `Trace.tlog` (ya existe el canal) | Línea base anotada aquí: ms por página, ms por cambio, PSS |
| **F1** | Barra nueva: 5 items, iconos vectoriales, 48 dp, ripple, `selected`, atrás predecible | Dump de UI con 5 items, ninguno truncado a escala de fuente 1,5×; atrás desde Ajustes → Chat |
| **F2** | Reparto: fuera «Modelos libres» y fuera «API» de Modelos | `switchTab(1)` hace **1** refresco, no cinco |
| **F3** | Creación perezosa de páginas | Arranque en frío < línea base; PSS menor. Números, no impresiones |
| **F4** | Chat: menú de sesión (⋮) con buscar/exportar/renombrar/borrar | Las cuatro acciones a un toque desde la conversación |
| **F5** | QA: 3 idiomas, claro/oscuro, fuente grande, `api-smoke` 14/14 | Sin regresiones; capturas de las 5 pestañas en los 2 temas |

## 5. Riesgos

- `MainActivity` es el punto de unión de todo: cada fase debe compilar y probarse sola (rama aparte,
  como manda `AGENTS.md`).
- La galería y el dibujo comparten `ViewPager`: mover la galería a su pestaña no debe tocar el
  paginador del lienzo.
- El tagger ONNX y los embeddings son herramientas, no ajustes: si se mueven a Ajustes, se rompe el
  flujo mental «modelo → qué puedo hacer con él».
