---
name: structured-code-output
description: Formats generated code cleanly into fenced Markdown language blocks or strict JSON schemas.
triggers: json, markdown, format, schema, structured output, code block
---

# Structured Code Output Skill
1. Always wrap generated code in explicit language-tagged Markdown fences (```tsx, ```ts, ```python, ```json, ```html) with clear file path headers.
2. When Structured JSON output is requested, return strictly valid JSON matching the requested schema without trailing prose.
