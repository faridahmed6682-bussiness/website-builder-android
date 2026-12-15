---
name: gemini-omni-flash-api
description: Generate and edit video with Gemini Omni Flash via the Google GenAI SDK: text-to-video, image/video-referenced generation, frame transitions and extensions. Check current model, limits and pricing via the Gemini Docs MCP first.
triggers: gemini omni flash, omni flash api, gemini video generation, gemini video editing, text to video gemini, image to video gemini
---

# Gemini Omni Flash video API

Adapted as a concise local summary of the `gemini-omni-flash-api` skill from [google-gemini/gemini-skills](https://github.com/google-gemini/gemini-skills) (Apache License 2.0). The upstream body is not bundled verbatim; for current model names, parameters and limits, check the live Gemini API documentation first with the Docs MCP tools `mcp_gemini_docs_gemini_search_docs` (search) and `mcp_gemini_docs_gemini_get_doc` (read one page) when they are advertised this turn, instead of trusting memory — model ids and quotas change faster than this bundle.

## When to use

Generative video work with the Gemini Omni Flash model family:
text-to-video, image- or video-referenced generation,
first/last-frame transitions, extensions, and turn-by-turn
video editing through the official SDK.

## Workflow

1. Verify before coding: search the current docs with
   `mcp_gemini_docs_gemini_search_docs`, then read the exact page
   with `mcp_gemini_docs_gemini_get_doc`. Confirm the exact model
   id, supported durations/resolutions/aspect ratios, input
   media limits, regional availability and pricing — video
   models and their limits change often, and a wrong model id
   fails or silently costs more.
2. Keys server-side only (environment variable / secret store);
   never in chat, client code, the APK, or a committed file.
3. Inputs: validate and, where needed, pre-process source
   images/video (size, duration, format) to the documented
   limits before upload; keep the user's originals untouched.
4. Generation is asynchronous and metered: poll with backoff,
   handle timeouts/empty outputs honestly (including possible
   regional restrictions), cap retries, and warn about cost
   before generating — never loop-generate variations without
   the user's say-so.
5. Editing turns: keep each turn's prompt and output file
   traceable so the user can go back a step; do not overwrite
   the only copy of a previous result.
6. Rights/safety: only use media the user has rights to, and
   label AI-generated video as generated when publishing.
