#!/usr/bin/env bash
# Yumenode AI · (c) 2026 visitor257 · MIT License
#
# Smoke test del servidor OpenAI-compatible de la app, pensado para correr
# contra el telefono por WiFi (o por `adb forward`).
#
# Uso:
#   tools/api-smoke.sh                      # usa http://192.168.0.143:8080
#   tools/api-smoke.sh http://localhost:8080
#   EMBEDDINGS=1 tools/api-smoke.sh …       # ademas prueba /v1/embeddings
#
# Requisitos: un modelo de chat cargado y el servicio API iniciado en la app.
# Sale con codigo 0 solo si todas las comprobaciones pasan.

set -uo pipefail

BASE="${1:-http://192.168.0.143:8080}"
PASS=0
FAIL=0
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

ok()   { printf '  \033[32mPASS\033[0m %s\n' "$1"; PASS=$((PASS+1)); }
bad()  { printf '  \033[31mFAIL\033[0m %s — %s\n' "$1" "${2:-}"; FAIL=$((FAIL+1)); }
head1(){ printf '\n\033[1m%s\033[0m\n' "$1"; }

# python3 se usa para parsear JSON; falla pronto si no esta.
command -v python3 >/dev/null || { echo "Falta python3"; exit 2; }
command -v curl    >/dev/null || { echo "Falta curl"; exit 2; }

py() { python3 -c "$@"; }

head1 "Base: $BASE"

# ---------------------------------------------------------------- /health
CODE=$(curl -s -o "$TMP/health.json" -w '%{http_code}' -m 10 "$BASE/health")
if [ "$CODE" = "200" ] && py "import json,sys; d=json.load(open('$TMP/health.json')); sys.exit(0 if d.get('status')=='ok' else 1)"; then
  MODEL=$(py "import json; print(json.load(open('$TMP/health.json')).get('model',''))")
  ok "/health (modelo: $MODEL)"
else
  bad "/health" "http=$CODE"
fi

# ---------------------------------------------------------------- /v1/models
CODE=$(curl -s -o "$TMP/models.json" -w '%{http_code}' -m 10 "$BASE/v1/models")
if [ "$CODE" = "200" ] && py "import json,sys; d=json.load(open('$TMP/models.json')); sys.exit(0 if d.get('data') else 1)"; then
  MID=$(py "import json; print(json.load(open('$TMP/models.json'))['data'][0]['id'])")
  ok "/v1/models (id: $MID)"
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -m 10 "$BASE/v1/models/$MID")
  [ "$CODE" = "200" ] && ok "/v1/models/{id}" || bad "/v1/models/{id}" "http=$CODE"
else
  bad "/v1/models" "http=$CODE"
fi

# ---------------------------------------------------------------- chat simple
cat > "$TMP/chat.json" <<'JSON'
{"model":"m","messages":[{"role":"user","content":"di hola en una palabra"}],"max_tokens":16}
JSON
CODE=$(curl -s -o "$TMP/chat.out" -w '%{http_code}' -m 120 \
  -X POST "$BASE/v1/chat/completions" -H 'Content-Type: application/json' -d @"$TMP/chat.json")
if [ "$CODE" = "200" ] && py "import json,sys; d=json.load(open('$TMP/chat.out')); sys.exit(0 if d['choices'][0]['message']['content'].strip() else 1)"; then
  ok "/v1/chat/completions (no-stream)"
else
  bad "/v1/chat/completions (no-stream)" "http=$CODE"
fi

# ---------------------------------------------------------------- finish_reason
cat > "$TMP/trunc.json" <<'JSON'
{"model":"m","messages":[{"role":"user","content":"cuenta hasta cien"}],"max_tokens":6}
JSON
curl -s -o "$TMP/trunc.out" -m 120 -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' -d @"$TMP/trunc.json"
FR=$(py "import json;print(json.load(open('$TMP/trunc.out'))['choices'][0].get('finish_reason',''))" 2>/dev/null)
[ "$FR" = "length" ] && ok "finish_reason=length al agotar max_tokens" \
                     || bad "finish_reason=length" "obtenido '$FR'"

