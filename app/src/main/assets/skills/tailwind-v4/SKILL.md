---
name: tailwind-v4
description: Style with Tailwind CSS v4: smaller config, container queries, 3D transforms, and the v3 upgrade path. Use for utility-first responsive UIs.
triggers: tailwind v4, tailwind, css, uis
---

> **Source:** ssrjkk/agent-skills — `.claude/skills/frontend/tailwind-v4/SKILL.md`
> **License:** MIT (Copyright (c) 2026 ssrjkk)
> **Original Claude Code skill:** `tailwind-v4` (tools: not stated; model: inherit)
> **Adapted for Website Builder:** website-builder site (TypeScript/Node/Express on port 3000) + Kotlin/Android app.

## Website Builder adaptation notes

- **Website Builder role:** this skill's prompt maps to the Website Builder multi-agent team. The **Planner** owns requirements and the checklist below; the **Coder** implements; the **Reviewer** checks correctness and safety; the **Tester** validates behaviour and failure modes. Read this file with `view_file` before following it.
- **Tools:** Claude Code tools map to Website Builder tools — Read/Glob/Grep → `view_file`, Write/Edit → `replace_file_content`, Bash → `run_command`, plus `read_skill`, `compile_applet`, `lint_applet`, `generate_image`.
- **Models — free only:** use `gemini-3.8-flash`, `gemini-3.5-flash-lite`, Groq, or OpenRouter free models. Never use paid models, paid APIs, or paid inference endpoints. Model choice follows the existing Website Builder `gemini-api` skill (`@google/genai` SDK, server-side keys behind `/api/*` Express routes).
- **No hooks, no plugins, no MCP servers.** Any upstream hook/plugin/MCP reference is dropped. Where the original text says "hook" or "MCP server", use the equivalent Website Builder tool call or ask the Website Builder Planner instead.
- **Verification:** `npx tsc --noEmit`, `npm run build`, `npm run lint` (site) / `ktlint`, Android Lint (app). No keys or secrets in code, logs, or chat.

# Tailwind CSS v4

> Harness Tailwind CSS v4's CSS-first configuration, new utilities, and performance improvements.

## Quick Start
```css
/* app.css — Tailwind v4 CSS-first configuration */
@import "tailwindcss";

/* Native CSS custom properties for theme */
@theme {
  --color-brand: #6c5ce7;
  --color-brand-light: #a29bfe;
  --font-display: "Inter", sans-serif;
  --breakpoint-3xl: 120rem;
  --animate-fade-in: fade-in 0.5s ease-in-out;
}

@keyframes fade-in {
  from { opacity: 0; }
  to { opacity: 1; }
}

/* @apply with modern CSS features */
.btn-primary {
  @apply bg-brand text-white px-4 py-2 rounded-lg 
         hover:bg-brand-light transition-colors
         focus-visible:outline-2 focus-visible:outline-brand;
}

/* Container queries with @cq-* */
.card-grid {
  @apply grid grid-cols-1 gap-4;
  @container (min-width: 30rem) {
    @apply grid-cols-2;
  }
  @container (min-width: 50rem) {
    @apply grid-cols-3;
  }
}
```

```html
<!-- v4 new features -->
<div class="
  /* 3D transforms */
  perspective-1000 rotate-x-45 rotate-y-30
  
  /* Scroll-driven animations */
  scroll-mt-20 scroll-snap-align-start
  
  /* New color functions */
  bg-linear-to-r from-red-500 to-blue-500
  
  /* Field sizing */
  field-sizing-content

  /* Text balancing */
  text-balance
  
  /* Inset shadows */
  shadow-inner-sm

  /* Container queries */  
  @max-md:flex-col @min-lg:flex-row
">
```

## Key Concepts
Tailwind v4 is CSS-first (no tailwind.config.js). New features: `@theme` directive, container queries, 3D transforms, scroll-driven animations, CSS `@layer` support, `text-balance`, and `field-sizing`.

## When to Use
- New projects starting with Tailwind v4
- Upgrading from v3 for smaller config and new features
- Projects needing container queries or 3D transforms

## Step-by-Step
1. Install v4: `npm install tailwindcss @tailwindcss/vite` and add the Vite plugin (or the PostCSS equivalent).
2. Create CSS entry: `@import "tailwindcss";` in your main CSS file — no `tailwind.config.js` needed.
3. Theme via `@theme`: define design tokens (colors, fonts, breakpoints, animations) as CSS custom properties.
4. Use v4 utilities: container queries (`@container`, `@min-*`/`@max-*`), 3D transforms, `text-balance`, `field-sizing`.
5. Compose with `@apply` inside modern CSS (`@layer`, nesting) and reference `@theme` tokens.
6. Build and verify: run the dev server, then compare production CSS size vs a v3 baseline; no v3 migration warnings.

## Examples
```css
/* app.css — custom variant + data attribute styling */
@import "tailwindcss";

@theme {
  --color-brand: #6c5ce7;
  --font-display: "Inter", sans-serif;
}

@custom-variant data-active (&[data-active="true"]);

.card[data-active="true"] {
  @apply border-brand text-brand bg-brand/10;
}
```
```html
<!-- v4 responsive + container query combo -->
<div class="@container">
  <div class="
    grid grid-cols-1
    @min-lg:grid-cols-3
    max-md:flex-col
    space-y-4
  ">
    <section class="text-balance shadow-inner-sm">Card A</section>
    <section class="bg-linear-to-r from-violet-500 to-fuchsia-500">Card B</section>
  </div>
</div>
```

## Best Practices
- Configure the theme via CSS `@theme` tokens, not config files.
- Use utility-first classes; extract components only when repeated.
- Leverage responsive and state variants (`hover:`, `md:`).
- Use `@apply` sparingly; prefer utilities in markup.
- Add custom utilities with `@utility` for repeated patterns.
- Enable content scanning for your template paths.

## Troubleshooting
- Classes not generated: check the content globs.
- Build too slow: narrow the content paths.
- Override issues: use variant ordering or `!` for important.
- v4 vs v3 config: migrate `tailwind.config` to CSS `@theme`.

## Validation
1. `@theme` custom properties are available in all utility classes
2. Container queries respond at correct breakpoints
3. Build output is smaller than equivalent v3 configuration
4. No v3 migration warnings during build
