# Changelog

All notable changes to this project are documented in this file.
Format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Security
- **La API local exige clave siempre.** Antes solo se comprobaba si existía una clave configurada:
  una instalación nueva, o tras pulsar "Borrar", quedaba accesible a cualquiera que alcanzara la IP
  del teléfono, incluido `/api/pull`. Ahora toda ruta salvo `GET /health` y el preflight CORS
  requiere `Authorization: Bearer`.
- **La clave se genera con `SecureRandom`** (256 bits) y se persiste antes de abrir el puerto; si no
  se puede guardar, ese servidor no arranca. Sustituye al generador anterior basado en `random()`.
  Las instalaciones con el servidor ya activado reciben una clave automáticamente.
- **La comprobación ocurre antes de leer el cuerpo** de la petición: un cliente anónimo ya no puede
  forzar la reserva de hasta 32 MiB por conexión.
- **`/health` deja de filtrar** nombre de modelo, `ready`, `busy` y resumen de muestreo; solo
  devuelve `status` y `role`.
- **Cola de conexiones acotada** (16 trabajos, 4 workers). Antes la cola era ilimitada y una
  avalancha de conexiones podía crecer en memoria sin techo.
- **El botón "Borrar" ahora rota la clave** en vez de eliminarla, y la clave se copia tocándola en el
  panel.

### Fixed
- **La verificación de descargas deja de fallar en abierto.** `DownloadIntegrity.verify` devolvía
  `true` cuando el catálogo traía un hash de ejemplo y también cuando el hash del fichero no se podía
  calcular. Ahora distingue `VERIFIED`, `UNVERIFIED` (sin hash con el que comprobar: se acepta y se
  advierte en log) y `MISMATCH` (hash distinto o no calculable: se rechaza y se borra).
- **Los nueve modelos del catálogo llevan ya su SHA-256 real**, tomado del blob LFS que publica
  Hugging Face (`api/models/<repo>?blobs=true`) y aceptado solo si el tamaño declarado coincidía con
  el del catálogo. Antes eran hashes de ejemplo, así que esas descargas nunca se podían verificar.
  Si un publicador reemplaza un fichero, el hash hay que actualizarlo o la descarga se rechazará.
- **Compartir una imagen grande ya no agota la memoria**: `ACTION_SEND` usa la misma decodificación
  con muestreo que el import normal (lado mayor ≤ 1280 px).
- **El prompt deja de aparecer en logcat**: `generate_image` registra solo dimensiones, seed y batch
  en lugar del volcado completo de parámetros.
- **Test de regresión del catálogo (JVM).** Falla el build si un `sha256` deja de ser un SHA-256
  real, si reaparece el token de ejemplo, si una URL queda en un host no permitido, sin
  `/resolve/`, apuntando a un fichero distinto del declarado en `remoteName`, con tamaño implausible
  o duplicada. Comprobado que un hash degradado a `a1b2c3d4e5f6...` rompe los tests.

- **Pruebas instrumentadas del decodificado.** Antes no se podían ejecutar (el APK era solo
  `arm64-v8a` y no había dispositivo ARM64). Con un móvil ARM64 conectado, `ImageSampling.decode`
  se prueba con `BitmapFactory` de verdad: 4000x3000 sale a 1000x750, 2000x2000 a 1000x1000,
  800x600 queda intacto y un stream sin imagen devuelve `null`.

### Changed
- **CI de PR sin permisos de escritura** (`contents: read`) y **acciones fijadas a commit SHA** en
  lugar de tags mutables, incluidos los workflows de release.

## [1.6.0] - 2026-11-28

**Hito: la API local habla los cuatro protocolos completos —OpenAI, Ollama, Anthropic y
Responses— con imágenes, descargas y varias herramientas por turno, y el proyecto vuelve a ser
una sola app.** El servidor deja de descartar cosas en silencio: lo que no puede hacer, lo dice.

### Added (visión por la API)
- **Imágenes por HTTP** en `/v1/chat/completions` (`image_url` con data URL) y en `/v1/messages`
  (bloques `image` con `source.type=base64`). Antes se descartaban **en silencio** y el modelo
  contestaba sobre nada; ahora viajan al motor como mensaje multimodal.
- **Se rechaza con motivo claro** lo que no se puede hacer: URL http(s) (no salimos a descargar nada),
  más de 4 imágenes, más de 8 MB por imagen, tipo no soportado, `.litertlm` (sin visión por esta vía)
  y modelo sin mmproj.
- **El proyector visual se empareja solo**: si no hay uno elegido, se busca en `files/mmproj` un
  `mmproj*.gguf` de la misma familia y talla; con dos candidatos no se elige ninguno (nunca a ciegas).

### Added (varias tool_calls en un turno)
- **Varias llamadas a herramientas en la misma respuesta** ("parallel tool calls"), en los cuatro
  protocolos: `/v1/chat/completions` (array `tool_calls` y streaming con `index`), `/v1/messages`
  (varios bloques `tool_use`), `/v1/responses` (varios `function_call` con su `call_id`) y
  `/api/chat` de Ollama.
- El formato aceptado es `{"tool_calls":[{…},{…}]}` o directamente un array; la gramática de GGUF
  también lo permite, con un máximo igual al número de herramientas declaradas.
- **Rescate de JSON truncado**: un modelo que corta la respuesta a media llamada (`…,"{"tool":"x",`)
  ya no pierde las llamadas completas que sí emitió.
- `/api/chat` de Ollama **deja de devolver 500** cuando el modelo es LiteRT (no hay camino nativo):
  usa el mismo sobre que `/v1/chat/completions`.

### Added (herramientas en Anthropic y Responses)
- **Tool calling completo** en `/v1/messages` (`tool_use` con `input_schema`) y en `/v1/responses`
  (`function_call` con los argumentos como cadena JSON y `call_id`), con su vuelta
  (`tool_result` / `function_call_output`) y streaming (`input_json_delta`,
  `function_call_arguments.delta`).
- **Una llamada a una herramienta no declarada ya no se acepta**: en los caminos sin decodificación
  restringida el modelo puede inventarse el nombre (se vio devolver el `call_id` como nombre).
- **Con el resultado de una herramienta en la mano se responde sin el sobre**: si se deja puesto, los
  modelos vuelven a llamar en bucle (medido con gemma-2-2b y el coder 0.5B).
- **Los turnos se fusionan por rol**: dos mensajes `user` seguidos hacen que llama.cpp no pueda
  compilar la plantilla de gemma (`loop.index0 % 2`) y la petición fallaba con 500.

### Added (Anthropic y Responses)
- **`POST /v1/messages`** (API de Anthropic): Claude Code y el SDK de Anthropic apuntando al teléfono.
  `system` aparte, contenido por bloques (`text`, `tool_use`, `tool_result`), herramientas con
  `input_schema`, `stop_reason` (`end_turn` / `max_tokens` / `tool_use`) y `usage` con `input_tokens` y
  `output_tokens`. Streaming SSE con el orden de Anthropic (`message_start`, `ping`,
  `content_block_start/delta/stop`, `message_delta`, `message_stop`) y `input_json_delta` para las
  herramientas.
- **`POST /v1/responses`** (API de Responses): `input` como texto o lista de mensajes, `instructions`
  como sistema, salida en `output[].content[]` con `output_text`, `usage` con los tres contadores y
  streaming con `response.created`, `output_item.added`, `output_text.delta/done` y
  `response.completed`. Las herramientas de esta API **todavía no** se traducen.

### Added (/api/pull)
- **`/api/pull` descarga de verdad** del catálogo: acepta el nombre de Ollama (`qwen3:1.7b`), el del
  archivo o la clave, y emite NDJSON con progreso (`completed`, `total`, `percent`) y `success`.
  Si el modelo ya está en disco responde `already downloaded` sin bajar nada. Con varias candidatas
  (p. ej. `qwen3` a secas) **no adivina**: 404 enumerando las que encajan, porque un error aquí son
  gigabytes.
- `/api/push`, `/api/create`, `/api/copy` y `/api/delete` siguen en 501 con el motivo.

### Added (compatible con Ollama)
- **Protocolo de Ollama** bajo `/api/*`, para que Open WebUI y los SDK de Ollama usen el teléfono sin
  adaptador: `/api/version`, `/api/tags` (los GGUF del disco con familia, parámetros y cuantización),
  `/api/ps`, `/api/show`, `/api/chat` (NDJSON en streaming y de una vez, con `options` y con `tools`),
  `/api/generate` y `/api/embed` + `/api/embeddings`.
- Las **herramientas** de `/api/chat` devuelven los argumentos como **objeto**, que es lo que espera
  Ollama, y se reutiliza el rescate de llamadas escritas como texto.
- `/api/pull|push|create|copy|delete` responden **501 explicando** que aquí no hay registro de modelos,
  en vez de fingir un repositorio.

### Added (`/tokenize` y `/detokenize`)
- **`POST /tokenize`** `{content, add_special?, with_pieces?}` → ids reales del tokenizador del modelo,
  y **`POST /detokenize`** `{tokens:[…]}` → el texto. Sirve para saber cuánto ocupa un prompt de
  verdad: la app estima con 4 caracteres por token y en español se queda corta —medido: **12 tokens
  reales frente a 9,8 estimados**—.
- Ida y vuelta exacta: `detokenize(tokenize(x)) == x`.

### Added (`/v1/rerank` y draft model)
- **`POST /v1/rerank`** (`/rerank` también): `{query, documents, top_n?}` → documentos ordenados por
  relevancia, con `relevance_score` (logit del motor) y `score` (sigmoide, 0..1, que es lo que esperan
  muchos clientes). El cargador activa el reranking solo si el fichero parece un reranker
  (`bge-reranker`, `*-rerank`).
- **Decodificación especulativa (draft model)**: si en `models/` hay un GGUF con `draft` en el nombre
  y **de la misma familia** que el modelo cargado, se usa como draft (`setModelDraft`, `draft_max`).
  Regla de emparejamiento en `ModelPresets.isCompatibleDraft`, con tests: un draft de otra familia no
  comparte tokenizador y solo daría rechazos, así que se ignora.

### Added (contadores de tokens de entrada)
- **`/v1/chat/completions/input_tokens`**, **`/v1/responses/input_tokens`** y
  **`/v1/messages/count_tokens`** (Anthropic): devuelven `{"input_tokens": N}` sin generar. Cuentan el
  prompt **ya renderizado con la plantilla** —y las instrucciones de herramienta si vienen—, no la
  suma de textos. Verificado: el contador da **45** y la misma petición generando reporta
  `usage.prompt_tokens: 45`; con herramientas sube a 134 porque las instrucciones van en el prompt.

### Added (interruptor de protocolos)
- **Ajustes → Servidor local** permite apagar familias de protocolo (Ollama, Anthropic, Responses,
  extras de llama.cpp): sus rutas devuelven **404** con el motivo, sin reiniciar el servicio.
  OpenAI-compatible y `/health` no se apagan. No ahorra CPU —las cuatro comparten un mismo servidor y
  un mismo despacho, medido en 0,08 % en reposo—, pero deja de exponer lo que no se usa. Verificado en
  dispositivo con las cuatro.

### Added (herramientas en LiteRT)
- **Tool calling con modelos `.litertlm`**: antes se respondía 400. Ahora se describe cada herramienta
  en un mensaje de sistema, se pide la llamada como JSON y se traduce a `tool_calls` (con rescate por
  conteo de llaves si el modelo la escribe suelta). Verificado con qwen3-0.6b: `finish_reason:
  "tool_calls"` y `get_weather({"city":"Toluca"})`, tanto de una vez como en streaming.
  Con `.gguf` todo sigue igual: gramática y plantilla nativa, sin cambios.

### Changed (LiteRT-LM 0.18.0 → 0.20.0)
- Dependencia actualizada a **litertlm-android 0.20.0** (compila e instala sin cambios de código).
  Novedades que nos sirven: **decodificación especulativa** (`SpeculativeDecodingConfig` con
  `OFF/ON/ADAPTIVE` y `lenience`), **`tool_choice` nativo** (`ToolChoice.Auto/None/Required/
  ForcedFunction/AllowedTools`), enmascarado de logits acelerado en GPU (JSON restringido más rápido)
  y modelos de voz (ASR: Qwen3-ASR; TTS: Kokoro, Qwen3-TTS).
- **El desvío GPU/CPU no se corrige con la 0.20.0**: mismo prompt y `seed=42`, la GPU generó 56
  tokens (198 caracteres, 16,8 s) y la CPU 112 (389 caracteres, 67,6 s). El texto difiere desde la
  primera frase, así que es numérica del delegado con int4, no el muestreo. La GPU va 4× más rápida
  en esa prueba, pero contesta menos.

### Fixed (LiteRT-LM)
- **`failed to create engine: invalid argument cache directory`**: el directorio de caché del motor
  apuntaba a `getExternalFilesDir(null)/ai` y **nunca se creaba** (y podía ser `File(null, "ai")` si
  el almacenamiento externo no estaba montado). Ahora se crea y hay respaldo al caché interno; el
  modelo carga con la ruta real.
- **El camino de la API ignoraba el muestreo**: `top_k`/`top_p`/`seed` estaban fijos en 40/0,95/al azar.
  Ahora salen de la petición y del preset de la familia (verificado: `top_k=5 top_p=0.5 seed=42`).
