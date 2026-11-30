# Qwen contract fixtures (T02a)

EVERY file here is `ASSUMED — verify in T02b` (DEP-01). Assumption: an OpenAI-compatible server (vLLM style) behind HTTPS. Response/error shapes follow vLLM's `ModelList`/`ModelCard`, `ChatCompletionResponse`, `UsageInfo`, `ErrorResponse` definitions (`vllm/entrypoints/serve/engine/protocol.py`, `vllm/entrypoints/openai/chat_completion/protocol.py` on `main`). Hosts are `qwen.example.internal`; all ids and numbers are placeholders.

| Endpoint / case | File |
|---|---|
| `GET /v1/models` | `models-list.response.json` |
| `POST /v1/chat/completions` (non-streaming, `response_format: json_object`) | `chat-request.json`, `chat-response.json` |
| Output cut by `max_tokens` (`finish_reason: length`, invalid JSON) | `chat-response.truncated.json` |
| 400 (context overflow / bad parameter), 401, 429, 500, 503 | `error-<code>.response.json` |

Caveats: older vLLM releases return a flat error body (`{"object":"error","message",...}`); 401/429/503 usually come from a gateway, whose bodies may not be JSON; `max_model_len` appears on the model card only for vLLM.

T02b must confirm (run `scripts/env-check/qwen-check.sh`): the real model id (PRD DEP-01 names "Qwen3.8"); true `max_model_len` and max output tokens; auth header (Bearer or other); TLS (CA chain, or plaintext only with `smg.ai.qwen.allow-plaintext-http=true`); whether `response_format` JSON mode (or `json_schema`) is honored; latency for a tiny request; error body shapes and `Retry-After` on 429; concurrency limit (PRD PR-F018: at most 2).
