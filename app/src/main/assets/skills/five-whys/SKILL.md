---
name: five-whys
description: Use for the 5 Whys, or when the user wants the root cause of a failure: 'why did this happen?', 'this keeps breaking', 'write the postmortem', 'find the real cause'. Asks why repeatedly with evidence at each step, then sets countermeasures. Skip for one-off…
triggers: five whys, five, whys, why did this happen, this keeps breaking, write the postmortem, find the real cause
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/productivity/five-whys/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `five-whys` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Five Whys

A root-cause method from the Toyota Production System. Ask "why" of the previous answer until you reach a cause you can change, and check each link with evidence.

## When to use

- An incident, outage, defect, missed deadline or process failure needs its real cause.
- A problem repeats after quick fixes.
- A postmortem or retrospective needs a causal chain, not a list of symptoms.

Skip: a typo or one-line bug whose cause is already visible, or questions about metrics that need data analysis rather than a causal chain.

## Before you start

1. State in one block: **Problem statement** (what happened, where, when, impact, in observable terms) and **Pass** (Chain, Check, Branch if needed, Countermeasures).
2. **Gather first.** Read logs, commits, tickets, timelines and configs before answering any "why". Mark each answer `verified` (you saw evidence) or `hypothesis` (plausible, not yet checked). Ask up to 3 questions only for facts tools cannot reach.
3. **Light path.** Small ask: the chain in 3-5 lines, one countermeasure per root cause.

## Steps

### 1. Chain
Write the problem, then ask why. Each "Why" answers the previous answer, not the original problem.

| # | Why did that happen? | Status | Evidence |
|---|----------------------|--------|----------|
| 1 | ... | verified / hypothesis | file, log line, ticket |

Five is a guide. Stop earlier or later when you reach a cause that is (a) within the team's control and (b) such that fixing it would have prevented the problem.

### 2. Check
- **Reverse test:** read the chain from the bottom up with "therefore". Each step must follow from the one below.
- **Stop test:** if the last answer is "human error", "not enough time" or "bad luck", ask why once more. These describe a missing safeguard, not a cause.
- Mark any link still `hypothesis`; list how to verify it.

### 3. Branch (only if causes split)
When one "why" has several valid answers, follow each as its own chain. If the causes spread across many areas, group them under People, Process, Tools, Environment, Data or Measurement (a fishbone view) and chain the top two or three.

### 4. Countermeasures
For each root cause:
- **Contain:** stop the damage now.
- **Fix:** remove the cause.
- **Prevent:** a check or guardrail so it cannot recur.
- **Owner and date**, or "to be assigned".

## Pitfalls

- Jumping to a favorite cause and filling the chain backward to justify it.
- Asking "who" instead of "why". Blame ends the chain early; look for the missing safeguard.
- Single-chain thinking on a complex failure. Branch when there are several causes.
- Stopping at a cause nobody can change (for example "the vendor was down") without asking why there was no fallback.
- Treating `hypothesis` rows as findings in the summary.

Worked example: [references/example.md](references/example.md).

## Checklist

- [ ] Problem statement is observable (what, where, when, impact)
- [ ] Each why answers the previous answer; each row is `verified` or `hypothesis`
- [ ] Reverse test passed; no chain ends at "human error"
- [ ] Branches followed where causes split
- [ ] Countermeasures cover contain, fix, prevent, with owners
