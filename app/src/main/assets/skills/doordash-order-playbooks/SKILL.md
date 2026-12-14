---
name: doordash-order-playbooks
description: Named, context-bound saved DoorDash orders ('post-gym', 'late-night deploy') recalled through the DoorDash CLI (dd-cli) with a mandatory cart-diff before any checkout link is handed over. Use when the user names a saved order ('order my post-gym bowl', 'the…
triggers: doordash order playbooks, doordash, order, playbooks, post-gym, late-night deploy, order my post-gym bowl, cli
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/doordash/doordash-order-playbooks/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `doordash-order-playbooks` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# DoorDash Order Playbooks

Saved orders with names and contexts, recalled safely. A playbook maps a
human name ("post-gym", "late-night deploy", "Friday ramen") to a concrete
DoorDash order that can be rebuilt with `dd-cli order reorder` — plus enough
stored detail to **detect drift** (menu changes, price hikes, substitutions)
before the user is ever handed a checkout link.

> Unofficial community skill built on DoorDash's `doordash-oss/doordash-cli`.
> `dd-cli` must be installed, on PATH, and logged in (`dd-cli login`).

## Why this exists

`dd-cli order history` already lists past orders — but Claude has no
cross-session memory of *which* order is "the post-gym one", and plain
reordering silently accepts whatever the restaurant's menu says *today*:
substituted items, missing items, higher prices. This skill stores the
mapping AND makes a cart-diff against the stored baseline **mandatory**
before emitting any checkout URL. Silent drift becomes a caught event.

## State

Single JSON file: `~/.claude/dd-cli/playbooks.json`

```json
{
  "playbooks": {
    "post-gym": {
      "order_uuid": "<uuid from dd-cli order history>",
      "restaurant": "Sweetgreen",
      "items_summary": [
        { "name": "Harvest Bowl", "qty": 1, "price": 13.95 },
        { "name": "Lemonade", "qty": 1, "price": 3.5 }
      ],
      "baseline_total": 17.45,
      "tolerance_pct": 10,
      "contexts": ["post-gym", "gym", "workout"],
      "last_used": "2026-07-19",
      "times_used": 4
    }
  },
  "preflight": { "verified": false, "notes": "" }
}
```

Create the directory and file on first use (`mkdir -p ~/.claude/dd-cli`).
Prices are pre-fee subtotals — say so when presenting totals.

## Preflight (first use only — REQUIRED)

This skill assumes `dd-cli order reorder --order-uuid Y` returns a cart-uuid
that `cart show` and `order checkout-url` accept. That handoff is
load-bearing and must be verified empirically once per install:

1. Run `dd-cli order reorder --help` and `dd-cli order checkout-url --help`
   to confirm flags.
2. On the first real recall, after running `reorder`, confirm the output
   contains a cart-uuid and that `dd-cli cart show --cart-uuid <it>` works.
3. Record the outcome in `preflight.verified` (+ any format notes in
   `preflight.notes`) so future sessions skip this step.

If the handoff does NOT work as assumed, fall back to rebuilding the cart
manually (`dd-cli search` → `cart add-items`) and record that in
`preflight.notes`.

## Flow 1 — Recall (the main flow)

User says something like "order my post-gym bowl" / "the usual after the gym":

1. **Match**: fuzzy-match the request against playbook names and `contexts`.
   Ambiguous → ask. No match → offer Flow 2 (capture) instead.
2. **Rebuild**: `dd-cli order reorder --order-uuid <stored uuid>`. Capture
   the cart-uuid from the output.
3. **MANDATORY diff**: run `dd-cli cart show --cart-uuid <cart-uuid>` and
   compare against the stored `items_summary` + `baseline_total`:

   | | Stored | Current |
   |---|---|---|
   | Harvest Bowl | USD 13.95 | USD 14.95 ⬆ |
   | Lemonade | USD 3.50 | ❌ missing |
   | **Subtotal** | **USD 17.45** | **USD 14.95** |

   Present the diff table to the user. Never skip this step, even when
   everything matches — say "matches your baseline" explicitly.
4. **Gate**: if items are missing/substituted, or the subtotal exceeds
   `baseline_total` by more than `tolerance_pct`, STOP and ask the user how
   to proceed (accept, edit cart via `cart remove-item`/`cart add-items`, or
   abort). Do NOT hand over a checkout link silently.
5. **Checkout**: only after the diff is shown (and approved when the gate
   tripped): `dd-cli order checkout-url --cart-uuid <cart-uuid>`. Hand the
   URL to the user — payment always happens on the DoorDash page, by the
   human.
6. **Update**: bump `last_used` / `times_used`; if the user accepted new
   prices, offer to refresh `items_summary` and `baseline_total`.

## Flow 2 — Capture

After ANY completed order (via playbook or bespoke), offer once — don't nag:
"Want to save this as a playbook?" If yes:

1. `dd-cli order history` — take the most recent order's uuid.
2. Ask for a name and optional context words ("when should I suggest this?").
3. Write the entry with `items_summary` and `baseline_total` from the cart
   that was just built (or from the history entry if it shows detail).
4. Default `tolerance_pct`: 10.

## Flow 3 — Staleness / self-heal

When `order reorder` fails or the diff shows the restaurant no longer offers
the stored items:

1. Tell the user the playbook is stale and why.
2. `dd-cli search --query "<restaurant name>"` — confirm the restaurant still
   exists on DoorDash. Gone → offer to retire the playbook or find a
   replacement.
3. Rebuild an equivalent cart (`cart add-items`, navigating with `--help` as
   needed), confirm with the user, and after a successful checkout-url
   handoff refresh the playbook's `order_uuid` from `dd-cli order history`.

## Rules

- **Never emit a checkout URL without showing the diff first.** This is the
  contract of the skill.
- Read uuids from real command output; never fabricate or guess them.
- One capture offer per order, max. Respect a "no".
- Totals you can verify are pre-fee subtotals; final totals (fees, tip, tax)
  appear only on the DoorDash payment page. Say so.
- If `dd-cli` reports auth/waitlist errors, stop and tell the user to run
  `dd-cli login` — don't retry in a loop.
