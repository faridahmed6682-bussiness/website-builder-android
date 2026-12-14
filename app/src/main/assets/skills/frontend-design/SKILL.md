---
name: frontend-design
description: Design and build polished, responsive website UI (React + TypeScript + Tailwind by default) that looks intentional, not templated.
triggers: design, ui, ux, layout, landing page, homepage, website, webpage, frontend, front-end, styling, css, tailwind, component, responsive, mobile view, hero section, look and feel, redesign, make it beautiful, ওয়েবসাইট, ডিজাইন, পেজ বানাও
---

# Frontend design

Read this before the first frontend write of a turn. It is mandatory:
the app blocks the first `write_file` / `edit_file` to a frontend file
until this skill has been read in the session.

## Workflow in this app

1. Look first: `list_files`, then `read_file` the entry files
   (`src/App.tsx`, `src/index.css`, `index.html`, tailwind config if
   present). Match the existing stack; default for a new site is
   React + TypeScript + Tailwind, plain HTML only if the user asked.
2. Decide the design in one short pass before writing: audience,
   one primary action, colour palette (1 brand colour + neutrals +
   1 accent), type scale, spacing rhythm. State it briefly to the
   user, then build.
3. Write files with `write_file` (new) / `edit_file` (small change).
   One component per file under `src/components/`; keep `App.tsx`
   as composition, not a dumping ground.
4. Verify: `read_file` what you wrote, check imports/exports line
   up, then tell the user what to look at in the preview. There is
   no build step on the device — never claim it compiled.

## Design rules

- Hierarchy first: one clear headline, one primary call to action
  per screen. Size, weight and space create hierarchy; colour is
  the last resort, not the first.
- Mobile first: design the ~360px layout, then widen with
  `sm:` / `md:` / `lg:`. No horizontal scroll, tap targets at
  least 44px, text at least 16px for body copy.
- Spacing system: use a 4/8px rhythm (Tailwind `p-2/4/6/8`,
  `gap-4/6/8`). Random one-off margins read as sloppy.
- Colour: define palette once (CSS variables or tailwind theme),
  reuse it. Body text contrast at least 4.5:1. Avoid pure black
  on pure white for large areas; near-black on off-white is calmer.
- Typography: at most two font families, a clear scale
  (e.g. 14/16/20/28/40), line-height ~1.5 for body, tighter for
  headings. Load fonts with `display=swap`.
- Real content, not lorem ipsum: write the user's actual shop /
  business copy. Prices, names and phone numbers come from the
  user — never invent them; use `ask_question` if a key fact is
  missing and guessing would waste work.
- States are part of the design: hover, focus-visible, active,
  disabled, loading, empty and error states for every interactive
  element and list. A button with no pressed state feels broken.
- Images: set explicit aspect ratios (`aspect-video` etc.) so the
  layout does not jump; meaningful `alt` text; lazy-load below the
  fold. No hotlinked stock URLs that may die — prefer CSS/SVG or
  user-provided images.
- Motion: subtle and purposeful (150–300ms ease-out), respect
  `prefers-reduced-motion`. No animation that blocks reading.
- Avoid the templated look: no generic purple-gradient hero with
  three identical feature cards unless the user asked for it.
  Vary section rhythm, use the business's real photos/products,
  and let whitespace do the work.

## Before you finish

- Re-read the changed files; check every import resolves to a
  file that exists (`list_files` / `search_files`).
- Check the smallest screen mentally: nav collapses, tables
  scroll or stack, long Bengali/English words wrap.
- Summarise what changed and what the user should check in the
  preview, in the user's language.
