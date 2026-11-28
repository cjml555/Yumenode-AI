# AGENTS.md — Yumenode AI

Guía canónica para agentes de código (Claude Code, OpenCode, Codex, Hermes, etc.)
que trabajen en este repositorio. Léela antes de tocar nada.

## Proyecto

App Android nativa (Kotlin) para correr modelos LLM **on-device**:

- **LiteRT-LM** (`.litertlm`) y **llama.cpp / GGUF** (`.gguf`) para chat.
- **sd.cpp** para generación de imágenes (Stable Diffusion / Flux / Qwen, etc.).
- **ONNX Runtime** para el tagger (`.onnx` + `.csv`).
- Servidor API local (OpenAI-compatible) para chat y dibujo.

| Dato | Valor |
|---|---|
| Paquete | `com.yumenode.ai` |
| Nombre visible | **Yumenode AI** |
| `minSdk` / `targetSdk` | 28 / 36 |
| ABI | solo `arm64-v8a` |
| Lenguaje | Kotlin + C++ (JNI) |

## Comandos

```bash
./gradlew assembleDebug            # APK debug
./gradlew test                     # tests unitarios
./gradlew compileDebugKotlin       # iteración rápida (sin nativo)
./gradlew assembleRelease          # APK/AAB release (requiere firma)
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- **Release**: crea y pushea un tag `vX.Y.Z`. `.github/workflows/release.yml`
  deriva `versionName` del tag y calcula
  `versionCode = major*10000 + minor*100 + patch` (ej. `v1.1.0` → `10100`),
  compila, firma y publica APK + AAB en GitHub Releases.
- El build **nativo** (CMake de `sd.cpp`) es el paso lento: para iterar usa
  `compileDebugKotlin`.

## Estructura

```
app/src/main/java/com/yumenode/ai/
  MainActivity.kt        núcleo de UI + orquestación (chat, header, tabs)
  ModelsPage.kt          pestaña Modelos/API (chat / draw / tagger)
  DownloadPage.kt        catálogo de descargas
  SettingsPage.kt        ajustes
  ThemeManager.kt        estado de tema (0=auto 1=claro 2=oscuro)
  YumenodeTheme.kt       paleta + backing de aliases C_*
  ThemeAliases.kt        interfaz de aliases C_* (fuente común)
  Constants.kt           request codes / preference keys
  ChatManager.kt         preparación de mensajes y tokens
  InferenceParamsBuilder.kt  parámetros gguf / litertlm
  VisionManager.kt       mmproj / visión
  draw/                  DrawPage, SdCppEngine (libyumenode_sd.so), TaggerEngine, GgufProbe
app/src/main/cpp/        sdcpp_jni.cpp, CMakeLists.txt (JNI: Java_com_yumenode_ai_draw_SdCppEngine_*)
app/src/main/res/        strings en values/ (default inglés) + values-zh/
```

## Convenciones (importantes)

- **Colores**: nunca hardcodear. Usa `pal` / `YumenodeTheme` y los aliases `C_*`
  vía `ThemeAliases`. El header es `#1A237E` con título/dot `#00F0FF` y subtexto `#8A96B4`.
- **Textos de UI**: van en `res/values/strings.xml`. Evita literales en Kotlin
  (hay deuda: se está migrando a ES/EN sin mezclar).
- **Tema en caliente**: `applyThemeInPlace()` reconstruye las vistas sin recrear la
  Activity (no perder motores nativos cargados).
- **Paquete**: `com.yumenode.ai`; librería nativa `libyumenode_sd.so`; los símbolos
  JNI deben llevar `Java_com_yumenode_ai_...`.
- **No** commitear claves, tokens, contraseñas ni credenciales.
- **Cambios grandes**: hazlos en una rama aparte y mergea solo si compila y se prueba.

## Verificación antes de terminar

1. `./gradlew compileDebugKotlin` (cambio chico) o `./gradlew assembleDebug`.
2. Si aplica a UI/runtime: instalar y revisar
   `adb logcat -d | grep -iE "FATAL|AndroidRuntime|ResourceNotFound"`.
3. No reportes como "hecho" algo que no compiló o no se probó.

## API local compatible con OpenAI (para agentes)

