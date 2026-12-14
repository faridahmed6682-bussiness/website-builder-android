---
name: pm-metrics
description: Define and track product metrics — North Star metric, input/output metrics, KPIs with targets. Creates metrics.json for the Command Center. Use when user says '/pm-metrics', 'define metrics', 'what should we track', 'set KPIs', or needs to establish a…
triggers: pm metrics, metrics, /pm-metrics, define metrics, what should we track, set kpis, input/output, kpis, metrics.json
---

> **Source:** cal1888/claude-code-skills — `skills/genaipm-pm-skills/skills/pm-metrics/SKILL.md`
> **License:** MIT (Copyright (c) 2026 Cal (@cal1888))
> **Original Claude Code skill:** `pm-metrics` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# /pm-metrics — Metrics Framework

Define your North Star, input metrics, and KPI targets.

## Workflow

### Step 1: North Star Discovery

Ask:
1. "What's the one metric that best captures the value your product delivers to users?"
2. "How often should it move?" (daily/weekly/monthly)

Guide toward a metric that is:
- **Leading** (predicts future success, not lagging)
- **User-centric** (measures value delivered, not vanity)
- **Actionable** (your team can influence it)

Examples by product type:
- SaaS: Weekly Active Users, Tasks Completed, Time Saved
- Marketplace: Transactions/week, GMV
- Content: Engaged Reading Time, Subscriber Growth Rate
- Developer Tools: API Calls/day, Projects Created

### Step 2: Input/Output Metrics Tree

Build a metrics tree:
```
North Star: Weekly Active Users
├── Input: New signups/week (acquisition)
├── Input: Activation rate (% complete onboarding)
├── Input: D7 retention (stickiness)
├── Output: Revenue/user (monetization)
└── Guardrail: Support tickets/user (quality)
```

For each metric:
- Current value (or best estimate)
- Target (30/60/90 day)
- Data source (how we measure it)
- Owner (who's responsible)

### Step 3: Generate metrics.json

```json
{
  "north_star": {
    "name": "Weekly Active Users",
    "current": 1240,
    "target": 2000,
    "target_date": "2026-06-30",
    "frequency": "weekly"
  },
  "kpis": [
    {
      "name": "DAU",
      "current": 1240,
      "target": 2000,
      "trend": "up",
      "category": "engagement",
      "source": "analytics"
    }
  ],
  "input_metrics": [...],
  "guardrails": [...],
  "last_updated": "2026-04-11"
}
```

### Step 4: Wire to Daily Brief

The brief engine reads `metrics.json` automatically:
- Section 2 (KPI Pulse) shows current vs target
- Flags metrics that haven't moved in 7 days
- Celebrates metrics that hit targets

### Step 5: Tracking Cadence

Suggest a tracking schedule:
- Daily: Check North Star + inputs
- Weekly: Full metrics review in retro
- Monthly: Adjust targets based on trends

Offer to schedule automated metric collection if data sources have APIs.

## Update Mode

```
/pm-metrics update DAU 1350
```

Quick update a single metric value. Timestamps automatically.
