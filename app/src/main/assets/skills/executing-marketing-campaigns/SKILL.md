---
name: executing-marketing-campaigns
description: Plans, creates, and optimizes marketing campaigns including content strategy, social media, email, and analytics. Helps develop go-to-market strategies, campaign messaging, and performance measurement.
triggers: executing marketing campaigns, executing, marketing, campaigns
---

> **Source:** aitmpl (claude-code-templates, davila7) — `cli-tool/components/skills/creative-design/executing-marketing-campaigns/SKILL.md`
> **License:** MIT (Copyright (c) 2025 Daniel Ávila)
> **Original Claude Code skill:** `executing-marketing-campaigns` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Executing Marketing Campaigns

This Skill helps marketing teams plan campaigns, develop messaging, manage execution across channels, and measure results. Use this when developing marketing strategies, creating campaign content, planning social media, drafting emails, or analyzing campaign performance.

## Quick Navigation

- **Campaign Planning**: See [campaigns.md](reference/campaigns.md) for structured campaign development
- **Content Creation**: See [content.md](reference/content.md) for copywriting guidelines and templates
- **Social Media**: See [social_media.md](reference/social_media.md) for platform-specific strategies
- **Email Marketing**: See [email.md](reference/email.md) for email templates and best practices
- **Analytics & Measurement**: See [analytics.md](reference/analytics.md) for KPIs and reporting
- **Brand Guidelines**: See [brand.md](reference/brand.md) for company voice and visual standards
- **Templates & Tools**: See [templates.md](reference/templates.md) for ready-to-use templates

## Core Principles

### Key Marketing Terminology (Consistent Throughout)
- **Campaign**: A coordinated set of marketing activities with unified messaging around a specific goal
- **Channels**: Distribution platforms (email, social media, paid ads, blog, etc.)
- **Target Audience**: Specific demographic/psychographic segments the campaign addresses
- **Engagement Rate**: Percentage of audience who interact with content
- **Conversion**: A desired action (signup, purchase, demo request, etc.)
- **CTR (Click-Through Rate)**: Percentage of impressions that result in clicks
- **CAC (Customer Acquisition Cost)**: Total marketing spend divided by new customers acquired

### Workflow: Campaign Development & Execution

When developing a marketing campaign, follow this structured approach:

1. **Define Objectives**
   - What business goal does this campaign support? (lead generation, brand awareness, product launch, retention)
   - What is the target conversion or engagement metric?
   - What's the timeline?

2. **Identify Target Audience**
   - Who are we reaching?
   - What are their pain points and motivations?
   - Where do they spend time online?

3. **Develop Campaign Strategy**
   - Core message/value proposition
   - Channel mix (which channels reach this audience best?)
   - Content themes and messaging pillars
   - Competitive positioning

4. **Create Campaign Assets**
   - Refine messaging for each channel
   - Create copy, visuals, and interactive elements
   - Ensure brand consistency (see [brand.md](reference/brand.md))
   - Develop email sequences, social posts, landing pages as needed

5. **Plan Campaign Execution**
   - Timeline and launch date
   - Channel-specific scheduling
   - Responsible team members
   - Budget allocation

6. **Set Up Measurement**
   - Define success metrics and KPIs
   - Establish baseline/benchmark
   - Plan reporting cadence
   - Identify monitoring tools

7. **Launch & Monitor**
   - Execute across channels
   - Track performance daily
   - Make real-time optimizations
   - Document learnings

8. **Analyze & Report**
   - Compare results to targets
   - Calculate ROI and campaign efficiency
   - Document what worked/what didn't
   - Recommend improvements for future campaigns

### Decision Framework: Channel Selection

**High Urgency + Broad Audience** → Paid advertising, email (existing list)
**Long Sales Cycle + Technical Audience** → Content marketing, LinkedIn
**Quick Feedback Needed** → Social media, paid social testing
**Build Thought Leadership** → Blog, webinars, case studies
**Direct Customer Outreach** → Email sequences, sales outreach
**Awareness + Engagement** → Social media, community building

## Common Challenges & Solutions

**Problem**: Campaign messaging isn't resonating
**Solution**: Review target audience definition, test different value propositions in paid ads first, analyze engagement data for what topics generate interest

**Problem**: Low email open rates
**Solution**: Test subject lines, adjust send times, verify email list quality is high, improve sender reputation

**Problem**: Can't isolate campaign impact
**Solution**: Use UTM parameters consistently, maintain separate landing pages per campaign, ensure analytics tracking is configured

**Problem**: Budget wasted on wrong channels
**Solution**: Start with channel audit showing where target audience is, begin with paid testing on multiple channels, allocate budget based on performance data

## Collaboration Tips

- **With Product Team**: Share competitive positioning and customer feedback from campaigns
- **With Sales Team**: Provide campaign context and lead scoring criteria
- **With Design Team**: Brief them on brand guidelines and campaign visual direction
- **With Analytics Team**: Define metrics upfront, request custom dashboards

---

## Next Steps

1. Start with [campaigns.md](reference/campaigns.md) if you're planning a new campaign
2. Use [content.md](reference/content.md) for copywriting and messaging
3. Reference [templates.md](reference/templates.md) for ready-to-use formats
4. Check [analytics.md](reference/analytics.md) to set up measurement

**Note**: Always verify current marketing performance, budget constraints, and competitive landscape before starting. This Skill provides frameworks and best practices but should be adapted to your company's specific situation.