- **El razonamiento se forzaba a `false` en dos sitios** (config de conversación y `sendMessageAsync`)
  con presupuesto 0. Ahora respeta `thinking`, `reasoning_effort` y el presupuesto `-1`.
- **`stop` en LiteRT**: el motor no acepta cadenas de parada; se cortan en el texto y se detiene la
  generación (verificado: «uno dos tres…» con `stop=["tres"]` → «uno dos »).
- **Parámetros imposibles en LiteRT** (`tools`, `response_format`, `logprobs`) ahora responden 400
  explicando que hace falta un `.gguf`, en vez de ignorarse en silencio.
- Retirado del catálogo **LFM 2.5 1.2B Thinking**: carga pero no produce texto (ni por UI ni por API;
  verificado con qwen3-0.6b como control). No se deja una ficha que descarga 700 MB para nada.

### Added (guardián de memoria antes de cargar)
- Antes de crear el motor se compara el tamaño del modelo con `MemAvailable` y los factores **medidos**
  en este equipo (`InferencePerfProfile.fitsInMemory`): LiteRT en GPU necesita ~3× el fichero, en CPU
  ~1,9×, GGUF ~1,3× (usa mmap), más 512 MB de reserva. Si lo pedido no cabe, **baja a CPU con aviso**;
  si no cabe de ninguna forma, **no carga y lo explica** en vez de morir a mitad de la respuesta.
- Verificado en el Edge 50 Fusion: con el qwen3-4B y GPU elegida, el log dice
  `no cabe ni en CPU (2167 MB, libre 3794 MB)` y la app sigue viva; el qwen3-0.6B sigue cargando en
  GPU sin avisos. 5 tests nuevos (**431 en total**).

### Investigado (GPU en LiteRT)
- **No recorta: se detiene antes.** Con `temperature=0` (voraz, misma semilla) los dos backends
  divergen **en el primer token** — CPU escribe «1, 2, 3…» y GPU «El, uno, dos…». Con muestreo voraz,
  logits idénticos darían el mismo texto: **los logits difieren** (el delegado calcula en fp16 y el
  modelo es int4), así que la GPU llega a su EOS mucho antes. No es el límite de tokens (con
  `max_tokens=200` y un prompt largo generó 200), ni el muestreo, ni nuestro código.

### Investigado (GPU con modelos grandes)
- **qwen3-4B en GPU**: genera igual que en CPU (60 tokens en la prueba voraz, el mismo recuento) pero
  **el sistema mata el proceso** al responder — presión de memoria, con el resto de apps en caché
  muriendo en el mismo segundo. En CPU el mismo modelo vive con **3,9 GB de PSS** y 1,6 GB de heap
  nativo; en GPU hace falta memoria para los pesos **y** para los búferes.
- En **CPU** el 4B va a **6,4 caracteres/s** (200 tokens en 104,7 s) y responde completo.
- El desvío de longitud visto con 0,6 B **no aparece con 4 B**: ahí GPU y CPU producen el mismo número
  de tokens. El problema de los modelos pequeños int4 era su sensibilidad a la precisión, no el tamaño.

### Added (catálogo de modelos)
- **Tres modelos abliterados** (sin rechazos aprendidos), con URL y tamaño **verificados con HEAD** en
  los dos mirrors: Qwen2.5 3B Abliterated Q4_K_M (2,10 GB), Huihui Qwen3.5 2B Abliterated Q4_K_M
  (1,27 GB, con razonamiento) y Hermes 3 Llama 3.2 3B Abliterated Q4_K_M (2,02 GB).

- **Tres Qwen2.5 Coder** (0.5B / 1.5B / 3B Instruct Q4_K_M, repos oficiales de Qwen) para `/infill`:
  son los que rellenan huecos de código de verdad. Verificado descargando el 0.5B con el descargador de
  la app y pidiéndole una función a medias → «return a + b».

### Fixed (catálogo)
- **Tamaños que no coincidían con el fichero real**, comprobando las 29 entradas con HEAD:
  `qwen-3-4b-litert` declaraba 2,66 GB cuando el fichero pesa **2,27 GB** — una descarga completa se
  habría marcado como corrupta y el modelo nunca habría estado disponible. Corregidos también
  `lfm-2.5-1.2b`, `granite-4.0-micro` y `ministral-3-8b` (diferencias de KB, alineadas al byte real).

### Added (catálogo LiteRT y avisos de memoria)
- **Qwen 3 1.7B LiteRT** (932 MB, `Qwen3-1.7B_dynamic_wi4b32_afp32`) en el catálogo: es el que cabe en
  equipos de 4–6 GB, donde el 4B no entra.
- El **aviso de memoria dice las cifras**: «no hay memoria libre para un modelo de 2167 MB (3617 MB
  libres)», en vez de un «no hay memoria» sin más.
- La ficha del **Qwen 3 4B** avisa de que necesita ~4,6 GB de RAM libre.

### Changed (una sola app: premium se fusiona en free)
- **Se retira el sabor `premium`**: queda un único APK con todas las funciones (exportar sesiones,
  prompts personalizados, benchmark CSV, cloud sync, analítica de uso, API multidispositivo,
  prioridad de GPU y enrutador de cluster). Se elimina el pin de certificado que solo servía para
  licenciar el APK premium.
- El sabor se sigue llamando `free` para no romper las tareas (`assembleFreeDebug`), el CI ni los
  scripts de QA.

### Changed (backend por modelo)
- **El backend (CPU/GPU) se recuerda por archivo de modelo**, no con un único valor global: elegir
  GPU para un modelo ya no se lo impone a los demás. Al seleccionar un modelo se fija el valor
  heredado como propio, así deja de arrastrar el de otros; los modelos sin preferencia heredan el
  último usado, para no perder la elección anterior a este cambio.

### Fixed (backend persistente)
- **«Modo de backend» se recuerda entre arranques**: antes cada inicio volvía a CPU aunque hubiera GPU
  elegida, porque la selección vivía solo en el spinner. Ahora se guarda en `chatBackendGpu` y el
  spinner arranca con lo elegido (verificado reiniciando la app: sigue en GPU).

## [1.5.0] - 2026-11-28

**Hito: la API local deja de ser «compatible con OpenAI» de nombre y pasa a serlo de hecho.**
Tool calling lo produce la plantilla del modelo; `logprobs` existe en las dos formas y también en
streaming; el KV se guarda y se reanuda con 12,7× de ventaja medida; el servidor tiene sesgos,
samplers, presets por familia, varias respuestas, infill y su propia pantalla. Y la navegación de la
app pasa a cuatro raíces con pila real, rastro y «atrás» predecible.

### Added
- **`logprobs`** en `/v1/chat/completions` (`logprobs: true` + `top_logprobs: N`) y en
  `/v1/completions` (`logprobs: N`), con el formato exacto del estándar: `content[]` con
  `token` / `logprob` / `bytes` / `top_logprobs[]` en chat, y las columnas paralelas
  (`tokens`, `token_logprobs`, `top_logprobs`, `text_offset`) en el legacy.
  Verificado: los tokens concatenados reconstruyen el mensaje; `logprob ≤ 0`; las alternativas
  son del propio modelo (`Hola` −0,40 · `¡` −1,22 · `H` −4,25).
- `logprobs` + `stream` devuelve **400 con explicación**: el texto se trocea por el razonamiento y
  los logprobs no se corresponden 1:1 con los deltas; falso silencio sería peor.

### Fixed
- **Los `withXxx` del binding devuelven una copia**: se descartaba el valor en cinco sitios, así que
  `stop`, `min_p`, `frequency_penalty`, `presence_penalty` y ahora `n_probs` **nunca llegaban al
  motor**. El contrato de la API los aceptaba y los ignoraba en silencio. Comprobado tras el
  arreglo: `stop: ["pera"]` corta la salida en «Manzana, »; y `n_probs` ya aparece en la petición.

### Verified (dispositivo, Edge 50 Fusion · Qwen2.5-0.5B Q4_K_M)
- Chat con `logprobs: true, top_logprobs: 3` → 10–12 tokens con `logprob` y 3 alternativas;
  sin `top_logprobs` el array va vacío; `bytes` es el UTF-8 del token.
- `/v1/completions` con `logprobs: 3` → `tokens` y `token_logprobs` alineados.
- `stop`, `min_p` y penalizaciones surten efecto (antes se ignoraban).
- `tools/api-smoke.sh` **14/14** (dos casos nuevos de logprobs); tests **406, 0 fallos**.

### Added
- `tools/anr-repro.sh`: reproduce de forma determinista el ANR que aparece con una descarga
  activa al cambiar a la pestaña Chat. Protocolo validado: instalación fría → abrir → pestaña
  «Modelos libres» → «Descargar modelo» → 4 s → pestaña Chat → 9 s → contar el ANR en logcat.

### Fixed (verificado)
- **ANR con descarga activa — cerrado.** La causa era un `IllegalArgumentException` al levantar
  `SystemForegroundService` de WorkManager (faltaba `android:foregroundServiceType="dataSync"` en
  el manifiesto fusionado, que Android 14+ exige); el proceso moría y el sistema lo reportaba como
  «no responde». Arreglado en `e0482a9` y publicado en 1.4.18.
- Comprobado con `tools/anr-repro.sh` (protocolo determinista): **10/10 intentos con ANR** en
  builds anteriores al arreglo (v1.4.15, v1.4.16, v1.4.17) y **0/3** en un build fresco del árbol
  arreglado, con descargas reales de 14–16 MB. En el APK:
  `aapt2 dump xmltree --file AndroidManifest.xml | grep foregroundServiceType` → `0x00000001`.


### Added
- **Tool calling nativo**: las peticiones con `tools` se atienden primero con la plantilla de
  herramientas del propio modelo (`enableJinja` al cargar + `withToolsJson` por el camino chat),
  así que el `tool_calls` que recibe el cliente lo produce el parser de llama.cpp —nombre y
  argumentos reales— en vez del sobre JSON que armaba la app. Verificado con Qwen2.5-0.5B:
  «¿qué tiempo hace en Toluca?» → `tool_calls` `get_weather({"city":"Toluca"})`; «¿cuánto es
  2+2?» → texto sin llamada; vuelta con el resultado de la herramienta → respuesta con ese dato;
  y streaming con `tool_calls` en un chunk. `tools/api-smoke.sh` sigue en 12/12.
- Red de seguridad: si el nativo no puede (modelo sin plantilla de herramientas o build sin
  jinja) se cae al sobre JSON de siempre; y si el cliente pide `tool_choice: "required"` y el
  modelo no llama, se refuerza con el sobre + gramática, porque el servidor embebido no impone
  «required».

### Fixed
- **El SSE del camino nativo cerraba sin el chunk terminal** (`0\r\n\r\n`): `curl` lo tolera,
  pero un cliente HTTP estricto (Python `urllib`) veía el cuerpo truncado
  (`IncompleteRead`). El camino SSE que ya existía sí lo escribía; el nuevo no.

### Verified (dispositivo, Edge 50 Fusion · Qwen2.5-0.5B Q4_K_M)
- «¿Qué tiempo hace en Toluca?» con `tools` → `finish_reason: "tool_calls"`,
  `get_weather({"city": "Toluca"})` (nombre y argumentos del parser del modelo).
- «¿Cuánto es 2+2?» → texto (`stop`) sin llamada.
- `tool_choice: "required"` → llamada forzada (por el sobre, que es quien lo garantiza).
- Vuelta con `{"role":"tool","tool_call_id":…,"content":"22 grados y soleado"}` → respuesta con
  ese dato, entendiendo el historial con `tool_calls`.
- `stream: true` con `tools` → chunks de rol, `tool_calls` y `finish_reason`, cuerpo cerrado.
- `tools/api-smoke.sh` **12/12**; `:app:testFreeDebugUnitTest` **400, 0 fallos**.

### Verified (KV slots, medido en el Edge 50 Fusion · Qwen2.5-0.5B)
Mismo prompt de 1 329 tokens, reiniciando la app entre las dos medidas:

| | tiempo total | `prompt eval` del motor |
|---|---|---|
| con KV restaurado | **1,26 s** | 1 033 ms / **1 token** |
| sin estado guardado | 16,00 s | 15 842 ms / **1 329 tokens** |

**12,7× más rápido (92 % menos)** al reanudar una conversación: el historial no se vuelve a
procesar. El slot se escribe al pausar (8,5 MB para esa conversación); un guardado sin
generación previa produce 36 B, que es un KV vacío y no un fallo.

### Changed
- **Navegación reworkeada (opción B): cuatro raíces con pila real.** Chat · Modelos · Dibujar ·
  Ajustes, y lo secundario dentro de su raíz: la galería se abre desde Dibujar y el catálogo desde
  Modelos, ambos como pantallas apiladas con rastro «Raíz › Pantalla» y flecha de vuelta.
  - La barra inferior deja los emoji y usa **iconos vectoriales** (chat, cubo, lápiz, engranaje),
    etiqueta a 12 sp en una línea y área táctil de 48 dp con estado de selección por color.
  - **«Atrás» ahora hace lo que se espera**: cierra la sub-pantalla, si no vuelve a Chat, y solo
    entonces sale. Antes no existía y desde cualquier pestaña cerraba la app.
  - Causa de que no existiera: con `targetSdk=36` el sistema usa *predictive back* y no llama a
    `onBackPressed`; se declara `android:enableOnBackInvokedCallback="false"` para recuperar el
    camino clásico, que es el que esta app puede controlar.
  - Los índices de pestaña guardados (3 descargas, 4 galería, 5 ajustes) se pliegan a su raíz.

