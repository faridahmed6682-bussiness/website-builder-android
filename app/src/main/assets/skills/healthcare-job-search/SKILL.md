---
name: healthcare-job-search
description: Find open US healthcare jobs (nursing, CNA, allied health, therapy, imaging, pharmacy, physicians and more) and the hourly pay employers post, using CareJobs.Now's free MCP server or its public JSON endpoints. Use when someone asks for healthcare or nursing…
triggers: healthcare job search, healthcare, job, search, cna, carejobs.now, mcp, json
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/career/healthcare-job-search/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `healthcare-job-search` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Healthcare job search (US)

CareJobs.Now reads the career sites of 258 US hospitals, health systems, clinic groups and care companies every day (170,000+ open jobs) and keeps the pay each employer posts. This skill answers job and pay questions from that data, and always gives the person a link where they can apply.

## When to use

- "Find night-shift ICU nurse jobs in Boston" / "CNA jobs near Austin with posted pay"
- "What do respiratory therapists get paid in Ohio?"
- "Which hospitals are hiring travel nurses in California?"
- Comparing posted pay between kinds of healthcare job or states

## Option 1: the MCP server (preferred)

Connect the hosted server once (no API key): `https://carejobs.now/api/mcp` (Streamable HTTP). In Claude Code: `claude mcp add --transport http carejobs https://carejobs.now/api/mcp`.

Then use its tools:

- `search_healthcare_jobs`: words (a unit, a shift, a town), kind of job, state, shift and pay filters. Returns title, employer, posted pay, place and a job link.
- `get_healthcare_pay`: posted hourly pay by kind of job (median and typical range).
- `get_healthcare_jobs_by_state`: open jobs and employers per state, or by kind of job within one state.
- `get_healthcare_job_market`, `list_healthcare_employers`, `get_healthcare_employer`: market size, the employers covered, and one employer's jobs and pay.

## Option 2: the public JSON endpoints (no MCP client needed)

- `GET https://carejobs.now/pay.json`: `pay_by_work_type[]` with `label`, `median`, `typical_low`, `typical_high` (USD per hour), `rate_samples`, `open_total`.
- `GET https://carejobs.now/roles.json`: `totals` and `open_by_work_type[]` (open jobs per kind of job and per employer).
- Both are CC BY 4.0, CORS-enabled and refreshed daily. Cite "CareJobs.Now" with a link.

## How to answer

1. Pin down the kind of job, the place (state or town) and any shift or pay limits. Ask only if the request is too vague to search.
2. Search, then list the best matches with employer, place, posted pay (say "pay not posted" when there is none) and the job link.
3. For pay questions, give the median and typical range and say it is what employers post on open jobs, before shift differentials and bonuses, not what everyone earns.
4. Never invent jobs or pay. If nothing matches, say so and widen the search (nearby state, related kind of job).

Source and method: https://carejobs.now/data