# ---------------------------------------------------------------- stream
CODE=$(curl -s -N -o "$TMP/stream.out" -w '%{http_code}' -m 120 -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' \
  -d '{"model":"m","messages":[{"role":"user","content":"di hola"}],"max_tokens":16,"stream":true}')
if [ "$CODE" = "200" ] && grep -q 'data: \[DONE\]' "$TMP/stream.out" && [ "$(grep -c '^data: {' "$TMP/stream.out")" -ge 2 ]; then
  ok "stream SSE"
else
  bad "stream SSE" "http=$CODE"
fi

# ---------------------------------------------------------------- stream + usage
curl -s -N -o "$TMP/usage.out" -m 120 -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' \
  -d '{"model":"m","messages":[{"role":"user","content":"di hola"}],"max_tokens":16,"stream":true,"stream_options":{"include_usage":true}}'
if py "
import json,sys
chunks=[json.loads(l[6:]) for l in open('$TMP/usage.out') if l.startswith('data: {')]
u=[c for c in chunks if 'usage' in c]
sys.exit(0 if u and u[-1]['choices']==[] and u[-1]['usage']['total_tokens']>0 else 1)
"; then
  ok "stream_options.include_usage"
else
  bad "stream_options.include_usage" "sin chunk de usage"
fi

# ---------------------------------------------------------------- tool calling
cat > "$TMP/tools.json" <<'JSON'
{"model":"m","messages":[{"role":"user","content":"¿qué tiempo hace en Toluca?"}],
 "tools":[{"type":"function","function":{"name":"get_weather","description":"Clima de una ciudad",
   "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}],
 "tool_choice":"required","max_tokens":64}
JSON
curl -s -o "$TMP/tools.out" -m 120 -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' -d @"$TMP/tools.json"
if py "
import json,sys
d=json.load(open('$TMP/tools.out'))['choices'][0]
sys.exit(0 if d.get('finish_reason')=='tool_calls' and d['message'].get('tool_calls') else 1)
"; then
  ok "tool calling (tool_choice=required)"
else
  bad "tool calling" "sin tool_calls"
fi

# ---------------------------------------------------------------- response_format
cat > "$TMP/schema.json" <<'JSON'
{"model":"m","messages":[{"role":"user","content":"escribe un poema sobre el mar"}],
 "response_format":{"type":"json_schema","json_schema":{"name":"s","schema":{
   "type":"object","properties":{"status":{"type":"string","enum":["ok"]}},"required":["status"]}}},
 "max_tokens":64}
JSON
curl -s -o "$TMP/schema.out" -m 120 -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' -d @"$TMP/schema.json"
if py "
import json,sys
c=json.load(open('$TMP/schema.out'))['choices'][0]['message']['content']
try: d=json.loads(c)
except Exception: sys.exit(1)
sys.exit(0 if d.get('status')=='ok' else 1)
"; then
  ok "response_format json_schema"
else
  bad "response_format json_schema" "no devolvio el JSON del schema"
fi

# ---------------------------------------------------------------- determinismo
cat > "$TMP/seed.json" <<'JSON'
{"model":"m","messages":[{"role":"user","content":"nombra dos colores"}],"temperature":1.1,"seed":7,"max_tokens":20}
JSON
for i in 1 2; do
  curl -s -m 120 -X POST "$BASE/v1/chat/completions" -H 'Content-Type: application/json' \
    -d @"$TMP/seed.json" -o "$TMP/seed$i.out"
done
if py "
import json,sys
a=[json.load(open('$TMP/seed%d.out'%i))['choices'][0]['message']['content'] for (i) in (1,2)]
sys.exit(0 if a[0]==a[1] and a[0].strip() else 1)
"; then
  ok "seed reproducible"
else
  bad "seed reproducible" "dos llamadas con seed=7 difieren"
fi

# ---------------------------------------------------------------- /v1/completions
CODE=$(curl -s -o "$TMP/comp.out" -w '%{http_code}' -m 120 -X POST "$BASE/v1/completions" \
  -H 'Content-Type: application/json' -d '{"model":"m","prompt":"La capital de Mexico es","max_tokens":12}')
if [ "$CODE" = "200" ] && py "import json,sys; d=json.load(open('$TMP/comp.out')); sys.exit(0 if d['choices'][0]['text'].strip() else 1)"; then
  ok "/v1/completions (legacy)"
else
  bad "/v1/completions (legacy)" "http=$CODE"
fi

# ---------------------------------------------------------------- 429
cat > "$TMP/long.json" <<'JSON'
{"model":"m","messages":[{"role":"user","content":"escribe un texto largo sobre grafos"}],"max_tokens":300}
JSON
curl -s -m 120 -X POST "$BASE/v1/chat/completions" -H 'Content-Type: application/json' \
  -d @"$TMP/long.json" -o /dev/null &
sleep 1
RA=$(curl -s -D - -o /dev/null -m 30 -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' \
  -d '{"model":"m","messages":[{"role":"user","content":"hola"}],"max_tokens":4}' \
  | tr -d '\r' | awk 'tolower($0) ~ /^retry-after:/ {print $2}')
[ -n "$RA" ] && ok "429 con Retry-After ($RA)" || bad "429 con Retry-After" "sin cabecera"
wait

# ---------------------------------------------------------------- embeddings (opcional)
if [ "${EMBEDDINGS:-0}" = "1" ]; then
  if py "
import json,sys
d=json.load(open('$TMP/health.json'))
sys.exit(0 if d.get('role')=='chat' else 1)
"; then :; fi
  curl -s -o "$TMP/emb.out" -m 120 -X POST "$BASE/v1/embeddings" \
    -H 'Content-Type: application/json' -d '{"input":["hola","mundo"]}'
  if py "
import json,sys
try: d=json.load(open('$TMP/emb.out'))
except Exception: sys.exit(1)
sys.exit(0 if len(d.get('data',[]))==2 and d['data'][0].get('embedding') else 1)
"; then
    ok "/v1/embeddings (2 vectores)"
  else
    bad "/v1/embeddings" "requiere cargar el modelo en Modo embeddings (409 si no)"
  fi
fi

# ---------------------------------------------------------------- logprobs
if curl -sS -m 300 -X POST "$BASE/v1/chat/completions" -H 'Content-Type: application/json' \
   -d '{"model":"x","max_tokens":6,"logprobs":true,"top_logprobs":3,"messages":[{"role":"user","content":"Di hola"}]}' \
   -o "$TMP/lp.out" 2>/dev/null; then
  if python3 -c "
import json,sys
try: d=json.load(open('$TMP/lp.out'))
except Exception: sys.exit(1)
c=d['choices'][0].get('logprobs') or {}
e=c.get('content') or []
sys.exit(0 if e and 'token' in e[0] and 'logprob' in e[0] and len(e[0].get('top_logprobs',[]))==3 else 1)
"; then
    ok "chat logprobs (token/logprob/top_logprobs)"
  else
    bad "chat logprobs" "falta choices[0].logprobs.content"
  fi
fi

# logprobs en streaming: cada chunk trae el texto y sus probabilidades
curl -sS -N -m 300 -X POST "$BASE/v1/chat/completions" -H 'Content-Type: application/json' \
  -d '{"model":"x","max_tokens":6,"stream":true,"logprobs":true,"messages":[{"role":"user","content":"Di hola"}]}' \
  -o "$TMP/lps.out" 2>/dev/null
if python3 -c "
import json,sys
lineas=[l[6:] for l in open('$TMP/lps.out') if l.startswith('data: ') and 'DONE' not in l]
tokens=[]
for l in lineas:
    try: d=json.loads(l)
    except Exception: continue
    lp=(d.get('choices') or [{}])[0].get('logprobs') or {}
    for e in lp.get('content') or []:
        if 'token' in e and 'logprob' in e: tokens.append(e['token'])
sys.exit(0 if tokens else 1)
"; then
  ok "logprobs en streaming (chunks por token)"
else
  bad "logprobs en streaming" "ningún chunk traía choices[0].logprobs.content"
fi

# n (varias respuestas) en chat simple
curl -sS -m 300 -X POST "$BASE/v1/chat/completions" -H 'Content-Type: application/json' \
  -d '{"model":"x","max_tokens":8,"temperature":0.9,"n":3,"messages":[{"role":"user","content":"Di una fruta"}]}' \
  -o "$TMP/n.out" 2>/dev/null
if python3 -c "
import json,sys
try: d=json.load(open('$TMP/n.out'))
except Exception: sys.exit(1)
ch=d.get('choices') or []
sys.exit(0 if len(ch)==3 and [c['index'] for c in ch]==[0,1,2] else 1)
"; then
  ok "n=3 -> tres choices indexadas"
else
  bad "n=3" "no devolvió tres choices 0,1,2"
fi

# n>1 con streaming se rechaza con explicación
code=$(curl -sS -m 60 -o "$TMP/ns.out" -w '%{http_code}' -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' \
  -d '{"model":"x","max_tokens":4,"n":2,"stream":true,"messages":[{"role":"user","content":"Di hola"}]}' 2>/dev/null)
if [ "$code" = "400" ] && grep -q "n>1 solo" "$TMP/ns.out"; then
  ok "n>1 + stream -> 400 explicativo"
else
  bad "n>1 + stream" "esperaba 400 explicativo, vi $code"
fi

# /infill (FIM): completa entre prefijo y sufijo, o explica por qué no puede
code=$(curl -sS -m 300 -o "$TMP/fim.out" -w '%{http_code}' -X POST "$BASE/infill" \
  -H 'Content-Type: application/json' \
  -d '{"input_prefix":"def suma(a, b):\n    return ","input_suffix":"\n\nprint(suma(1,2))","n_predict":16}' 2>/dev/null)
if [ "$code" = "200" ] && python3 -c "
import json,sys
try: d=json.load(open('$TMP/fim.out'))
except Exception: sys.exit(1)
sys.exit(0 if isinstance(d.get('content'), str) else 1)
"; then
  ok "/infill (FIM) devuelve content"
elif [ "$code" = "400" ] && grep -qi "FIM" "$TMP/fim.out"; then
  ok "/infill responde 400 explicando que el modelo no trae tokens FIM"
else
  bad "/infill" "esperaba 200 con content o 400 mencionando FIM, vi $code"
fi

# validación: sin prefijo/sufijo es un 400 claro
code=$(curl -sS -m 60 -o "$TMP/fim2.out" -w '%{http_code}' -X POST "$BASE/infill" \
  -H 'Content-Type: application/json' -d '{"n_predict":4}' 2>/dev/null)
if [ "$code" = "400" ] && grep -q "input_prefix" "$TMP/fim2.out"; then
  ok "/infill sin prefijo/sufijo -> 400"
else
  bad "/infill sin campos" "esperaba 400, vi $code"
fi

# /tokenize y /detokenize: ida y vuelta
curl -sS -m 120 -X POST "$BASE/tokenize" -H 'Content-Type: application/json' \
  -d '{"content":"Hola, mundo"}' -o "$TMP/tok.out" 2>/dev/null
if python3 -c "
import json,sys
try: d=json.load(open('$TMP/tok.out'))
except Exception: sys.exit(1)
t=d.get('tokens') or []
sys.exit(0 if d.get('count',0)>0 and len(t)>0 and all(isinstance(x,int) for x in t) else 1)
"; then
  ok "/tokenize (ids del tokenizador real)"
  python3 -c "
import json
d=json.load(open('$TMP/tok.out'))
open('$TMP/detok.in','w').write(json.dumps({'tokens':d['tokens']}))"
  curl -sS -m 120 -X POST "$BASE/detokenize" -H 'Content-Type: application/json' \
    -d @"$TMP/detok.in" -o "$TMP/detok.out" 2>/dev/null
  if python3 -c "
import json,sys
try: d=json.load(open('$TMP/detok.out'))
except Exception: sys.exit(1)
sys.exit(0 if d.get('content','').strip()=='Hola, mundo' else 1)
"; then
    ok "/detokenize devuelve el texto original"
  else
    bad "/detokenize" "no devolvió 'Hola, mundo'"
  fi
else
  bad "/tokenize" "sin tokens"
fi

# /v1/rerank: ordena por relevancia si hay reranker, o dice que este modelo no sirve
code=$(curl -sS -m 300 -o "$TMP/rr.out" -w '%{http_code}' -X POST "$BASE/v1/rerank" \
  -H 'Content-Type: application/json' \
  -d '{"query":"que es el KV cache","documents":["El cielo es azul.","El KV cache evita reprocesar el prompt."]}' 2>/dev/null)
if [ "$code" = "200" ] && python3 -c "
import json,sys
try: d=json.load(open('$TMP/rr.out'))
except Exception: sys.exit(1)
r=d.get('results') or []
sys.exit(0 if len(r)>=1 and 'relevance_score' in r[0] and 'index' in r[0] else 1)
"; then
  ok "/v1/rerank ordena documentos"
elif [ "$code" = "400" ] && grep -qi "rerank" "$TMP/rr.out"; then
  ok "/v1/rerank avisa de que el modelo cargado no es reranker"
else
  bad "/v1/rerank" "esperaba 200 con results o 400 explicando rerank, vi $code"
fi

# ---------------------------------------------------------------- Anthropic y Responses
head1 "Anthropic (/v1/messages)"

code=$(curl -sS -m 300 -o "$TMP/an.json" -w '%{http_code}' -X POST "$BASE/v1/messages" \
  -H 'Content-Type: application/json' -H 'anthropic-version: 2023-06-01' \
  -d '{"model":"x","max_tokens":30,"system":"Eres breve.","messages":[{"role":"user","content":"Di solo: hola"}]}' 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
d=json.load(open('$TMP/an.json'))
c=d.get('content') or []
exit(0 if d.get('type')=='message' and d.get('stop_reason') and c and c[0].get('type')=='text' and (d.get('usage') or {}).get('input_tokens') else 1)
"; then
  ok "/v1/messages (bloques + usage)"
else
  bad "/v1/messages" "http=$code"
fi

code=$(curl -sS -m 300 -o "$TMP/ans.txt" -w '%{http_code}' -X POST "$BASE/v1/messages" \
  -H 'Content-Type: application/json' -d '{"model":"x","max_tokens":20,"stream":true,"messages":[{"role":"user","content":"Di hola."}]}' 2>/dev/null)
if [ "$code" = "200" ] && grep -q "event: message_start" "$TMP/ans.txt" && grep -q "event: message_stop" "$TMP/ans.txt" \
   && grep -q "content_block_delta" "$TMP/ans.txt"; then
  ok "/v1/messages stream (message_start … message_stop)"
else
  bad "/v1/messages stream" "http=$code"
fi

code=$(curl -sS -m 300 -o "$TMP/ant.json" -w '%{http_code}' -X POST "$BASE/v1/messages" -H 'Content-Type: application/json' -d '{
  "model":"x","max_tokens":120,
  "messages":[{"role":"user","content":"Que tiempo hace en Toluca? usa la herramienta."}],
  "tools":[{"name":"get_weather","description":"Clima","input_schema":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}]}' 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
d=json.load(open('$TMP/ant.json'))
tu=[b for b in (d.get('content') or []) if b.get('type')=='tool_use']
exit(0 if d.get('stop_reason')=='tool_use' and tu and tu[0].get('name')=='get_weather' and isinstance(tu[0].get('input'),dict) else 1)
"; then
  ok "/v1/messages con tools (input_schema -> tool_use)"
else
  bad "/v1/messages con tools" "http=$code"
fi

head1 "Responses (/v1/responses)"
code=$(curl -sS -m 300 -o "$TMP/rs.json" -w '%{http_code}' -X POST "$BASE/v1/responses" \
  -H 'Content-Type: application/json' \
  -d '{"model":"x","instructions":"Eres breve.","input":"Di solo: hola","max_output_tokens":20}' 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
d=json.load(open('$TMP/rs.json'))
o=d.get('output') or []
c=(o[0].get('content') if o else []) or []
exit(0 if d.get('object')=='response' and d.get('status')=='completed' and c and c[0].get('type')=='output_text' and (d.get('usage') or {}).get('total_tokens') else 1)
"; then
  ok "/v1/responses (output_text + usage)"
else
  bad "/v1/responses" "http=$code"
fi

code=$(curl -sS -m 300 -o "$TMP/rss.txt" -w '%{http_code}' -X POST "$BASE/v1/responses" \
  -H 'Content-Type: application/json' -d '{"model":"x","input":"Di hola.","max_output_tokens":20,"stream":true}' 2>/dev/null)
if [ "$code" = "200" ] && grep -q "event: response.created" "$TMP/rss.txt" && grep -q "event: response.completed" "$TMP/rss.txt"; then
  ok "/v1/responses stream (created … completed)"
else
  bad "/v1/responses stream" "http=$code"
fi

# ---------------------------------------------------------------- contadores de entrada
head1 "Tokens de entrada"

# el contador debe dar exactamente lo mismo que usage.prompt_tokens de la misma petición
code=$(curl -sS -m 60 -o "$TMP/it.json" -w '%{http_code}' -X POST "$BASE/v1/chat/completions/input_tokens" \
  -H 'Content-Type: application/json' -d '{"messages":[{"role":"system","content":"Eres breve."},{"role":"user","content":"Cuenta exacta"}]}' 2>/dev/null)
curl -sS -m 300 -o "$TMP/it_chat.json" -X POST "$BASE/v1/chat/completions" -H 'Content-Type: application/json' \
  -d '{"messages":[{"role":"system","content":"Eres breve."},{"role":"user","content":"Cuenta exacta"}],"max_tokens":8,"temperature":0}' 2>/dev/null
if [ "$code" = "200" ] && py "
import json
a=json.load(open('$TMP/it.json')).get('input_tokens')
b=(json.load(open('$TMP/it_chat.json')).get('usage') or {}).get('prompt_tokens')
exit(0 if a and b and a==b else 1)
"; then
  ok "/v1/chat/completions/input_tokens == usage.prompt_tokens"
else
  bad "/v1/chat/completions/input_tokens" "http=$code"
fi

code=$(curl -sS -m 60 -o "$TMP/ct.json" -w '%{http_code}' -X POST "$BASE/v1/messages/count_tokens" \
  -H 'Content-Type: application/json' \
  -d '{"system":"Eres breve.","messages":[{"role":"user","content":[{"type":"text","text":"Cuenta exacta"}]}]}' 2>/dev/null)
if [ "$code" = "200" ] && py "import json;exit(0 if json.load(open('$TMP/ct.json')).get('input_tokens') else 1)"; then
  ok "/v1/messages/count_tokens (Anthropic)"
else
  bad "/v1/messages/count_tokens" "http=$code"
fi

# con herramientas debe contar más: las instrucciones van en el prompt
code=$(curl -sS -m 60 -o "$TMP/it2.json" -w '%{http_code}' -X POST "$BASE/v1/chat/completions/input_tokens" \
  -H 'Content-Type: application/json' \
  -d '{"messages":[{"role":"user","content":"Cuenta exacta"}],"tools":[{"type":"function","function":{"name":"get_weather","description":"Clima","parameters":{"type":"object","properties":{"city":{"type":"string"}}}}}]}' 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
a=json.load(open('$TMP/it2.json')).get('input_tokens',0)
b=json.load(open('$TMP/it.json')).get('input_tokens',0)
exit(0 if a>b else 1)
"; then
  ok "input_tokens cuenta las instrucciones de las herramientas"
else
  bad "input_tokens con tools" "http=$code"
fi

# ---------------------------------------------------------------- visión (imagen en data URL)
# Con un modelo que ve → 200 con choices; sin mmproj → 400 explicando el motivo. Nunca en silencio.
cat > "$TMP/vis.json" <<'JSON'
{"messages":[{"role":"user","content":[{"type":"text","text":"¿qué ves?"},{"type":"image_url","image_url":{"url":"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg=="}}]}],"max_tokens":8}
JSON
code=$(curl -sS -m 60 -o "$TMP/vis.out" -w '%{http_code}' -X POST "$BASE/v1/chat/completions" \
  -H 'Content-Type: application/json' --data-binary @"$TMP/vis.json" 2>/dev/null)
if [ "$code" = "200" ] && grep -q '"choices"' "$TMP/vis.out"; then
  ok "visión (image_url data URL)"
elif [ "$code" = "400" ] && grep -qiE 'no ve imágenes|multimodal|litertlm' "$TMP/vis.out"; then
  ok "visión rechazada con motivo (modelo sin mmproj)"
else
  bad "visión (image_url)" "http=$code $(head -c 120 "$TMP/vis.out")"
fi

# ---------------------------------------------------------------- Ollama (/api/*)

# /props: contexto y plantilla del modelo cargado, sacados del GGUF
code=$(curl -sS -m 15 -o "$TMP/opr.json" -w '%{http_code}' "$BASE/props" 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
d=json.load(open('$TMP/opr.json'))
n=(d.get('default_generation_settings') or {}).get('n_ctx',0)
exit(0 if d.get('model_path') and n and n>0 else 1)
"; then
  ok "/props (contexto real del GGUF)"
else
  bad "/props" "http=$code"
fi

head1 "Ollama"

code=$(curl -sS -m 10 -o "$TMP/ov.json" -w '%{http_code}' "$BASE/api/version" 2>/dev/null)
if [ "$code" = "200" ] && py "import json;exit(0 if json.load(open('$TMP/ov.json')).get('version') else 1)"; then
  ok "/api/version"
else
  bad "/api/version" "http=$code (Ollama se anuncia como servidor; debe responder semver)"
fi

code=$(curl -sS -m 15 -o "$TMP/ot.json" -w '%{http_code}' "$BASE/api/tags" 2>/dev/null)
if [ "$code" = "200" ] && py "import json;d=json.load(open('$TMP/ot.json'));m=d.get('models') or [];exit(0 if m and all('name' in x and 'details' in x for x in m) else 1)"; then
  ok "/api/tags lista los modelos del disco"
else
  bad "/api/tags" "http=$code"
fi

# chat sin stream
code=$(curl -sS -m 300 -o "$TMP/oc.json" -w '%{http_code}' -X POST "$BASE/api/chat" -H 'Content-Type: application/json' \
  -d '{"model":"x","messages":[{"role":"user","content":"Di solo: hola"}],"stream":false,"options":{"num_predict":20}}' 2>/dev/null)
if [ "$code" = "200" ] && py "import json;d=json.load(open('$TMP/oc.json'));exit(0 if d.get('done') is True and (d.get('message') or {}).get('content') else 1)"; then
  ok "/api/chat stream=false"
else
  bad "/api/chat stream=false" "http=$code"
fi

# chat con stream: NDJSON, la ultima linea con done=true
code=$(curl -sS -m 300 -o "$TMP/ocs.ndjson" -w '%{http_code}' -X POST "$BASE/api/chat" -H 'Content-Type: application/json' \
  -d '{"model":"x","messages":[{"role":"user","content":"Cuenta hasta 3."}],"stream":true,"options":{"num_predict":24}}' 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
lineas=[l for l in open('$TMP/ocs.ndjson').read().splitlines() if l.strip()]
o=[json.loads(l) for l in lineas]
exit(0 if len(o)>1 and o[-1].get('done') is True and all('message' in x for x in o) else 1)
"; then
  ok "/api/chat stream=true (NDJSON)"
else
  bad "/api/chat stream=true" "http=$code"
fi

# tools en formato Ollama: argumentos como objeto
code=$(curl -sS -m 300 -o "$TMP/otc.json" -w '%{http_code}' -X POST "$BASE/api/chat" -H 'Content-Type: application/json' -d '{
  "model":"x","stream":false,
  "messages":[{"role":"user","content":"Que tiempo hace en Toluca? Usa la herramienta."}],
  "options":{"num_predict":80,"temperature":0.1},
  "tools":[{"type":"function","function":{"name":"get_weather","description":"Clima",
            "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}]}' 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
d=json.load(open('$TMP/otc.json'))
tc=(d.get('message') or {}).get('tool_calls') or []
exit(0 if tc and tc[0]['function']['name']=='get_weather' and isinstance(tc[0]['function']['arguments'],dict) else 1)
"; then
  ok "/api/chat con tools (argumentos como objeto)"
else
  bad "/api/chat con tools" "http=$code"
fi

# generate sin stream
code=$(curl -sS -m 300 -o "$TMP/og.json" -w '%{http_code}' -X POST "$BASE/api/generate" -H 'Content-Type: application/json' \
  -d '{"model":"x","prompt":"Escribe ok.","stream":false,"options":{"num_predict":12}}' 2>/dev/null)
if [ "$code" = "200" ] && py "import json;d=json.load(open('$TMP/og.json'));exit(0 if d.get('done') is True and d.get('response') else 1)"; then
  ok "/api/generate"
else
  bad "/api/generate" "http=$code"
fi

# format:"json" de Ollama -> decodificacion restringida a un objeto JSON
code=$(curl -sS -m 300 -o "$TMP/oj.json" -w '%{http_code}' -X POST "$BASE/api/chat" -H 'Content-Type: application/json' -d '{
  "model":"x","stream":false,"format":"json","options":{"num_predict":60,"temperature":0.1},
  "messages":[{"role":"user","content":"Devuelve un JSON con las claves nombre y edad de Ana, 30 anios."}]}' 2>/dev/null)
if [ "$code" = "200" ] && py "
import json
d=json.load(open('$TMP/oj.json'))
c=(d.get('message') or {}).get('content') or ''
try:
    o=json.loads(c.strip().strip('\`').replace('json\n','',1))
except Exception:
    exit(1)
exit(0 if isinstance(o,dict) and o else 1)
"; then
  ok "/api/chat con format=json devuelve JSON valido"
else
  bad "/api/chat format=json" "http=$code"
fi

# el registro de modelos de Ollama no existe aqui: debe decirlo, no fingir
code=$(curl -sS -m 15 -o "$TMP/op.json" -w '%{http_code}' -X POST "$BASE/api/pull" -H 'Content-Type: application/json' \
  -d '{"model":"llama3"}' 2>/dev/null)
if [ "$code" = "501" ] && grep -q '"error"' "$TMP/op.json"; then
  ok "/api/pull avisa de que no hay registro"
else
  bad "/api/pull" "esperaba 501 con error, vi $code"
fi

# ---------------------------------------------------------------- resumen
printf '\n\033[1m%d pass · %d fail\033[0m\n' "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