### Changed (F2 del rework)
- **El servidor sale de Modelos.** Los bloques de API —chat y dibujo— viven ahora en
  **Ajustes → Servidor local**, con su estado, dirección, clave y arranque. Modelos se queda con lo
  que es suyo: modelos de chat y dibujo, LoRA, embeddings y etiquetador.
- Entrar en Modelos ya **no refresca cinco listas**: salen las dos de la API (3 en vez de 5), y esas
  dos se refrescan al abrir la pantalla del servidor. La página también queda mucho más corta: el
  botón «Cargar modelo de chat», que antes caía en la posición 3207 de un scroll larguísimo, ahora
  está a un barrido de distancia.
- La pantalla se construye **la primera vez que se abre** (no al arrancar) y se refresca al mostrarse.

### Verified (rework de navegación, dispositivo)
- Cuatro pestañas con iconos vectoriales; «Buscar modelos» → «Modelos › Modelos libres»; «Galería» →
  «Dibujar › Galería»; «Servidor local» → «Ajustes › Servidor local». «Atrás» cierra la
  sub-pantalla, si no vuelve a Chat y solo entonces sale.
- **`tools/api-smoke.sh` 14/14** con el modelo cargado (`qwen2.5-0.5b`): chat, streaming, tools,
  `response_format`, logprobs, 429. Sin regresiones tras mover el servidor a Ajustes.
- Chat por interfaz: mensaje enviado desde la barra de entrada y respuesta renderizada.
- Ciclo completo por las cuatro pestañas sin `FATAL` en logcat.

### Fixed (pulido del rework)
- **«Atrás» con el cajón de conversaciones abierto** lo cierra en vez de navegar o salir: era la
  acción esperada y antes se saltaba el cajón.
- **Fuente grande**: las etiquetas de la barra inferior y el rastro se recortan con puntos suspensivos
  en vez de cortarse a mitad de palabra (`font_scale` 1.3 verificado), y los botones de raíz
  («Buscar modelos», «Galería», «Servidor local») tienen 48 dp de alto.
- **Accesibilidad**: la pestaña activa se marca como `selected` para que el lector de pantalla la
  anuncie, y cada elemento de la barra se declara importante para accesibilidad.

### Verified (pulido)
- `font_scale` 1.3: cuatro etiquetas completas, rastro «Ajustes › Servidor local» entero y controles
  dentro de su tarjeta. Objetivos táctiles medidos: **98×53 dp** por pestaña.
- Con el cajón abierto, «atrás» lo cierra y la app sigue donde estaba.
- Escala del teléfono restaurada a 1.0 tras la prueba.

### Added (paridad ampliada de la API)
- **`logit_bias`** (estándar OpenAI): objeto `{token_id: sesgo}`. Se valida —solo ids numéricos, sesgo
  recortado a [-100, 100]— y se manda al motor como JSON.
- **Samplers** que el motor ya traía y no se exponían: `typical_p`, `xtc_probability`,
  `xtc_threshold`, `dry_multiplier` y `top_n_sigma`, con sus rangos recortados en el servidor.
  DRY corta las repeticiones de secuencias largas mejor que la penalización clásica.

### Fixed
- **Estado vacío en Modelos**: cuando no hay ningún modelo importado, la sección desaparecía y no se
  sabía si fallaba el escaneo o si de verdad no había nada. Ahora dice qué hacer y dónde.

### Verified
- Los seis parámetros nuevos **llegan a la petición del motor** (comprobado en el JSON que se envía,
  no solo en el parseo): `typical_p`, `xtc_probability`, `xtc_threshold`, `dry_multiplier`,
  `top_n_sigma`, `logit_bias`.
- Estado vacío visible en dispositivo con los `.gguf` apartados, y la lista vuelve al restaurarlos.
- `tools/api-smoke.sh` **14/14**; tests **410, 0 fallos** (4 nuevos de samplers y sesgos).

### Added (presets por familia)
- **`ModelPresets`**: cada familia arranca con su muestreo, en vez de una temperatura genérica igual
  para todos. Qwen2.5 (temp 0,7 · top_p 0,8 · top_k 20), Qwen3 (0,6 · 0,95 · 20), Gemma (1,0 · 0,95 ·
  64, sin DRY), Llama 3 (0,6 · 0,9 · 40), Mistral, Phi, SmolLM y un `genérico` de reserva. Detección
  por nombre de fichero, sin distinguir mayúsculas.
- Los presets **solo rellenan lo que la petición no pide**: si el cliente manda `temperature`,
  `top_p`, `top_k` o `dry_multiplier` (incluido `0` para apagar DRY), manda el cliente.
- `/health` publica el muestreo efectivo: `"sampling": "Qwen2.5 · temp 0.7 · top_p 0.8 · top_k 20 ·
  DRY 0.8"`. Se ve, no se adivina.
- Los samplers y `logit_bias` se aplican también en el camino de **tool calling**, que antes los
  ignoraba.

### Verified
- Sin parámetros, el motor recibe el preset de la familia (`YumenodeSampling: Qwen2.5: temp=0.7
  top_p=0.8 top_k=20 dry=0.8`); con parámetros propios, los del cliente (`temp=0.1 top_p=0.5
  top_k=5 dry=0.0`).
- `tools/api-smoke.sh` **14/14**; tests **417, 0 fallos** (7 nuevos de presets).

### Added (`logprobs` en streaming)
- **`logprobs` con `stream: true`** ya no se rechaza: cada chunk lleva el texto de la respuesta y las
  probabilidades del token que lo produjo, así que los deltas y los logprobs cuadran 1:1. El
  razonamiento queda fuera: lo que se emite es respuesta, no pensamiento.
- Si el modelo no tiene bloque de razonamiento, es el flujo normal token a token.

### Verified
- Streaming con `logprobs: true` y `top_logprobs: 2` (Qwen2.5): 8 chunks con `token`/`logprob`/2
  alternativas, y **la concatenación de tokens iguala el texto emitido** carácter a carácter.
- `tools/api-smoke.sh` **14/14** con el caso nuevo; tests **417, 0 fallos**.

### Added (`n` = varias respuestas)
- **`n` en `/v1/chat/completions`**: hasta 4 respuestas en una sola llamada, cada una con su índice y
  generada con semilla distinta (si no, saldrían idénticas). Solo en chat simple: con herramientas,
  `response_format` o `stream` se responde **400 con explicación** en vez de ignorar el parámetro en
  silencio —que es lo que hacía antes.

### Verified
- `n=3` → tres `choices` con índices 0, 1, 2 y textos distintos; `n=2` con `stream` → 400 con motivo.
- `tools/api-smoke.sh` **16/16** (dos casos nuevos); tests **417, 0 fallos**.

### Added (`/infill` — FIM)
- **Endpoint `/infill`**: completa el hueco entre `input_prefix` e `input_suffix` (alias `prefix` /
  `suffix`), con `n_predict`/`max_tokens`, `temperature` y `stop`. Respuesta con la forma de
  llama.cpp: `{"object":"infill","content":…}`.
- Si el modelo cargado **no trae tokens FIM**, se responde 400 con el motivo del motor y una pista de
  qué modelos sí sirven (Qwen2.5-Coder, DeepSeek-Coder, CodeLlama, StarCoder) — nunca texto
  inventado. Sin prefijo ni sufijo, 400 explicando qué falta.
- Acepta el muestreo de la petición y, si no hay, el preset de la familia — igual que el chat.

### Verified
- `/infill` con el Qwen2.5 cargado devuelve `content` (el motor acepta el prompt FIM; la calidad es
  la que da un 0.5B, no la de un coder).
- Sin campos → 400 nombrando `input_prefix`.
- `tools/api-smoke.sh` **18/18** (dos casos nuevos); tests **417, 0 fallos**; i18n 726/726/726.

## [1.4.21] - 2026-11-28

### Added
- **`usage` real en la API**: `prompt_tokens`/`completion_tokens` se cuentan con el tokenizador
  del modelo (`handleTokenize`), con el prompt **ya renderizado por la plantilla**, en lugar de
  `caracteres / 4`. Medido en dispositivo: un prompt de 129 caracteres en chino son **89 tokens**
  (la heurística decía 32) y `completion_tokens` de `"OK"` es 1. Si el modelo es LiteRT no hay
  tokenizador y se mantiene la heurística.
- **`GET /metrics`**: expone los contadores del motor embebido (`n_prompt_tokens_processed`,
  `t_prompt_processing` en ms, `n_tokens_predicted`, slots con su `n_ctx`, y
  `n_prompt_tokens_cached_total`). Con eso se mide de verdad la reutilización de prefijo:
  en una prueba con prompt de 717 tokens, la segunda pasada sirvió **716 desde caché**.
- **KV persistente por conversación (slots).** El estado del KV se guarda en `files/slots/` al
  pasar la app a segundo plano o al cambiar de conversación, y se restaura la primera vez que se
  usa esa conversación con el modelo cargado. Medido en dispositivo con una conversación de 1030
  tokens: primer turno tras reiniciar en **43,9 ms y 1 token procesado**, frente a **11.630 ms y
  1030 tokens** sin estado (control con el fichero borrado). El estado lleva en el nombre modelo +
  `versionCode` (el formato depende de `LLAMA_STATE_SEQ_VERSION`): los de otra versión u otro
  modelo se descartan, y el de una conversación borrada se elimina.

### Verified (dispositivo, Edge 50 Fusion · Qwen2.5-0.5B Q4_K_M)
- `usage`: prompt de 129 caracteres en chino → **89 tokens** (la heurística decía 32);
  `completion_tokens` de `"OK"` → 1; cifras idénticas al repetir la petición.
- Reutilización de prefijo medida en `/metrics`: prompt de 717 tokens → la segunda pasada sirvió
  **716 desde caché**.
- Slots: conversación de 1030 tokens → primer turno tras reiniciar en **43,9 ms y 1 token
  procesado**, frente a **11.630 ms y 1030 tokens** con el fichero de estado borrado (control).
- `:app:testFreeDebugUnitTest` **394, 0 fallos** (6 nuevos de conteo de tokens);
  `tools/api-smoke.sh` **12/12**.

## [1.4.20] - 2026-11-28

### Added
- **Decodificación restringida de verdad para `response_format` y tool calling.** El schema viaja
  en `response_format` por el camino chat del binding (`streamChatCompletion`), el único que el
  motor aplica; con eso el modelo no puede salirse del JSON. Antes se generaba texto libre y sólo
  la instrucción de sistema aproximaba el formato.
- Si el camino restringido falla se degrada a texto libre **con rastro** en
  `ChatCore.constraintError` y en logcat (`YumenodeGrammar`), en vez de degradar en silencio.

### Fixed
- **`withGrammar(LlamaModel.jsonSchemaToGrammar(...))` no restringía nada**: el constructor de
  peticiones del binding no lee el campo `grammar` y lo descartaba sin error; además `generateChat`
  (endpoint `/completion`) descarta los campos de chat (`response_format`, `json_schema`, `tools`).
  Ahora el schema se pasa por `response_format` en el camino chat, y hay tests que fijan qué campo
  viaja y cuál se ignora.

### Verified (dispositivo, Edge 50 Fusion · Qwen2.5-0.5B Q4_K_M)
- `enum ["KRAKEN","PULPO"]` → `"KRAKEN"` (antes devolvía `{"capital": "Paris"}`).
- `pattern "^ZZZQ[0-9]{3}$"` → `{"x": "ZZZQ295"}` (imposible de acertar por casualidad).
- `minimum = maximum = 7` → `{"x": 7}`.
- `max_tokens: 4` con schema → `finish_reason = "length"` y JSON cortado (se lee bien el
  `finish_reason` del camino OAI).
- Tool calling: pregunta que no necesita la herramienta → responde en texto (`"4"`, sin llamada);
  pregunta que sí → `finish_reason = "tool_calls"` con `get_weather`.
- `tools/api-smoke.sh` (12/12) y `:app:testFreeDebugUnitTest` (388, 0 fallos).

Nota: con `json_object` el contrato es «objeto JSON válido», no el contenido; un modelo de 0.5B
tiende a repetir el schema. No es falta de restricción.

## [1.4.19] - 2026-11-28

### Added
- **LoRA de chat**: selector de `.gguf`, escala (alpha), copia a almacenamiento privado
  (`files/chat_loras/`) y borrado que libera el fichero.
- **Pooling configurable para `/v1/embeddings`** (MEAN / CLS / LAST). Antes el modo embeddings
  usaba siempre el pooling por defecto del modelo; ahora se elige y se aplica al recargar.

### Fixed
- **Códigos de resultado de Activity duplicados**: `REQ_PICK_CHAT_LORA` y `REQ_TAGGER_ONNX`
  valían ambos `1004`, así que elegir un LoRA de chat entraba por el manejador del tagger ONNX.
  Ahora cada uno tiene el suyo y hay un test que fija la unicidad.
