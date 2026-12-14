---
name: pdf-fill-studio
description: Fill any PDF locally and place each value precisely in a visual editor. Use when the user wants to fill out a PDF form, enter data into a PDF, complete a tax/insurance/bank form, or position text on a flat/scanned PDF. Handles flat (field-less) PDFs…
triggers: pdf fill studio, pdf, fill, studio, tax/insurance/bank, flat/scanned, pdfs
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/document-processing/pdf-fill-studio/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `pdf-fill-studio` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# pdf-fill-studio

Fill a PDF locally, place the values precisely, then export. Flat PDFs use a browser editor;
AcroForm PDFs fill natively; the signature is always left blank for the user to sign.

## When to use
The user gives you a PDF to fill (form, claim, tax/bank/insurance document).

## Setup (once)
`pip install pdf-fill-studio` (provides the `pdf-fill-studio` command).
From source instead: `python3 -m venv .venv && .venv/bin/pip install -e .`, then use
`.venv/bin/pdf-fill-studio`.

## Flow
(Replace `form.pdf` and `profile.json` with the user's actual file paths.)
1. Start: `pdf-fill-studio form.pdf -o out/form_filled.pdf`. It detects the form type.
2. **AcroForm (native fields):** re-run with a profile of known facts:
   `pdf-fill-studio form.pdf -o out/form_filled.pdf --profile profile.json`.
   Matched fields fill automatically; it prints "Needs manual input: [...]" for the rest. Ask the
   user for each listed field, add them to the profile, re-run, then render to verify.
3. **Flat (no fields):** a local browser editor opens. Tell the user to type values, drag boxes
   onto the lines, nudge with arrow keys, and click "Export PDF". Comb fields (one box per
   character, e.g. postal code) are detected and filled one character per cell automatically.
4. **XFA:** tell the user this form type is not supported yet (open it in free Adobe Reader).
5. The filled PDF is written to `out/`. The user signs it themselves.

## Self-check (before declaring done)
Render and look: `python -m pdf_fill_studio.render_page out/form_filled.pdf out/preview`.
Check each value sits on its line / inside its cell, not too low or spilling outside. Apply
minimal coordinate corrections and re-bake if needed.

## Rules
- Never fill a signature field.
- Never store or hard-code a SIN, bank account, or card number (the profile matcher skips them).
- Everything runs locally; no document is uploaded.
