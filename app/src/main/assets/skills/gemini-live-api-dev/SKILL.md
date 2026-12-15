---
name: gemini-live-api-dev
description: Build real-time voice/video apps with the Gemini Live API: bidirectional streaming, voice activity detection, session handling, ephemeral tokens and live transcription/translation. Check current models via the Gemini Docs MCP first.
triggers: gemini live api, gemini live, live api dev, gemini live voice, realtime gemini voice, gemini voice call api, live transcription gemini, ephemeral token gemini
---

# Gemini Live API development

Adapted as a concise local summary of the `gemini-live-api-dev` skill from [google-gemini/gemini-skills](https://github.com/google-gemini/gemini-skills) (Apache License 2.0). The upstream body is not bundled verbatim; for current model names, parameters and limits, check the live Gemini API documentation first with the Docs MCP tools `mcp_gemini_docs_gemini_search_docs` (search) and `mcp_gemini_docs_gemini_get_doc` (read one page) when they are advertised this turn, instead of trusting memory — model ids and quotas change faster than this bundle.

## When to use

Real-time, bidirectional audio/video/text conversations with
Gemini (voice assistants, live call features, live
transcription or translation), or migrating an older Live API
integration.

## Workflow

1. Verify before coding: search the current docs with
   `mcp_gemini_docs_gemini_search_docs`, then read the exact page
   with `mcp_gemini_docs_gemini_get_doc`. Confirm the Live model
   id, transport, audio formats/sample rates and session limits
   — these change between model generations.
2. Auth: a long-lived API key must never ship in a mobile/web
   client. Mint short-lived ephemeral tokens on your server and
   hand only those to the client, scoped as narrowly as the
   docs allow.
3. Audio pipeline: request mic permission with a clear reason,
   handle denial gracefully, resample to the documented input
   format, and play back streamed audio without blocking the UI
   thread. Test interruption/barge-in (user speaking over the
   model) and echo on a real phone speaker.
4. Sessions: expect disconnects and session time limits —
   implement reconnect with session resumption/context restore
   where the docs support it, and show an honest
   connecting/reconnecting state instead of a frozen call UI.
5. Tool calls during a live session: validate arguments, keep
   them fast or acknowledge asynchronously, and never run a
   destructive action from a spoken request without the same
   confirmation a typed request would get.
6. Privacy/cost: tell the user audio is streamed to Google,
   stop streaming the moment the call ends, and note that Live
   usage is metered — check current pricing/quota in the docs
   before promising it is free.