- **La tarjeta de LoRA de chat no compilaba y no se podía usar**: el selector de fichero quedaba
  dentro del contenedor que se oculta cuando no hay LoRA (nunca se podía elegir uno), la escala
  escribía sobre una `val` de la clase, y el `Spinner` de pooling lanzaba el aviso de «recarga el
  modelo» al montarse. Se corrige la estructura y la escala se guarda al escribir.
- **Aviso de normalización engañoso**: el toggle «Normalizar embeddings» no cambiaba nada porque
  el AAR 6.0.0 (`llama-server` embebido) ya devuelve los vectores L2-normalizados y no expone
  `embd_normalize`. Se sustituye el checkbox por una nota informativa.
- **LoRA de chat: copia en el hilo principal** (ANR con adaptadores de cientos de MB) → ahora en
  `Dispatchers.IO`; el permiso persistible es opcional; se valida la extensión `.gguf`; los avisos
  pasan a recursos i18n; y si se cambia de adaptador se libera la copia anterior.
- **Repintado del bloque de razonamiento**: el limitador comparaba con el contador de la respuesta,
  que solo se actualiza al llegar texto de respuesta, así que durante la fase de pensamiento no
  frenaba nada y el bloque se reescribía entero en cada token. Ahora usa su propio contador y hay
  un repintado final forzado para no perder la cola del razonamiento.

### Changed
- **APK release: 54,1 → 48,9 MB (−5,2 MB)**:
  - fuera las tablas de los esquemas post-cuánticos de BouncyCastle que arrastra `pdfbox-android`
    (Picnic y SIKE, ~8 MB sin comprimir / ~4 MB en el APK) y que no usa nadie;
  - `isShrinkResources` activo (79 recursos de librerías que no referencia nadie);
  - `about_portrait.png` (876 KB, 1408×768 sin alfa) → WebP q90 (124 KB): −752 KB.

### Verified (dispositivo, Edge 50 Fusion · Qwen2.5-0.5B Q4_K_M)
- Pooling: `MEAN` → log `pooling_type is [-1], but [1] was specified`; `CLS` → `[2]`; y los vectores
  cambian de verdad (huellas distintas para el mismo texto) manteniendo norma L2 = 1,000000.
- `/v1/embeddings`: 3 textos → dim 896, norma L2 = 1,000000. Con la normalización de la app
  desactivada la norma seguía siendo 1,000000 → confirma que normaliza el backend nativo.
- LoRA de chat: selección por SAF → copia a `files/chat_loras/fake-lora.gguf`, `chatLoraPath` en
  preferencias y la tarjeta mostrando nombre + escala + «Quitar LoRA» → «Quitar LoRA» borra el
  fichero y la preferencia.
- APK release (R8 + shrink): arranca sin crash y sin `Resources.NotFound`; arranque en frío
  330–430 ms (el debug tarda 2,2 s, pero no es comparable: ART compila la release y no la debug).
- Tests: **384, 0 fallos** (9 nuevos: normalización L2, unicidad de request codes, pooling y LoRA
  en `llamaParams`).
- `EMBEDDINGS=1 tools/api-smoke.sh http://192.168.0.143:8080` contra el dispositivo: **13 pass ·
  0 fail** (incluye `/v1/embeddings`).
- `adb logcat` sin `FATAL`, sin `AndroidRuntime` y sin `ResourceNotFound` tras el release con R8.

### Pending
- Escribir la escala del LoRA con toques inyectados por `adb` no transfiere el foco al campo (los
  campos de parámetros del chat sí lo cogen y abren teclado), así que la ruta «teclado → watcher →
  preferencia» solo está probada por el valor 1.0 que escribe el propio watcher al montar la vista.
  Falta una comprobación manual con el dedo.

## [1.4.18] - 2026-11-28

