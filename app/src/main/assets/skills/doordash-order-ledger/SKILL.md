---
name: doordash-order-ledger
description: Accountability layer for agent-driven DoorDash ordering. Works with the doordash-audit-log hook (which appends every dd-cli invocation to an append-only audit log) and the /doordash-report command to answer 'what has my AI been ordering and what did it cost'…
triggers: doordash order ledger, doordash, order, ledger
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/doordash/doordash-order-ledger/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `doordash-order-ledger` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# DoorDash Order Ledger

Every dd-cli command the agent runs is recorded by the `doordash-audit-log` hook
in `~/.claude/dd-guard/audit.jsonl` — one versioned JSON line per event.
This skill teaches you to answer questions from that log instead of
guessing.

> Install the bundle: hook `doordash/doordash-audit-log` (the recorder), command
> `/doordash-report` (reconciled summaries), this skill (querying). Composes with
> doordash-spend-guard (shares the `~/.claude/dd-guard/` state directory) but runs
> standalone.

## Line schema (v1)

```json
{
  "v": 1,
  "ts": "2026-07-19T13:02:11",
  "session_id": "abc123",
  "cwd": "/Users/x/project",
  "command": "dd-cli search --query \"ramen near me\"",
  "event_type": "search | cart_mutation | checkout_url | history | login | other",
  "cart_uuid": "…or null",
  "order_uuid": "…or null",
  "exit_ok": true
}
```

Commands are secret-stripped before persisting and truncated to 500 chars.
The `v` field guards future schema changes — check it before assuming
fields.

## Query recipes (jq)

Answer from data, not memory:

```bash
# What did the agent do today?
jq -r 'select(.ts >= "2026-07-19") | "\(.ts) \(.event_type) \(.command)"' ~/.claude/dd-guard/audit.jsonl

# Checkout URLs issued this week (intents, not confirmed orders)
jq -r 'select(.event_type == "checkout_url" and .ts >= "2026-07-13")' ~/.claude/dd-guard/audit.jsonl

# Activity by type
jq -s 'group_by(.event_type) | map({type: .[0].event_type, n: length})' ~/.claude/dd-guard/audit.jsonl

# Which sessions touched carts?
jq -r 'select(.event_type == "cart_mutation") | .session_id' ~/.claude/dd-guard/audit.jsonl | sort | uniq -c

# Failed dd-cli calls (agent flailing?)
jq -r 'select(.exit_ok == false) | "\(.ts) \(.command)"' ~/.claude/dd-guard/audit.jsonl
```

When the user asks a money question ("how much this week?"), prefer
`/doordash-report` — it reconciles against real `dd-cli order history` and labels
intent-only numbers honestly. Raw checkout_url counts are intents: the
human may have abandoned the payment page.

## Honest semantics

- **checkout_url ≠ purchase.** It records that a link was issued. Only
  reconciliation against `order history` confirms money moved.
- Subtotals (when present via doordash-spend-guard's ledger) are pre-fee.
- The log records what went through Claude Code's Bash tool — orders placed
  by the human directly in a terminal or app are invisible to it.

## Maintenance

- **Rotation**: when audit.jsonl exceeds ~5 MB, rotate:
  `mv audit.jsonl audit-$(date +%Y%m).jsonl && gzip audit-*.jsonl` (keep the
  gzips; they are the history).
- **Never edit lines** — append-only is the audit property. Corrections go
  in reports, not in the log.
- **Privacy**: this is a plaintext record of eating habits and schedules.
  Keep `~/.claude/dd-guard/` out of repos and backups you share. Mention
  this to the user the first time you query the log in a session.
