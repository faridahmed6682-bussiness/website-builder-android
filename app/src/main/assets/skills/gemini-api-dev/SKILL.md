---
name: gemini-api-dev
description: Build with the Gemini API in app code: text and multimodal generation, chat, streaming, function calling, structured output, image/audio, and migrating older Gemini code. Check current models via the Gemini Docs MCP first.
triggers: gemini api dev, gemini api development, build with gemini api, gemini sdk, google genai sdk, gemini function calling, gemini structured output, migrate gemini api
---

# Gemini API development

Adapted as a concise local summary of the `gemini-api-dev` skill from [google-gemini/gemini-skills](https://github.com/google-gemini/gemini-skills) (Apache License 2.0). The upstream body is not bundled verbatim; for current model names, parameters and limits, check the live Gemini API documentation first with the Docs MCP tools `mcp_gemini_docs_gemini_search_docs` (search) and `mcp_gemini_docs_gemini_get_doc` (read one page) when they are advertised this turn, instead of trusting memory — model ids and quotas change faster than this bundle.

## When to use

Writing or fixing application code that calls the Gemini API —
generation, multi-turn chat, multimodal input, streaming,
function calling / tool use, structured (JSON) output, or
migrating older Gemini integration code to the current SDK.

## Workflow

1. Verify before coding: search the current docs with
   `mcp_gemini_docs_gemini_search_docs`, then read the exact page
   with `mcp_gemini_docs_gemini_get_doc`. Confirm the model id,
   SDK package/method names and any parameter you are about to
   use. Never invent a model name from memory.
2. Use the official Google GenAI SDK for the project's language
   rather than hand-rolled HTTP, unless the docs say otherwise
   for that surface.
3. Keys: read the API key from a server-side environment
   variable / secret store only. Never put a key in chat,
   generated client code, the APK, or a committed file; a
   browser/mobile client must call your own backend, which
   holds the key.
4. Handle the boring paths: timeouts, 429 rate limits with
   backoff (never hammer-retry), empty/blocked responses, and
   streaming partial results. Validate structured output
   against your schema before trusting it.
5. Function calling: declare tools with tight schemas, validate
   arguments server-side, and treat model-chosen arguments as
   untrusted input.
6. Cost/quota: pick the smallest model that does the job, cap
   output tokens, and say plainly when a feature needs a paid
   tier or quota the user may not have — never promise it is
   free without checking the docs.