### Fixed
- **Cuelgue al usar la app con una descarga activa (ANR #3), causa raíz encontrada**: no era un
  bloqueo, era un **crash**. WorkManager levanta `SystemForegroundService` con
  `FOREGROUND_SERVICE_TYPE_DATA_SYNC`, pero el manifiesto fusionado no declaraba ningún
  `foregroundServiceType` para ese servicio (venía del AAR sin tipo), y Android 14+ lo exige:

  ```
  IllegalArgumentException: foregroundServiceType 0x00000001 is not a subset of
  foregroundServiceType attribute 0x00000000 in service element of manifest file
  ```

  El proceso moría al arrancar la descarga y el sistema lo reportaba como
  «Input dispatching timed out», de ahí que la investigación apuntara a un cerrojo del hilo
  principal. Se declara el servicio con `android:foregroundServiceType="dataSync"`
  y `tools:node="merge"`; el permiso `FOREGROUND_SERVICE_DATA_SYNC` ya estaba.

### Verified
- En el Edge 50 Fusion, dos pasadas completas: descarga 97 → 211 → 329 MB y 102 → 228 MB con
  **0 ANR y 0 crashes**, incluido cambiar a Chat con la descarga en marcha.
- `dumpsys activity services` confirma `isForeground=true types=0x00000001`.

## [1.4.17] - 2026-11-27

### Changed
- **Segunda pasada de i18n**: 41 cadenas que seguían escritas en el código pasan a recursos, con
  inglés, español y chino. Afecta a los avisos de descarga (`dl_toast_*`), al bloque de funciones
  premium (`feat_*`, `premium_features`), a los flujos de exportación, sincronización en la nube y
  analítica (`export_*`, `cloud_sync_*`, `analytics_*`), al diálogo de la API (`api_*`,
  `copy_url`, `copied_value`) y a los avisos de prompts guardados (`saved_value`, `deleted_value`).
- El crédito del fork deja de estar en español fijo en `SettingsPage.kt`.
- Botones de diálogo que quedaban en un solo idioma: «Share» y «Save» en el diálogo de la
  API y de prompts, y «Eliminar»/«Cancelar» en el de la galería, pasan a recursos.

### Added
- `tools/find-hardcoded-ui-text.py`: barre `app/src/main/java` y lista los literales con pinta de
  texto de UI. Útil para la siguiente pasada.
- `tools/i18n-pass2.py`: aplica esta tanda (cadenas + sustituciones) de forma reproducible.

### Verified
- 375 tests en verde; paridad de cadenas 705/705/705 entre `values`, `values-es` y `values-zh`;
  `aapt2 dump resources` sobre el APK confirma las 41 claves nuevas con sus tres variantes.

## [1.4.16] - 2026-11-27

### Added
- **Chino simplificado completo** (`values-zh`): las 96 cadenas que faltaban están traducidas;
  ahora los tres idiomas tienen la misma paridad de claves (621 cada uno).
- **Descripciones del catálogo traducidas**: los 39 textos de los modelos vivían en español
  dentro de `ModelDownloader.kt`; pasan a recursos (`md_001`…`md_039`) con versión en inglés y
  en chino, así que el listado deja de mezclar idiomas.
- Traducidas las ayudas de cuantización del caché KV y la etiqueta de nivel de Vulkan
  (`kv_hint_*`, `device_vulkan_level`), que estaban fijas en el código.

### Changed
- `KvCacheConfig.hint()` se sustituye por `hintRes()`, que devuelve el id del recurso: la UI
  traduce y el test deja de depender de un `Context`.

### Verified
- 375 tests en verde; en el dispositivo, con locale `zh-CN`, `es-MX` y por defecto, las
  pantallas de descargas y ajustes muestran el idioma correcto sin fugas de texto.

## [1.4.15] - 2026-11-27

### Fixed
- **ANR al pulsar «Descargar modelo»**: el diálogo de permiso de notificaciones se abría
  justo al encolar la descarga y el cambio de foco se quedaba sin atender 10 s (ANR por
  *Input dispatching*, `FocusEvent(hasFocus=true)`). El permiso ya no se pide desde ese
  botón; sin él la descarga funciona igual, solo no se ve el aviso.
- **ANR al abrir pestañas**: WorkManager se inicializaba al arrancar y bloqueaba la UI
  (auto-init) o, si se hacía desde un hilo de fondo, provocaba interbloqueo. Ahora se
  inicializa en el hilo principal **tras el primer frame** (coste medido: 0 ms) y el
  encolado no toca WorkManager desde la UI.
- El historial de trabajos de WorkManager se poda al terminar cada descarga: acumulado,
  su base de datos hacía lento el arranque.

### Known issues
- Con una descarga activa, cambiar a la pestaña **Chat** puede congelar la UI ~10 s en el
  Edge 50 Fusion: el hilo principal queda esperando un cerrojo (`futex`) que no se ha
  podido identificar (Android 16 no entrega la traza sin root). No ocurre sin descarga.
  Siguiente paso: traza de Perfetto con `-a com.yumenode.ai`.

## [1.4.14] - 2026-11-27

## [1.4.13] - 2026-11-27

### Added
- `tools/api-smoke.sh`: smoke test de la API contra el dispositivo (12 comprobaciones:
  health, modelos, chat, stream, usage, tools, response_format, determinismo con seed,
  `/v1/completions`, 429 y, con `EMBEDDINGS=1`, embeddings). Sale con código 0 solo si todo pasa.

### Fixed
- **`finish_reason` real**: se lee el motivo de parada que reporta llama.cpp en el stream
  (`StopReason`) y se traduce al contrato OpenAI: `"length"` cuando se agota `max_tokens`,
  `"stop"` en el resto. Antes siempre decía `"stop"`, lo que hacía que los clientes no
  detectaran respuestas truncadas. Aplica a `/v1/chat/completions` normal y en stream.

## [1.4.12] - 2026-11-27

### Added
- **Muestreo por petición** en la API: `top_p`, `top_k`, `min_p`, `seed`, `stop` (string o
  array), `frequency_penalty`, `presence_penalty`, `repeat_penalty` (extra de llama.cpp) y
  `cache_prompt`. Los valores fuera de rango se recortan; lo que no se envía usa los valores
  por defecto de la app. Parser puro en `SamplingParams` (8 tests).
- `stream_options: {include_usage: true}` en el stream SSE: chunk final con `choices: []` y
  `usage`, como esperan LiteLLM/LangChain.

### Fixed
- Cadena del panel de modelos que aún decía que el chat GGUF «siempre corre en CPU» (la GPU
  es el valor por defecto desde 1.4.x).

### Fixed
- **`response_format` ahora sí devuelve el JSON pedido**: se usa el conversor nativo
  `LlamaModel.jsonSchemaToGrammar` en vez de un GBNF escrito a mano, la instrucción de
  sistema ya no provoca que el modelo copie el schema, la salida se limpia de vallas
  (objetos **y arrays**, con extracción del JSON embebido) y hay un **reintento correctivo**
  cuando el tipo de primer nivel no coincide (típico: `{"data":[...]}` cuando el schema pide
  un array).

## [1.4.11] - 2026-11-27

### Added
- **Búsqueda en el historial de chats**: campo de búsqueda en el panel lateral que filtra por
  título y por el texto de cualquier turno (pregunta o respuesta), con contador de resultados
  y un fragmento alrededor de la coincidencia. Lógica pura en `ChatSearch` (9 tests).

### Fixed
- **Accesibilidad**: los botones que solo llevan icono no tenían descripción para TalkBack.
  Ahora la tienen el menú, «Nuevo chat», el botón enviar (y «Detener» mientras genera), el
  borrar de cada chat, las filas del historial y las 6 pestañas inferiores.
- Panel lateral: el buscador y la lista se separan para que filtrar no robe el foco ni el
  cursor del campo de texto.

## [1.4.10] - 2026-11-27

### Added
- **API OpenAI más completa** (probada contra el teléfono con `curl`):
  - `GET /v1/models/{id}` — el modelo cargado, o 404.
  - `POST /v1/completions` — formato legacy `text_completion` (stream y no-stream).
  - `POST /v1/embeddings` — usa `LlamaModel.embed()`; requiere cargar el GGUF en
    **Modo embeddings** (nuevo checkbox en Modelos/API), porque llama.cpp desactiva el KV
    cache y exige pooling `MEAN` en ese modo. Devuelve vectores reales (896 dims con
    Qwen2.5-0.5B) y 409 con instrucciones si el modelo se cargó sin ese modo.
  - `response_format` (`json_object` y `json_schema`): el binding **no aplica**
    `withJsonSchema` ni `withGrammar` en `generateChat` (verificado: un schema inválido se
    ignoraba), así que el modo estricto se refuerza con una instrucción de sistema y la
    respuesta se limpia de vallas de código antes de devolverla.
  - `tool_choice: "required"` — si el modelo contesta texto, se reintenta una vez forzando
    la primera herramienta.
  - `429` ahora incluye `Retry-After: 1`.

### Fixed
- El modo embeddings no aplicaba pooling y `/v1/embeddings` fallaba con
  «Pooling type 'none' is not OAI compatible».

### Changed
- **`tools/build-llama-vulkan.sh` reproducible otra vez**: empaqueta el AAR partiendo del
  **AAR oficial de la misma versión** (antes usaba una plantilla 5.1.0 del historial, que es
  lo que rompió el chat en 1.4.4/1.4.5) y parchea el cast de
  `AttachCurrentThreadAsDaemon` que NDK r29 rechaza (`JNIEnv**` en vez de `void**`).
  El AAR resultante (`local-maven/net/ladenthin/llama-android-vulkan/6.0.0`, 10.9 MB con
  `libjllama.so` de 30.2 MB y Vulkan enlazado) **carga bien**: `JNI_OnLoad` pasa y el
  driver Adreno arranca (`AdrenoVK-0: Application Name: ggml-vulkan`).

### Known issues
- **GPU en chat GGUF sigue sin ser viable en Adreno**: con el AAR consistente, cargar un
  GGUF con backend GPU hace `SIGSEGV` en `jllama_model_load+328` (fault addr 0x0) en el
  Edge 50 Fusion (Adreno 710). El auto-apagado (`GpuTrial`) sí funciona: tras el crash la
  app arranca en CPU con `gpuExperimental=false`. Por eso la app sigue empaquetando el AAR
  oficial **CPU**; el AAR con Vulkan queda en `local-maven/` para quien quiera probarlo en
  otro SoC (Mali/serie 8 con mejor driver).

## [1.4.9] - 2026-11-26

### Added
- **Nota de rendimiento con backend y modelo**: el pie de cada respuesta pasa de
  `≈16.5 tok/s · 0.5s` a `≈16.5 tok/s · 24.2 s · llama.cpp CPU · qwen2.5-0.5b-instruct-q4_k…`
  (`ChatCore.perfMeta()`, alimentado por el backend real con el que se cargó el modelo).
- **Nombre automático de la sesión**: en el primer envío el título se resume a partir del
  mensaje (sin coste de inferencia): colapsa saltos/espacios, quita código y URLs, corta en
  límite de palabra a 40 caracteres y capitaliza. Antes eran los primeros 18 caracteres
  crudos y, si la sesión venía de otro idioma (`New chat` guardado con la app en español),
  **nunca se renombraba**: ahora el placeholder se detecta por idioma.
- **Share-target**: la app acepta `ACTION_SEND` de `text/plain` e `image/*`; el texto cae
  en el campo de entrada y las imágenes se añaden como adjunto pendiente, abriendo Chat.

### Fixed
- Ajustes: los textos `KV cache quantization (GGUF)`, `Drawing memory mode`, avisos de GPU y
  de prompts personalizados estaban **en inglés** con la app en español. `values-es` ya
  cubre las 606 claves.
- README: el toggle de GPU decía «apagado por defecto» y el chat GGUF «en CPU por defecto»;
  ahora refleja el comportamiento real (GPU solo para dibujo y activada por defecto; chat
  GGUF siempre en CPU desde 1.4.6).

## [1.4.8] - 2026-11-26

### Fixed
- **El botón de enviar del chat cargaba/descargaba el modelo en vez de enviar**: en
  `dd3c7e6` (refactor de `ModelLoadController`) `onSendOrStop()` pasó a delegar en
  `modelLoadController.toggleLoad()`, así que pulsar ↑ con un modelo cargado lo
  **liberaba** ("Modelo de chat liberado") y sin modelo no enviaba nada. Ahora
  `MainActivity.sendOrStop()` restaura el comportamiento original: si hay generación en
  curso la detiene (cancela el lado nativo, resetea `busy` y la UI de stop) y si no,
  envía el mensaje.
  Verificado en el Edge 50 Fusion: «di hola» → respuesta con ≈16.5 tok/s · 0.5 s y el
  modelo sigue cargado; sin modelo, avisa «Selecciona primero un archivo de modelo de
  chat» sin tocar el estado del modelo.

## [1.4.7] - 2026-11-26

### Added
- **Tool calling en la API OpenAI-compatible** (`tools`, `tool_choice`): el modelo local no
  habla el protocolo de herramientas de ningún proveedor, así que la app describe cada
  herramienta en un mensaje de sistema y fuerza una respuesta JSON válida con
  `withJsonSchema` (decodificación restringida de llama.cpp); después traduce ese JSON a
  `tool_calls` con `finish_reason: "tool_calls"`. Soporta `tool_choice: "none"`, herramienta
  forzada, historial con rol `tool` y streaming (la llamada llega en un chunk con los
  argumentos completos). Solo backend GGUF; con LiteRT se ignora `tools`.
  Verificado en el Edge 50 Fusion con Qwen2.5-0.5B-Q4_K_M:
  `get_weather{"city":"Toluca"}` → `tool_calls`, y el turno de vuelta con el resultado
  responde en texto con `finish_reason: "stop"`.

## [1.4.6] - 2026-11-26

### Fixed
- **Chat GGUF roto en v1.4.4 y v1.4.5**: el AAR local `llama-android-vulkan:6.0.0`
  empaquetaba el `classes.jar` de **5.1.0** junto al `libjllama.so` de **6.0.0**
  (`tools/build-llama-vulkan.sh` usaba `TEMPLATE_VER="5.1.0"` como plantilla). El
  `JNI_OnLoad` del `.so` busca `net.ladenthin.llama.exception.InvalidRequestException`,
  que no existía en esas clases: la app abortaba con SIGABRT al cargar cualquier `.gguf`
  (tombstone verificado en el Edge 50 Fusion). Ahora se usa el AAR oficial
  `net.ladenthin:llama-android:6.0.0` (CPU) y el código usa su API
  (`setFlashAttn(FlashAttn.ON)` en vez de `enableFlashAttn()`).
  Verificado en dispositivo: modelo cargado, `/health`, `/v1/chat/completions` normal y
  `stream:true` respondiendo con tokens reales.

### Added
- `-PqaAppIdSuffix=.qa` instala una variante `com.yumenode.ai.qa` en paralelo, sin
  desinstalar la app real ni perder sus modelos y chats (útil para QA en dispositivo).

### Known issues
- El AAR propio con Vulkan no es ABI-compatible con la API Java 6.0.0 (SIGSEGV en
  `jllama_model_load` con el `.so` actual). Para recuperar GPU en chat hay que
  recompilar `.so` **y** `classes.jar` desde el mismo tag de java-llama.cpp.
  Mientras tanto el chat GGUF corre en CPU con el AAR oficial.

## [1.4.5] - 2026-11-26

### Fixed
- **Versión de las releases**: `release.yml` calculaba `versionName`/`versionCode` desde el
  tag pero nunca los pasaba a Gradle, así que los APK/AAB de v1.4.4 salieron con
  `versionName=1.4.3` y `versionCode=10403` (comprobado con `aapt2 dump badging` sobre los
  binarios publicados). Ahora:
  - el workflow exporta `ORG_GRADLE_PROJECT_appVersionName` / `..._appVersionCode`, que
    Gradle mapea a project properties sin tocar ficheros;
  - `app/build.gradle.kts` los lee con `providers.gradleProperty(...)` y mantiene los
    defaults locales (build sin argumentos sigue dando la última versión);
  - el sabor premium aplica el desplazamiento `+10000` que el CHANGELOG documentaba
    (10xxx free / 20xxx premium) y que no se estaba aplicando;
  - el job **falla** si el APK no lleva la versión del tag;
  - el commit de bump vuelve a actualizar los defaults de `build.gradle.kts` (antes era un
    no-op porque el fichero nunca cambiaba).

### Changed
- **Build nativo con ccache**: `GGML_CCACHE` pasa a `ON` en `app/src/main/cpp/CMakeLists.txt`.
  Si `ccache` está en `PATH`, ggml/sd.cpp lo usa como launcher y las recompilaciones de
  `libyumenode_sd.so` reutilizan objetos (en CI, sin ccache instalado, no cambia nada).

## [1.4.4] - 2026-11-18

### Added
- **Cluster router premium protegido** con pin del certificado de firma (SHA-256): el
  router LAN solo se activa en el APK premium legítimo.
- **Flash attention + GPU por defecto** en chat GGUF, decisión de backend centralizada en
  `InferencePerfProfile` con KV cache automático según RAM del dispositivo.
- **llama-android-vulkan 6.0.0** (llama.cpp `6050b467c`) con los arreglos de JNI para NDK
  r29 y sonda/guardas de BDA en Adreno.

### Fixed
- **Pantalla negra al arrancar**: `buildBottomNav` se implementa directamente en
  `MainActivity`; delegar en `ShellController` volvía a llamar al host y producía
  `StackOverflowError`.
- Build roto por `awaitClose` en la descarga de modelos (el símbolo no existía en el código
  base; verificado con `compileFreeDebugKotlin`).

### Known issue
- Los binarios de esta release se publicaron con `versionName=1.4.3` por el fallo de
  inyección de versión descrito en [Unreleased]. Corregido a partir de la siguiente release.

## [1.4.3] - 2026-11-14

### Added
- **Premium: Cluster router (LAN)** — reenvía `/v1/chat/completions` e `/v1/images/generations` (no stream) a peers sanos de la red local; health check cada 30s y fallback a local. Config en Ajustes > Cluster router (solo flavor premium, flag `enableClusterRouter`).

### Changed
- Todos los comentarios CJK del código traducidos a inglés (35 ficheros, ~1110 líneas); sin cambio de comportamiento.

## [1.4.2] - 2026-11-13

### Added
- **Premium: Priority GPU thread boost** (`ChatCore` + `SettingsPage`): toggle en Ajustes > Prioridad GPU, sube la prioridad del hilo de inferencia a `THREAD_PRIORITY_URGENT_DISPLAY` cuando está activado (solo flavor premium, lectura en `ModelLoadController` al cargar modelo).
- **Premium: Multi-device API (LAN URL share)** — botón en Ajustes que muestra la URL del chat API en la red local, estado (running/enabled/disabled), token, con opciones Copiar/Compartir.
- **Premium: Usage analytics (CSV export)** — resumen local de sesiones/turnos/imágenes exportado a `analytics_<ts>.csv` en `filesDir`.
- **Premium: Cloud sync (upload sessions)** — POST `sessions.json` a URL de servidor definida por el usuario con token opcional (Bearer), usando `HttpURLConnection` (sin nuevas dependencias).
- **Premium: Advanced benchmark (CSV export)** — métricas detalladas (tps_avg/min/max, latencias, tokens) exportadas a `benchmark_<ts>.csv`.
- **Premium: Batch generation** — generación de 1-10 imágenes en cola desde DrawPage, guardadas en `filesDir/images/`.
- **Premium: Custom prompts manager** — guardar/cargar/borrar/copiar plantillas de prompt en SharedPreferences `custom_prompts`.
- **Premium: Session export** — exportar `sessions.json` a fichero en `filesDir` para backup/transferencia.
- **Premium: Badge + star button en app bar** — indicador visual de flavor premium en `MainActivity`.
- **Free/premium flavors (tier dimension)** — `applicationId` separados (`com.yumenode.ai` / `com.yumenode.ai.premium`), `versionCode` desplazados (`10xxx` / `20xxx`), R8 full mode + ProGuard reglas.
- **Security hardening** — `allowBackup="false"`, `exported="false"` en receptor API, ProGuard rules para librerías nativas y reflexión.

### Refactor — lógica de idioma y tema a LocaleController

- **`LocaleController` + `LocaleHost`** (`LocaleController.kt`, `LocaleHost.kt`)
  - `currentAppLanguage()`, `setAppLanguage()`, `applyThemeMode()` y `applyAccent()` salen de
    `MainActivity` a un controlador con un contrato estrecho (`LocaleHost`).
  - `MainActivity` conserva `themeManager`, `applyThemeInPlace()` y `onConfigurationChanged()`
    (la UI real del rebuild), pero las tres delegaciones de idioma/tema son de una línea.
  - La lógica de `LocaleManager` (API 33+) y la rama legacy (`Configuration.setLocale`) vive
    una sola vez en `LocaleController`; `MainActivity` ya no duplica el `if (SDK_INT >= 33)`.
  - `applyThemeInPlace()` pasa de `private` a `override` porque ahora es parte del contrato
    `LocaleHost` que el controlador llama a través del host.

### Added

- **GPU experimental (Vulkan) opt-in** (`feat/gpu-experimental`): toggle en
  Ajustes > Dispositivo, apagado por defecto, persistido en
  `KEY_GPU_EXPERIMENTAL`. Solo se puede activar si `DeviceProbe` ve Vulkan
  (sin bloqueo por SoC: en Adreno 619 queda activable con aviso fuerte).
  El AAR de llama.cpp con Vulkan va en el APK por defecto; el toggle decide
  si se usa.
- **Auto-apagado tras crash** (`GpuTrial`): antes de cargar un GGUF o
  generar con Vulkan0 se escribe `KEY_GPU_TRIAL`; tras la primera
  carga/generación OK se borra. Al arrancar con el flag puesto, la GPU se
  apaga sola, se muestra «GPU experimental desactivada tras un cierre
  inesperado» y la app sigue en CPU.
- Tests: `GpuTrialFlagTest` (8 casos) y `gpuAllowed` desde setting en
  `ModelLoadDecisionTest`. Suite: 281 tests, 0 fallos.
- **No probado en dispositivo en esta iteración** (QA diferida por el
  owner): el crash del driver y la vuelta a CPU hay que verificarlos en
  hardware real.

## [1.4.0] - 2026-10-21

### Added

- **Descarga por rangos en paralelo con reanudacion** (`RangedDownloader.kt`,
  `RangePlan.kt`). El fichero se pide en varios tramos HTTP `Range` a la vez
  y se ensambla en un unico fichero; si la descarga se interrumpe, se
  reanuda desde el ultimo tramo completo en vez de repetirlo todo.
  - `RangePlan` decide la division: reparto uniforme (la diferencia entre el
    tramo mayor y el menor es de 1 byte), minimo de 8 MB por tramo y 4
    tramos en paralelo como maximo.
  - `RangedDownloader` hace la red: sondea el servidor con `Range: bytes=0-0`
    (un 206 significa "admite rangos", un 200 significa "no"), escribe cada
    tramo en su offset con `FileChannel` y guarda los tramos completados en
    un `.parts` al lado del modelo.
  - Si el servidor no admite rangos, cae al flujo unico: el resultado es
    identico, solo que sin paralelismo.
  - `ModelDownloader` lo usa: la descarga de 1,7 GB del Gemma 2 2B se hizo
    por tramos y el `.parts` se borra al completarse.

### Fixed

- **`HttpURLConnection` no sigue los 308 (Permanent Redirect)**, que es lo que
  usa el mirror de HuggingFace (`hf-mirror.com` -> `huggingface.co`).
  `RangedDownloader` sigue las redirecciones a mano (308 incluido, hasta 5
  saltos). Sin esto la descarga por rangos fallaba con "HTTP 308" sin
  empezar.
- **El fichero preasignado de la descarga por rangos parecia completo.**
  Al escribir en un offset hace falta que el fichero tenga ese tamano, asi
  que se preasigna al tamano final: un fichero a medio descarga tiene el
  tamano completo y su tamano no dice nada. Ahora hay un marcador `.parts`
  al lado que delata la descarga en curso, y `isModelDownloaded()`,
  `isIncomplete()` y el chequeo de "ya existe" lo tienen en cuenta.
- **Los reintentos borraban el fichero y la marca de tramos**, que hacia
  imposible reanudar. Ahora se conservan entre intentos: solo se borra todo
  cuando el checksum falla de verdad.

### Fixed

- **El splitter de razonamiento no separaba el razonamiento de DeepSeek /
  Qwen / GLM** (`ReasoningSplitter.kt`). Los tests de caracterizacion
  (18, nuevos) destaparon 3 bugs:
  1. El marcador `" thinking"` **nunca se detectaba**: en el estado 0 se
     buscaba en `core`, que ya no tiene los blancos iniciales, y el marcador
     empieza por un espacio -> `findFirst` no lo encontraba nunca. Solo
     funcionaba el de Gemma (`<|channel>thought`). Efecto: con esos modelos
     el razonamiento se veia mezclado en la respuesta en vez de ir al
     desplegable.
  2. **El texto que precede al marcador se perdia**: el codigo emitia solo
     los blancos iniciales (`lead`) y luego borraba el buffer hasta el final
     del marcador, asi que el prefijo se descartaba sin emitirse.
  3. **Un marcador partido al final no se retenia**: la condicion para
     esperar mas datos comparaba `pendingTail(core)` (calculado sobre el
     texto CON los blancos) contra `core.length` (SIN ellos): magnitudes
     distintas que nunca coinciden. Con `"Hola<|chan"` el texto entero se
     emitia y el `<|chan` ya no se podia reconocer.
  Los tres estan corregidos y cubiertos por tests.

### Refactor — el contrato de la API local a un objeto puro

- **`OpenAiApi`** (`app/src/main/java/com/yumenode/ai/OpenAiApi.kt`)
  - La **superficie publica** de la app (lo que ven Hermes, OpenWebUI,
    Continue o cualquier otro cliente) sale de `ApiServer` a un objeto puro:
    el parseo de mensajes, el aplanado del contenido multimodal, los
    parametros de sampling, las respuestas `chat.completion` y
    `chat.completion.chunk`, el formato SSE y los cuerpos de error.
  - Los **5 cuerpos de error** escritos a mano y el helper `errJson()` (con
    sus 8 call sites) se unifican en `OpenAiApi.error()`: el JSON es
    **identico** (misma clave, mismo orden), pero ahora hay un unico sitio
    donde cambiarlo.
  - `ApiServer` baja de 511 a 457 lineas.
  - Los tipos de error tienen nombre: `OpenAiApi.ErrorType.INVALID_REQUEST`,
    `RATE_LIMIT`, `SERVER`, `SERVICE_UNAVAILABLE`.

### Added

- **28 tests JVM del contrato OpenAI** (`OpenAiApiTest.kt`): el contenido string
  se conserva, el array de partes concatena los textos y convierte las
  imagenes en `[image]`, los tipos de parte desconocidos se ignoran, el rol
  por defecto es `user`, una peticion solo de sistema no se sirve,
  `max_tokens` tiene prioridad sobre `max_completion_tokens`, la forma de
  `chat.completion` y de `chat.completion.chunk` es la de OpenAI, el primer
  chunk lleva el rol y los demas no, el evento SSE es `data: <json>` + linea
  en blanco, el marcador de fin es `data: [DONE]` y los cuatro tipos de
  error son los de OpenAI.

### Refactor — calculo de progreso de descargas a un objeto puro

- **`DownloadProgress`** (`app/src/main/java/com/yumenode/ai/DownloadProgress.kt`)
  - Tres formulas que vivian incrustadas en el bucle de descarga de
    `ModelDownloader` salen a un objeto puro y testeable: el **backoff
    exponencial** entre reintentos (1 s, 2 s, 4 s), el calculo de
    **velocidad / ETA / fraccion de progreso**, y la decision de **tamanio
    minimo aceptable** de un fichero descargado.
  - `INITIAL_RETRY_DELAY_MS` y `MAX_RETRIES` quedan definidos **una sola vez**
    (en `DownloadProgress`); la copia de `ModelDownloader` se borro.

### Added

- **18 tests JVM del progreso de descargas** (`DownloadProgressTest.kt`): el
  backoff dobla en cada intento, se deja de reintentar en el maximo o si el
  usuario cancela, la fraccion de progreso es correcta, la velocidad son
  bytes por segundo, el ETA son los segundos que faltan, el ETA es null sin
  velocidad, un tamano total desconocido no da progreso, y el tamano minimo
  respeta el ratio (97 % no llega, 99 % si).

### Fixed

- **Verificacion de checksum de las descargas: la deteccion de placeholders
  era fragil** (`DownloadIntegrity.kt`).
  `ModelDownloader.verifyChecksum()` identificaba los checksums de ejemplo
  del catalogo (`"a1b2c3d4e5f6..."`) comparando solo los **4 primeros
  hexagrafos**. Un SHA-256 real que empezara por `a1b2` (o por cualquiera de
  los 11 prefijos) se aceptaba **sin verificar nada**: la comprobacion se
  saltaba entera y el fichero se daba por bueno.
  Ahora un placeholder se reconoce por su **forma completa** (4 grupos de 4
  hex separados por puntos y acabando en `...`), no por un prefijo. Un hash
  real no puede confundirse con un placeholder, y la verificacion se
  mantiene activa en cuanto haya checksums de verdad.
  El hash SHA-256 y el calculo de "descarga incompleta" salen tambien a un
  objeto puro (`DownloadIntegrity`), con la logica antes mezclada en el
  descargador.

### Added

- **19 tests JVM de la integridad de descargas** (`DownloadIntegrityTest.kt`):
  los 9 placeholders del catalogo se detectan; un SHA-256 real **no** se
  confunde con un placeholder (este es el caso del bug corregido); un
  placeholder truncado si se intenta verificar; el hash de un contenido
  conocido (`"abc"`) es el correcto; la comparacion ignora mayusculas; un
  checksum equivocado se rechaza; y el calculo de descarga incompleta
  respeta el ratio del 90 % y trata como completo lo que no esta en el
  catalogo.

### Refactor — unificar los LayoutParams de la UI

- **`UiExt.matchWrap()` / `UiExt.wrapWrap()`** como fuente unica.
  `ApiBlockBuilder`, `ChatImageHandler` y `ModelsPage` tenian cada uno su
  copia local de los `LayoutParams` (con firmas distintas: sin parametros,
  con `topMargin`, con `leftMargin`). Ahora las tres delegan en las
  extensiones de `Context` de `UiExt.kt`, que ya eran la fuente comun.
  `UiExt.wrapWrap()` acepta `leftMargin` para cubrir la variante de
  `ModelsPage` sin cambiar sus 13 call sites.
- `UiHelpers.hintTextView()` pasa a ser privado: solo lo usa `numField()`.

### Refactor — una sola aritmetica de dp a px

- **`UiScale`** (`app/src/main/java/com/yumenode/ai/UiScale.kt`)
  - La conversion dp → px estaba **copiada en 7 sitios**: `UiExt.dp()`,
    `UiHelpers.dp()`, `ApiBlockBuilder.dp()`, `GalleryPage.dp()`,
    `ModelsPage.dp()`, `SegmentedSwitch.dpV()` y `ChatImageHandler.dp()`.
    Todas pasan ahora por `UiScale`.
  - Se conservaron **las dos convenciones** que coexistian, explicitas:
    truncado (la mayoria) y redondeo (`ChatImageHandler`). La diferencia es
    real: a 400dpi (densidad 2.5) un 3dp son 7.5px — truncar da 7 y redondear
    da 8. La variante de redondeo tambien habia reaparecido como copia en
    `ChatImageHandler`, sin relacion visible con la fuente comun.
  - La aritmetica vive fuera de Android para que se pueda comprobar en JVM:
    `Context.dp()` depende de `resources`, que no existe en un test plano.

### Added

- **12 tests JVM de la escala** (`UiScaleTest.kt`): truncado y redondeo (que
  difieren en 1px como maximo, y solo en valores fraccionarios), el variante
  en coma flotante para tamanos de texto y grosores de linea, y el alineado a
  multiplo de paso que exigen los multiples de 64 de sd.cpp.

### Refactor — presupuesto de contexto a un objeto puro

- **`ContextBudget`** (`app/src/main/java/com/yumenode/ai/ContextBudget.kt`, 81 lineas)
  - `fitTokens` estaba **duplicado byte a byte** en `ChatManager` y en
    `AttachmentHandler`: los dos recortaban el texto por el mismo algoritmo
    (corte por presupuesto de tokens, y si el corte cae en la segunda mitad
    se recorta al ultimo salto de linea anterior para no partir una frase).
    Ahora vive una sola vez, en forma pura, con las dos copias reducidas a
    delegaciones de una linea.
  - El calculo del presupuesto de la conversacion (`estimateConversationTokens`)
    sale de `ChatManager` al mismo objeto; el wrapper de cuatro lineas que
    `MainActivity` tenia encima tambien desaparece.
  - Codigo muerto barrido: `AttachmentHandler.estTokens()` dejo de usarse al
    delegar `fitTokens`, y el wrapper privado de `MainActivity` quedo sin
    llamadores al apuntar directamente a `ContextBudget`.

### Added

- **12 tests JVM del presupuesto de contexto** (`ContextBudgetTest.kt`): el
  recorte devuelve el texto intacto si cabe, corta cuando no cabe, corta en un
  salto de linea cuando el corte cae en la segunda mitad y no parte lineas a
  medias, y el coste por turno (texto + sobre de 12 tokens) con y sin el
  ultimo turno, con el prompt de dibujo y con el texto de un fichero adjunto.
  Al fijarlos aparecio un detalle que no era evidente leyendo el codigo: el
  mensaje actual lleva **su propio** sobre de 12 tokens ademas del sobre de
  cada turno, de modo que una conversacion vacia con un mensaje corto ya
  cuesta 13,2 tokens y no 1,2.

### Refactor — unificar los tres handlers de importacion de ficheros de dibujo

- **`DrawFileImporter` + `DrawFileImportHost`**
  (`app/src/main/java/com/yumenode/ai/DrawFileImporter.kt`)
  - `handlePickedLora()`, `handlePickedTaggerOnnx()` y `handlePickedTaggerCsv()`
    eran **el mismo handler copiado tres veces**: identicos salvo por la
    funcion de importacion, el texto de estado, el texto del toast y el
    refresco de la UI. Ahora los tres llaman a un unico `DrawFileImporter`.
  - El importer es **generico en el tipo del fichero** (`DrawFileImporter<T>`)
    y no depende de `android.net.Uri`: asi se puede probar en JVM sin
    Robolectric (`Uri.parse` es un stub de `android.jar` y ni se puede
    construir ni parsear en un test plano).
  - `DrawFileImportHost` expone **solo** lo que el importer necesita (marcar
    la app ocupada, mover la barra de progreso, poner textos). No puede tocar
    el motor, la sesion ni el estado de los modelos — el compilador lo
    garantiza.

### Added

- **5 tests JVM del importador** (`DrawFileImporterTest.kt`): fijan el **orden**
  de los pasos (ocupar -> progreso -> importar -> liberar -> resultado), que
  es lo que un refactor rompe en silencio: si el `setBusy(false)` se ejecuta
  antes de tiempo la app se queda bloqueada, y si el toast de exito se
  dispara en el error el usuario ve un mensaje falso. Tambien cubren que el
  refresco se ejecute siempre, que la URI llegue intacta a la importacion y
  que los callbacks de etapa y progreso se propaguen.
  Requiere `kotlinx-coroutines-test` (`runTest` + `advanceUntilIdle`) en el
  classpath de test.

### Fixed

- **CI: el build ya no muere al pedir el JDK 25** (`gradle/gradle-daemon-jvm.properties`
  eliminado, plugin `foojay-resolver-convention` quitado de `settings.gradle.kts`).
  Ese fichero (generado por `updateDaemonJvm` en `c94d492`) fijaba el daemon de
  Gradle en **JetBrains JDK 25** descargado de `api.foojay.io`. En CI, donde
  no esta cacheado, la descarga fallaba de forma **intermitente** con
  `400 Bad Request` en el HEAD, y el build moria antes de compilar:
  `Unable to download toolchain matching the requirements
  {languageVersion=25, vendor=JetBrains, ...}`.
  Los runs afectados fallaban a los ~1 min (abortando) mientras los que
  pasaban tardaban 4-5 min (descargando el JDK) — el sintoma de un
  rate-limit de foojay contra los runners de GitHub.
  El proyecto compila con `sourceCompatibility`/`targetCompatibility` 17 y el
  CI ya instala el JDK 17 con `setup-java`, asi que el JDK 25 no hacia falta
  para nada. Verificado simulando el CI con JDK 17 (Temurin 17.0.20.1):
  `compileDebugKotlin` y `testDebugUnitTest` salen **BUILD SUCCESSFUL**, el
  daemon arranca con `javaVersion=17` y ya no se pide ningun toolchain.

### Refactor — catalogo y decision de recarga del tagger

- **`TaggerStore` + `TaggerSession` + `TaggerSelection`**
  (`app/src/main/java/com/yumenode/ai/draw/TaggerStore.kt`, 145 lineas)
  - El catalogo del tagger (modelo ONNX + tabla de tags en `files/tagger/`) sale
    de `DrawPage` a un store sin dependencias de UI; `DrawPage` baja de 3,468 a
    3,469 lineas (el store añade la logica de recarga explicitada).
  - `DrawPage` conserva su API publica (`listTaggerModels()`,
    `listTaggerCsvs()`, `taggerModelFile()`, `taggerCsvFile()`,
    `currentTaggerModelName()`, `currentTaggerCsvName()`, `selectTaggerModel()`,
    `selectTaggerCsv()`) delegando en el store, asi que los call sites de
    `TaggerUi` no cambian.
  - Las claves `"selTaggerModel"` / `"selTaggerCsv"` quedan definidas **una
    sola vez** (`TaggerStore.KEY_SEL_MODEL` / `KEY_SEL_CSV`); ya no hay
    literales sueltos en `DrawPage`.
  - La decision de "el tagger cargado ya sirve" se modela como
    `TaggerSelection.isReadyWith(TaggerSession)` y la usan **los dos** call
    sites que antesTenian la comparacion duplicada: `ensureTaggerLoaded()` y
    `taggerReadyError()`.

### Refactor — catalogo de LoRA a un store

- **`LoraStore`** (`app/src/main/java/com/yumenode/ai/draw/LoraStore.kt`, 92 lineas)
  - El catalogo de LoRA (listado, seleccion activa, borrado) sale de `DrawPage`
    a un store sin dependencias de UI; `DrawPage` baja de 3,472 a 3,468 lineas.
  - `DrawPage` conserva su API publica (`listLoras()`, `hasLora()`,
    `activeLora()`, `selectLora()`, `deleteLora()`) delegando en el store, asi
    que los call sites de `MainActivity` no cambian.
  - La clave de preferencia `"selLora"` queda definida **una sola vez**
    (`LoraStore.KEY_SEL_LORA`); ya no hay literales sueltos en `DrawPage`.
  - La regla de prioridad de la seleccion (sesion > guardada > primera) queda
    documentada y fijada por tests, incluida la caida cuando el fichero
    seleccionado ya no esta en disco.

### Refactor — logica de parametros de dibujo a un objeto puro

- **`DrawParamsLogic`** (`app/src/main/java/com/yumenode/ai/draw/DrawParamsLogic.kt`, 136 lineas)
  - Los clamps de los parametros estaban **repetidos en tres sitios** dentro
    de `DrawPage` (generacion, upscale e img2img) con los mismos numeros
    escritos a mano: `coerceIn(1, 150)` para los pasos, `coerceIn(1f, 30f)`
    para el CFG, `coerceIn(0f, 2f)` para el peso de la LoRA, el alineado a
    multiplos de 64 con `coerceIn(64, 2048)`, la fuerza `coerceIn(0.05f, 0.99f)`,
    el tiling de VAE y los parametros del tagger.
  - Ahora cada regla vive **una sola vez** en `DrawParamsLogic` y `DrawPage`
    la usa en los 14 puntos donde estaba duplicada (29 llamadas).
  - Se extrajo tambien la matematica del hires fix, que no tenia ninguna
    cobertura: `hiresDenoise()` mapea la fuerza del slider (0.05–0.99) al
    rango que el hires nativo de sd.cpp usa bien (0.15–0.55), con los limites
    durs 0.10–0.60.
  - Sin cambio de comportamiento: los tests fijan los valores actuales.

### Added

- **Test de equivalencia del tagger** (`TaggerReadyEquivalenceTest.kt`, 125 lineas):
  reimplementa la logica ORIGINAL (la comparacion que estaba dentro de
  `DrawPage` antes del refactor) y la compara con la nueva en una matriz de
  128 combinaciones de estado (cargado/no cargado, modelo y tabla coincidentes
  o no, backend GPU y CPU). Un segundo test comprueba que la forma invertida
  de la funcion habria recarga un tagger que ya estaba listo: es el fallo
  silencioso que casi se cuela al cablear los dos call sites, y que ni el
  compilador ni los tests de la funcion aislada detectan.

- **18 tests JVM para el tagger** (`TaggerStoreTest.kt`): 8 del catalogo
  (solo se listan `.onnx` / `.csv`, ordenados por nombre; la seleccion
  guardada por **nombre** y su caida al primero cuando el fichero ya no
  existe) y 10 de la decision de recarga (nada cargado, modelo distinto,
  tabla distinta, cambio de backend GPU <-> CPU, y el caso en que el engine no
  tiene sesion aunque los nombres coincidan).

- **13 tests JVM para el catalogo de LoRA** (`LoraStoreTest.kt`, 161 lineas):
  solo se listan los `.safetensors` (extension sin distinguir mayusculas) y
  ordenados por nombre; la prioridad de la seleccion (la de la sesion gana
  sobre la guardada, y la guardada sobre la primera); la caida a la siguiente
  opcion cuando el fichero elegido ya no existe; la seleccion guardada por
  **nombre** (no por ruta, para sobrevivir a una restauracion de copia de
  seguridad); y el borrado.

- **21 tests JVM para la logica de parametros** (`DrawParamsLogicTest.kt`, 183 lineas):
  alineado a multiplos de 64 y acotado a 64..2048, defaults de cada parametro,
  clamps de pasos/CFG/LoRA/fuerza, la fuerza del upscale mapeada desde el
  progreso de la barra, los tamanos del upscale (2x alineado y acotado) y de la
  primera ronda del hires (tamaño original), la monotonia y los limites de
  `hiresDenoise`, y el tiling de VAE y los parametros del tagger.

### Refactor — extracción del store de model sets de dibujo

- **`ModelSetStore` + `ModelSet` a nivel de archivo** (`app/src/main/java/com/yumenode/ai/draw/ModelSetStore.kt`, 249 líneas)
  - La persistencia de los model sets (JSON `ponko-set.json` por set, ficheros
    sueltos legacy, selección, borrado, TAESD global) sale de `DrawPage` y pasa
    a un store sin dependencias de UI: `DrawPage` baja de 3,564 a 3,474 líneas.
  - `ModelSet` deja de ser una clase anidada de `DrawPage` y pasa a clase de
    nivel de archivo; `MainActivity` importa `com.yumenode.ai.draw.ModelSet`
    (antes `DrawPage.ModelSet`).
  - `DrawPage` mantiene su API pública (`listSets()`, `selectSet()`,
    `deleteSet()`, `clearSlot()`, `taesdFile()`, `activeTaesdPath()`,
    `assignTaesdToActiveSet()`) delegando en el store: los call sites de
    `MainActivity` y `TaggerUi` no cambian.
  - Fuente única de verdad: `KIND_SINGLE`/`KIND_MULTI`, `KEY_SEL_SET`,
    `KEY_TAESD_PATH` y `TAESD_MIN_BYTES` viven ahora en `ModelSetStore`;
    `DrawPage` los referencia (sus constantes privadas `KEY_SEL_SET` y
    `KEY_TAESD_PATH`, ya sin uso, se borraron).

### Added

- **21 tests JVM para el store** (`ModelSetStoreTest.kt`, 272 líneas;
  `FakePrefs.kt`, 89 líneas) — la lógica de disco y JSON de los model sets
  no tenía ninguna cobertura antes:
  - `safeId`: caracteres seguros, sustitución, recorte de `_`, fallback `"set"`,
    tope de 48 caracteres.
  - `listSets`: `.gguf` suelto → set legacy, el VAE suelto se cuelga del set
    en lugar de listarse aparte, los ficheros ocultos se ignoran.
  - Round-trip del JSON: nombre/kind/family, ficheros **dentro** del set por
    nombre y ficheros **fuera** por ruta absoluta, slots cuyo fichero ya no
    existe se descartan al leer, JSON corrupto se ignora.
  - Selección, borrado (con y sin directorio), `clearSlot` (quita el slot pero
    **no** borra el fichero) y TAESD (ruta, fichero ausente, fichero truncado).
- **`org.json` real en el classpath de test** (`app/build.gradle.kts`):
  `testImplementation("org.json:json:20240303")`. El `org.json` de `android.jar`
  es un stub que lanza `Method put in org.json.JSONObject not mocked`, así que
  sin esto la persistencia en JSON no se puede probar. **Solo afecta al
  classpath de test**: `debugRuntimeClasspath` no lo incluye y el APK no lo
  lleva.

### Added

- **Carga secuencial de los pesos del motor de dibujo** (`params_backend =
  "disk"`). sd.cpp ya separa los componentes del modelo (Conditioner /
  Diffusion / VAE) y el `ModelManager` los libera al terminar cada etapa
  (`ResidencyMode::Disk`): el pico de RAM pasa de "todos los componentes a
  la vez" a "solo el que toca".
  - SD 1.5: 2,11 GB -> 1,70 GB. SDXL: 3,46 -> 2,60 GB. FLUX: 21,4 -> 11,2 GB.
  - Los pesos se mmapean una vez; volver a una etapa no relee el flash
    (el kernel conserva las paginas en el page cache).
  - Conmutable en Ajustes -> "Drawing memory mode" (Alta velocidad / Baja
    memoria). Por defecto "Baja memoria".
- **Cuantizacion del cache KV de llama.cpp** (Q8_0 por defecto, antes F16).
  El cache K/V ocupaba el doble de RAM: con contextos de 32k son varios
  GB. Q8_0 es la recomendacion de llama.cpp y no se nota en la calidad.
  Selector en Ajustes (Q8_0 / Q4_0 / F16).
- **AAR de llama.cpp con el backend Vulkan compilado dentro**
  (`local-maven/net/ladenthin/llama-android-vulkan/5.1.0`). El AAR oficial
  de Maven Central solo trae CPU, asi que la opcion "GPU" del chat no
  podia hacer nada. El script reproducible esta en
  `tools/build-llama-vulkan.sh` (compila llama.cpp b10682 para arm64 con
  GGML_VULKAN=ON, usando el glslc y las cabeceras SPIRV del NDK).

### Fixed

### Known issues

- **La aceleracion GPU de GGUF en Android sigue sin estar lista.** Se
  compilo un llama.cpp con el backend Vulkan dentro (script reproducible en
  `tools/build-llama-vulkan.sh`, parches en `tools/patches/`), pero en este
  movil (Adreno 710, driver 0615.98) no es utilizable:
  - El dispatcher de Vulkan-Hpp se inicializaba solo con la instancia, asi
    que las funciones de dispositivo quedaban a NULL (SIGSEGV en 0x0). Se
    arreglo reinicializandolo con el device.
  - Aun asi, el driver no resuelve bien `vkWaitSemaphores` al cargar un
    modelo con capas en la GPU.
  - Y el AAR oficial de upstream con OpenCL tampoco vale: el compilador de
    shaders de Qualcomm peta (`libllvm-qcom.so` ->
    `QGPUI64EmulatePass::emulateModule`) al traducir el kernel de ggml.
  Como un SIGSEGV no se puede catchar, la opcion "GPU" del chat **pide**
  GPU pero **no activa** las capas (`GpuSupport.GGUF_GPU_EXPERIMENTAL =
  false`) y avisa al usuario. El AAR que se usa es el oficial de Maven
  Central (solo CPU).
- **El dibujo con backend Vulkan tambien falla en este driver** (preexistente
  a este trabajo: el proyecto ya compilaba sd.cpp con `SD_VULKAN ON`). Al
  crear el pipeline de computo, el driver de Adreno revienta
  (`ggml_vk_create_pipeline_func`). El backend por defecto sigue siendo
  CPU, asi que no se cambia el comportamiento de siempre.

### Fixed

- **ggml-vulkan: se comprueba que el driver exponga
  `vkGetBufferDeviceAddress`** (tambien en el ggml que usa el motor de
  dibujo, app/src/main/cpp/sd/ggml/). Algunos drivers anuncian la feature
  `bufferDeviceAddress` pero no exportan la funcion: al pedir la direccion
  del buffer se llamaba a un puntero nulo y el proceso moria con SIGSEGV en
  la direccion 0x0, al CARGAR el modelo
  (`ModelManager::alloc_params_buffers` -> `ggml_vk_create_buffer_device`).
  Ahora se comprueba y, si no esta, se apaga la feature (todos sus usos
  estan protegidos por `if (device->buffer_device_address)`).

### Verified

- **Carga secuencial de los pesos del dibujo, medida en el dispositivo**
  (Edge 50 Fusion, sd_turbo-f16-q8_0 de 1,88 GB, sin modelo de chat
  cargado):
  - "Baja memoria" (`params_backend = "disk"`): PSS **1,18 GB**, RSS 1,23 GB.
  - "Alta velocidad": PSS **1,50 GB**, RSS 1,60 GB.
  - Ahorro: **331 MB de PSS (-21,5 %)** con el mismo modelo.
  - En "Baja memoria" se genero una imagen completa ("Quitando ruido...
    paso 686/686 · 63 s"), 0 crashes.
- **Cache KV Q8_0**: el modelo carga y responde (Gemma 2 2B Q4_K_M,
  "Number: 12345 Thought: ...", ~4,7 tok/s), 0 crashes. El swap del
  proceso bajo de 525 MB a 14 MB respecto a la sesion con F16.

### Fixed

- **Dos parches en ggml-vulkan que lo hacian petar en Android**:
  1. El dispatcher de Vulkan-Hpp se inicializaba solo con la instancia, asi
     que las funciones de DISPOSITIVO (vkCreateBuffer, vkWaitSemaphores…)
     quedaban a NULL y llamarlas moria con SIGSEGV en la direccion 0x0 al
     cargar el modelo. Se re-inicializa con el device.
  2. Algunos drivers anuncian la feature `bufferDeviceAddress` pero no
     exportan `vkGetBufferDeviceAddress`; ahora se comprueba antes de
     fiarse de la feature.
- El manifiesto declara `android.hardware.vulkan` y `android.hardware.opencl`
  (`required="false"`): desde Android 12 el sistema no expone los
  dispositivos Vulkan a una app que no declare la feature.

### Verified

- `./gradlew :app:compileDebugKotlin` → BUILD SUCCESSFUL
- `./gradlew :app:testDebugUnitTest` → **273/273** tests pasan
  (`ChatSendLogicTest` 15, `ContextBudgetTest` 12, `DownloadIntegrityTest` 19,
  `DownloadProgressTest` 18, `DrawFileImporterTest` 5, `KvCacheConfigTest` 7,
  `ModelLoadDecisionTest` 22, `OpenAiApiTest` 28, `RangePlanTest` 23,
  `RangedDownloaderTest` 10, `ReasoningSplitterTest` 18,
  `ThreadRecommendationTest` 3, `UiScaleTest` 12, `draw.DistilledPresetsTest` 6,
  `draw.DrawParamsLogicTest` 21, `draw.LoraStoreTest` 13,
  `draw.ModelSetStoreTest` 21, `draw.TaggerReadyEquivalenceTest` 2,
  `draw.TaggerSessionTest` 10, `draw.TaggerStoreTest` 8;
  0 fallos, 0 errores, 0 omitidos)
- `./gradlew :app:assembleDebug` → BUILD SUCCESSFUL, `app-debug.apk` (73330663 bytes)
- **Descarga por rangos verificada en el dispositivo** (Edge 50 Fusion):
  - Gemma 2 2B Instruct Q4_K_M (1 708 582 752 bytes) descargado por tramos.
  - SHA-256 en el movil: `e0aee85060f168f0f2d8473d7ea41ce2f3230c1bc1374847505ea599288a7787`
  - SHA-256 en la API de HuggingFace: `e0aee85060f168f0f2d8473d7ea41ce2f3230c1bc1374847505ea599288a7787`
  - **Coinciden byte a byte**: el ensamblado por rangos coloca cada byte en
    su sitio. Es la prueba que importa: un tramo en el offset equivocado
    daria un fichero del tamano correcto pero corrupto.
  - El marcador `.parts` se borro al terminar y el modelo aparece como
    "Ya descargado" en el catalogo.
  - Cargado en la app: "Modelo de chat cargado (llama.cpp · CPU · reutilizacion
    KV)" y una inferencia real respondio "1.234.567.890" a 3,1 tok/s.
  - Sin crash: `adb logcat -d -b crash` vacio.
- **Ensamblado por rangos verificado contra el CDN real**: los primeros
  300 000 bytes descargados por rangos son **identicos byte a byte** a los
  que devuelve el servidor en una peticion normal.
- `debugRuntimeClasspath` no contiene `org.json` (el APK no cambia de tamaño
  ni de comportamiento respecto a antes del refactor)
- **Verificación en dispositivo** (Motorola Edge 50 Fusion, Android 16,
  ADB por Wi-Fi en `192.168.1.239:5555`):
  - APK debug instalado (`adb install -r`), app arranca (pid 29687) con el
    **buffer de crash vacío** (`adb logcat -d -b crash` sin trazas).
  - `ModelSetStore`: un set multiarchivo creado a mano en
    `files/draw/sets/misets/ponko-set.json` (con un slot **relativo** y otro
    **absoluto**) se listó como `misets_model.gguf [Multi-archivo] 2,92 GB`
    (1,46 + 1,46 GB: los dos slots se resolvieron bien). Al seleccionarlo se
    guardó `selSet=misets` en `shared_prefs/ponko.xml`, y al cargarlo se
    obtuvo **"Modelo de dibujo listo"** con
    `Listo: misets_model.gguf · CPU · 8Hilo · sd.cpp`.
  - Modelo single-file real (`stable-diffusion-v1-5-pruned-emaonly-Q4_0.gguf`)
    cargado también: `Listo: … · CPU · 8Hilo · sd.cpp`.
  - `LoraStore`: la LoRA instalada se detecta
    (`Instalado (desactivado): hyper-sd-sd15-1step (256,7 MB)`) y la
    preferencia `selLora=hyper-sd-sd15-1step.safetensors` quedó escrita.
  - `TaggerStore`: la tabla `selected_tags.csv` (248 KB) se detecta; sin
    modelo `.onnx` importado la UI muestra correctamente
    "Modelo de etiquetado no importado".
  - Los slots requeridos ausentes se reportan bien
    ("Faltan archivos requeridos: Modelo de difusión (DiT / UNet)").
- **Importación de una LoRA** (ejercita el `DrawFileImporter` unificado):
  importar `mi_lora_prueba.safetensors` desde Descargas deja el estado
  "LoRA importado", el fichero en `files/draw/lora/` y la LoRA listada en la
  UI ("Instalado (desactivado): mi_lora_prueba"). Sin crash. El fichero de
  prueba se borro despues.
- **Envío de un mensaje de chat** (ejercita el presupuesto de contexto):
  el mensaje sale en el hilo, la app sigue viva y el buffer de crash queda
  vacio.
- **Revisión visual de la unificación de `dp`** (afecta a los margenes de
  toda la UI): se recorrieron las paginas de dibujo, modelos, galeria y
  ajustes en el Edge 50 Fusion (densidad 400dpi). Todo renderiza sin
  solapamientos ni textos cortados; en la captura de la pagina de dibujo los
  presets de tamaño (64/128/256/384/512/Personalizado) quedan alineados y los
  margenes son identicos a antes del refactor. La captura de la sub-pestaña
  API (que usa `ApiBlockBuilder`) sale tambien sin deformaciones: campo de
  puerto, botones «Nueva clave» / «Borrar» alineados y «Iniciar servicio» a
  ancho completo.
- **API local probada contra el dispositivo real** (servidor en
  `http://192.168.1.239:8080`, modelo `llama-3.2-1b-instruct-q4_k_m.gguf`
  cargado):
  - `GET /health` → `{"status":"ok","role":"chat","model":"llama-3.2-1b-...","ready":true,"busy":false}`
  - `GET /v1/models` → `{"object":"list","data":[{"id":"llama-3.2-1b-...","object":"model","created":...,"owned_by":"ponko"}]}`
  - `POST /v1/chat/completions` sin `stream` → respuesta `chat.completion` con
    `choices[0].message` y bloque `usage` (`prompt_tokens` /
    `completion_tokens` / `total_tokens`).
  - Con `stream: true` → primer chunk con `delta.role = "assistant"`, chunks
    siguientes con solo `delta.content` y `finish_reason: null`, chunk final
    con `delta: {}` y `finish_reason: "stop"`, y cierre con `data: [DONE]`.
  - Contenido multimodal (`content` como array de partes): la parte de texto
    se concatena y la de imagen llega al modelo como `[image]`.
  - Los cuatro tipos de error responden con el formato de OpenAI:
    JSON invalido → `400 invalid_request_error`; peticion sin mensaje de
    usuario → `400 invalid_request_error`; sin modelo cargado →
    `503 service_unavailable`; ruta inexistente → `404 invalid_request_error`.

### Refactor — page extraction (incremental monolith reduction)

- **ModelLoadDecision extracted** (`ModelLoadDecision.kt`)
  - The *decision* layer of `toggleLoad()` moved into a pure object: gguf vs
    LiteRT detection, GPU intent, llama.cpp layer count, "actually on GPU"
    (requires a Vulkan-enabled build), the GPU→CPU fallback warning, and the
    model label (path minus directory).
  - **17 JVM characterization tests** pin each branch (asking for GPU is not
    the same as running on GPU — that distinction is the one the toast depends on).
  - `toggleLoad()` now calls the object; behavior unchanged. The orchestration
    (engine/native/coroutine) stays in `MainActivity`.

- **ChatInputBar extracted** (`ChatInputBar.kt`)
  - `buildInputBar()` left `MainActivity` for a dedicated class owning its six
    views (think checkbox, attachment preview strip + box, text field, ＋ button,
    ↑ button), wired through a narrow `InputBarHost` contract.
  - `MainActivity` keeps read-only getter delegations for those views, so the
    ~8 existing call sites (`toggleLoad`, `setBusy`, `onSendOrStop`, …) are
    unchanged. `MainActivity`: 3,496 → 3,437 lines.
  - Renamed the new field to `chatInputBar` to avoid colliding with the
    pre-existing `inputBar: View` (the chat page root).

- **ModelsPage extracted** (`fcd86be`)
  - Moved the entire `buildModelsPage()` body out of `MainActivity` into a new
    `ModelsPage.kt` (584 lines) owned by a narrow `ModelsHost` contract
    (`ModelsHost.kt`, 145 lines). `MainActivity` now only hosts the page.
  - `MainActivity` lost ~570 lines (3,891 remaining, was 4,427 pre-extraction).
  - The page is the single owner of its 43 views; `MainActivity` exposes them
    via read-only getter delegations — no double initialization.
  - Removed the orphan closing brace left by the off-by-one function deletion
    that had prematurely closed `MainActivity`.
  - Replaced the recursive ambiguous host callbacks
    `onDrawToggleClick()` / `onTaggerToggleClick()` with explicit
    `onDrawToggleClickRequested()` / `onTaggerToggleClickRequested()`, wired
    through `this@MainActivity`.
  - Fixed `ColorStateList` import (`android.content.res`, not `android.graphics`).
  - Fixed `themeMode` (`val`, not `var`) to satisfy the `SettingsHost` contract.

### Added
- **`ChatSendLogic` + characterization tests** (`ChatSendLogic.kt`, `ChatSendLogicTest.kt`)
  - Factored the pure, stateless logic out of `doSend()`: `composeSendText`
    (text/file merge), `computeSeedTitle` (18-char title fallback),
    `countImages` (`userImage` "|" split) and `buildTagHint` (tagger notice).
  - **15 JVM characterization tests** pin the current `doSend()` behavior
    *before* the refactor, so any drift fails the gate.
  - `doSend()` and `tagHint()` now delegate to `ChatSendLogic`; behavior
    preserved. `runRound()` is intentionally untouched (shared-state
    orchestration requires characterization coverage first).

### Changed
- **About-section portrait updated** — `res/drawable-nodpi/about_portrait.png`
  replaced with the new artwork at its **full 1408×768** aspect (no crop); the
  ImageView uses `matchWrap()` so the whole image is shown. No code change:
  `SettingsPage.kt` still uses `R.drawable.about_portrait`; renders landscape
  (950×543 px on device).

### Fixed
- **Startup crash** (`savedContainer` `lateinit` unassigned): the delegated
  getters resolved it; app now launches without
  `UninitializedPropertyAccessException` (verified on-device, pid 21195,
  crash buffer clean).
- **ETA formatter** (`Formatters.kt`): corrected the invalid `%h` format specifier
  (which prints the argument's `hashCode`) to `%d:%02d`, so hours ≥ 1 render as
  `1:16` instead of garbage. (Shared by UI and downloader via `Formatters.eta`.)

### Verified (device: Motorola Edge 50 Fusion, ADB over Wi-Fi)
- `compileDebugKotlin` → BUILD SUCCESSFUL
- `testDebugUnitTest` → 15/15 `ChatSendLogicTest` pass (no other JVM tests in tree)
- `assembleDebug` → app-debug.apk (73 MB)
- App starts; Models page renders: sub-tabs `Backend`/`CPU`/`Chat model`/`Draw model`/`Tagger`,
  `loadButton`, `savedContainer`, and navigation tabs all present.
- `doSend()` post-refactor: send tap does not crash (pid 23727 alive, crash buffer 0).
