---
name: pm-launch-checklist
description: Pre-launch verification checklist for product releases. Covers product readiness, technical, marketing, support, legal, and rollback planning. Use when user says '/pm-launch-checklist', 'launch checklist', 'ready to ship?', 'go/no-go', or is preparing for a…
triggers: pm launch checklist, launch, checklist, /pm-launch-checklist, launch checklist, ready to ship, go/no-go, go/no
---

> **Source:** cal1888/claude-code-skills — `skills/genaipm-pm-skills/skills/pm-launch-checklist/SKILL.md`
> **License:** MIT (Copyright (c) 2026 Cal (@cal1888))
> **Original Claude Code skill:** `pm-launch-checklist` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# /pm-launch-checklist — Pre-Launch Verification

Structured go/no-go checklist before any product launch.

## Workflow

### Step 1: Launch Context

Ask:
- What are you launching? (feature, product, update)
- Target launch date?
- Audience size? (% rollout, beta, full)

### Step 2: Generate Checklist

Adapt based on launch scope. Full checklist:

**🎯 Product Readiness**
- [ ] Core user flows tested end-to-end
- [ ] Edge cases documented and handled
- [ ] Empty states and error states designed
- [ ] Mobile/responsive testing done
- [ ] Accessibility basics (keyboard nav, screen reader, contrast)
- [ ] Performance acceptable (page load < 3s, no memory leaks)

**🔧 Technical**
- [ ] Feature flag in place for kill switch
- [ ] Monitoring/alerts configured
- [ ] Database migrations tested
- [ ] API rate limits appropriate
- [ ] Rollback plan documented and tested
- [ ] Load testing done (if applicable)

**📣 Marketing & Distribution**
- [ ] Launch copy written (landing page, email, social)
- [ ] Screenshots/demo video ready
- [ ] Distribution channels identified
- [ ] Influencer/community seeding planned
- [ ] Analytics events tracking all key actions

**📞 Support & Ops**
- [ ] Support team briefed on new feature
- [ ] FAQ/help docs updated
- [ ] Known limitations documented
- [ ] Feedback collection mechanism in place

**⚖️ Legal & Compliance**
- [ ] Terms of service updated (if needed)
- [ ] Privacy policy covers new data collection
- [ ] GDPR/CCPA compliance checked
- [ ] Licensing for any new dependencies

**🔄 Rollback Plan**
- [ ] What triggers a rollback?
- [ ] How fast can we rollback?
- [ ] Who makes the rollback call?
- [ ] Communication plan if rollback needed

### Step 3: Score

Count completed items:
- **Green (>80%)**: Go for launch
- **Yellow (60-80%)**: Launch with documented risks
- **Red (<60%)**: Delay — here's what to fix first

### Step 4: Decision

Present: "Launch readiness: [score]%. Recommendation: [Go/Hold/Delay]"

If Go → "When should we schedule it?"
If Hold → "Here are the 3 items to close before launch."
If Delay → "Estimated time to ready: [X days]. Here's the critical path."

Save checklist to `hq/launches/YYYY-MM-DD-{slug}-checklist.md`
