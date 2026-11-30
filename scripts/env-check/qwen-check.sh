#!/usr/bin/env bash
# Usage: QWEN_URL=https://qwen.host[:port] QWEN_API_KEY=... [QWEN_MODEL=id] [ALLOW_HTTP=1] ./qwen-check.sh
# Sends one tiny benign prompt. HTTP is refused unless ALLOW_HTTP=1.
. "$(dirname "$0")/common.sh"; need QWEN_URL
case "$QWEN_URL" in https://*) ;; http://*) [ "${ALLOW_HTTP:-}" = 1 ] || { echo "refusing plaintext HTTP (set ALLOW_HTTP=1 to override)" >&2; exit 2; } ;; *) echo "QWEN_URL must start with https://" >&2; exit 2;; esac
AUTH_CFG=""; [ -n "${QWEN_API_KEY:-}" ] && AUTH_CFG="header = \"Authorization: Bearer $QWEN_API_KEY\""
A="${QWEN_URL%/}"
echo "== models"; call qwen-models "$A/v1/models"
M="${QWEN_MODEL:-$(jq -r '.data[0].id // empty' "$OUT/qwen-models.body" 2>/dev/null)}"
jq -r '.data[]?|"model \(.id) max_model_len=\(.max_model_len // "n/a")"' "$OUT/qwen-models.body" 2>/dev/null
[ -n "$M" ] || { echo "no model id: set QWEN_MODEL" >&2; exit 1; }
echo "== completion ($M)"
jq -n --arg m "$M" '{model:$m,messages:[{role:"user",content:"Reply with JSON {\"ok\":true} and nothing else."}],max_tokens:32,temperature:0,stream:false,response_format:{type:"json_object"}}' > "$OUT/qwen-request.json"
call qwen-chat "$A/v1/chat/completions" -H 'Content-Type: application/json' --data-binary @"$OUT/qwen-request.json"
jq -r '"finish=\(.choices[0].finish_reason) usage=\(.usage|tostring) content=\(.choices[0].message.content)"' "$OUT/qwen-chat.body" 2>/dev/null
echo "raw outputs in $OUT/ (status file holds HTTP code and total seconds)"
