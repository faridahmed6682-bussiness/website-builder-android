---
name: pm-prioritize
description: Score and prioritize features or initiatives using RICE, ICE, or weighted scoring frameworks. Use when user says '/pm-prioritize', 'help me prioritize', 'what should I build next', or needs to rank competing options.
triggers: pm prioritize, prioritize, /pm-prioritize, help me prioritize, what should i build next, rice, ice
---

> **Source:** cal1888/claude-code-skills — `skills/genaipm-pm-skills/skills/pm-prioritize/SKILL.md`
> **License:** MIT (Copyright (c) 2026 Cal (@cal1888))
> **Original Claude Code skill:** `pm-prioritize` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# /pm-prioritize — Prioritization Framework

Score competing features, initiatives, or tasks to decide what to build next.

## Frameworks Available

### RICE (default)
- **Reach**: How many users/month will this affect? (number)
- **Impact**: How much will it move the needle per user? (0.25=minimal, 0.5=low, 1=medium, 2=high, 3=massive)
- **Confidence**: How sure are we about estimates? (100%=high, 80%=medium, 50%=low)
- **Effort**: Person-weeks to build (number)
- **Score** = (Reach × Impact × Confidence) / Effort

### ICE (quick mode)
- **Impact**: 1-10
- **Confidence**: 1-10
- **Ease**: 1-10 (inverse of effort)
- **Score** = Impact × Confidence × Ease

### Weighted Scoring (custom)
- User defines criteria and weights
- Each option scored 1-10 on each criterion
- Weighted sum produces final ranking

## Workflow

### Step 1: Collect Items

Ask: "What are you choosing between?" Accept:
- Free-text list
- Initiative names from initiatives.json
- "All active initiatives"

### Step 2: Choose Framework

Default to RICE. Suggest ICE for quick decisions (< 5 items, low stakes).
Suggest Weighted Scoring when criteria go beyond standard RICE dimensions.

### Step 3: Score

For each item, either:
- **Ask the user** for each dimension (interactive mode)
- **Estimate from context** using initiative data, KPIs, and market knowledge (auto mode)
- **Hybrid**: estimate first, ask user to adjust

Always show your reasoning for auto-estimates.

### Step 4: Present Results

Ranked table:
```
| # | Feature           | Reach | Impact | Conf | Effort | RICE  |
|---|-------------------|-------|--------|------|--------|-------|
| 1 | Onboarding V2     | 5000  | 2      | 80%  | 3      | 2,667 |
| 2 | API Rate Limiting | 1000  | 3      | 90%  | 4      | 675   |
```

Add commentary:
- "Clear winner" vs "Close call — tiebreaker needed"
- Sensitivity analysis: "If Onboarding effort is actually 5 weeks, it drops to #2"

### Step 5: Act on Results

- "Want me to update initiative priorities based on this ranking?"
- Update initiatives.json with new priority order if confirmed
- Log the prioritization in decisions history