La app puede servir el modelo de chat **cargado en el dispositivo** por HTTP, con
formato OpenAI. Esto permite apuntar un agente local (OpenCode, Hermes, Codex, etc.)
al modelo del teléfono:

- **Estado de conversación en `files/slots/`**: el KV del slot 0 se guarda al pasar a segundo
  plano o al cambiar de conversación y se restaura en el primer turno de esa conversación (uno por
  carga de modelo). El nombre incluye modelo + `versionCode`; un fichero que no cargue se borra y
  se sigue sin restaurar. Para medir la ganancia: `n_prompt_tokens_processed` en `/metrics`.
- `GET /metrics`: contadores del motor (`llama-server`): tokens y ms de prefill, tokens generados,
  slots y `n_prompt_tokens_cached_total` (sirve para comprobar que la reutilización de prefijo
  funciona). Responde 501 con modelos LiteRT o de dibujo.
- `usage` en las respuestas es **conteo real con el tokenizador del modelo** (prompt renderizado
  con la plantilla incluida), no `caracteres / 4`; si no hay tokenizador se usa la heurística y
  sólo en ese caso.
- `GET /health`, `GET /v1/models`, `GET /v1/models/{id}`, `POST /v1/chat/completions`
  (soporta `stream` SSE), `POST /v1/completions` (legacy), `POST /v1/embeddings`
  (solo GGUF y con **Modo embeddings** activado al cargar el modelo: sin KV cache).
- `response_format` (`json_object` / `json_schema`) **sí** es decodificación restringida real:
  el schema viaja en `response_format` por el camino chat del binding (`streamChatCompletion`) y
  el servidor embebido lo convierte en gramática. `generateChat` (endpoint `/completion`)
  **descarta** los campos de chat (`response_format`, `json_schema`, `grammar`) sin avisar, y el
  campo `grammar` suelto se descarta igual: para restringir hay que usar el camino chat.
- `429` responde con `Retry-After: 1`; `finish_reason` es `"length"` si se agota `max_tokens`.
- Smoke test de la API contra el dispositivo: `tools/api-smoke.sh [base-url]`
  (`EMBEDDINGS=1` añade la prueba de embeddings). Sale con código 0 solo si todo pasa.
- Muestreo por petición: `top_p`, `top_k`, `min_p`, `seed`, `stop`, `frequency_penalty`,
  `presence_penalty`, `repeat_penalty`, `cache_prompt` (parseados en `SamplingParams`).
- **Binding inmutable**: `InferenceParameters.withXxx(...)` **devuelve una copia**; hay que asignar
  el resultado (`p = p.withXxx(v)`). Descartarlo compila y no hace nada — así se perdieron `stop`,
  `min_p` y las penalizaciones durante varias versiones.
- **Tool calling** (`tools` / `tool_choice`, formato OpenAI): solo con backend **GGUF**. Se atiende
  primero con la **plantilla de herramientas del modelo** (el AAR carga con `enableJinja`), y si no
  puede se usa el sobre JSON + gramática. `tool_choice: "required"` lo impone el sobre: el servidor
  embebido no lo fuerza por sí solo.
  El modelo recibe la descripción de las herramientas y se le obliga a responder un
  JSON válido (`withJsonSchema`, decodificación restringida), que la app traduce a
  `tool_calls` con `finish_reason: "tool_calls"`. Acepta historial con rol `tool`
  (el resultado se entrega al modelo como texto etiquetado). En streaming, la llamada
  llega en un único chunk con los argumentos completos.
- Puerto por defecto **8080** (configurable en la app).
- Auth opcional `Authorization: Bearer <key>`; la key se genera en
  **Models → API → New key**. Sin key, no hay comprobación (solo LAN de confianza).
- Requiere: modelo de chat cargado + **Start service** en Models → API.
- Config de agente (ej. OpenCode): provider `@ai-sdk/openai-compatible` con
  `baseURL: "http://<ip-del-telefono>:8080/v1"` y el id de modelo que devuelve
  `/v1/models`.
- Limitación: el servidor atiende **una petición a la vez** (responde 429 si está
  ocupado); los modelos pequeños (1B) son débiles para trabajo agéntico.
