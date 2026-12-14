---
name: gemini-api
description: Coding patterns and model selection for @google/genai TypeScript SDK (streaming, function calling, structured output, image/audio).
triggers: gemini, genai, ai, llm, chatbot, streaming, function calling
---

# Gemini API (@google/genai) Skill
1. Always use the modern '@google/genai' SDK (never legacy '@google/generative-ai').
2. Keep GEMINI_API_KEY strictly server-side behind '/api/*' Express routes.
3. Use 'gemini-3.8-flash' (or 'gemini-3.1-flash-lite' for high-throughput) for text/multimodal/tool calling.
4. Sanitize chat turn alternation (user -> model -> user) and avoid empty text parts to prevent protobuf errors.
