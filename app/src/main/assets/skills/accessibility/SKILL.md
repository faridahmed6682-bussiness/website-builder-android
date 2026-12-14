---
name: accessibility
description: Make websites usable with screen readers, keyboard, low vision and touch: semantics, labels, contrast, focus and motion.
triggers: accessibility, a11y, screen reader, keyboard, aria, contrast, alt text, accessible, অ্যাক্সেসিবিলিটি
---

# Accessibility

Accessibility is part of done, not a polish pass. Check it while
building (see `frontend-design` via `read_skill`), and audit with
`search_files` / `read_file` when asked.

## Rules

- Semantics first: real `<button>` for actions, `<a>` for links,
  `<label>` tied to every input, heading levels in order
  (one `h1`), lists as lists, landmarks (`header`, `nav`,
  `main`, `footer`). A clickable `<div>` is a bug.
- Names: every interactive element has an accessible name —
  visible text, or `aria-label` for icon-only buttons. Images
  get meaningful `alt`; decorative images get `alt=""`.
- Keyboard: everything reachable and operable by keyboard alone,
  visible `focus-visible` ring (never `outline: none` without a
  replacement), logical tab order, Esc closes dialogs/menus,
  focus returns to the opener when a dialog closes.
- Contrast: body text at least 4.5:1, large text and UI
  boundaries at least 3:1. Never convey meaning by colour alone
  (add icon/text, e.g. "Error: …" not just a red border).
- Touch & zoom: targets at least 44×44px with spacing, layout
  survives 200% zoom and a 360px screen, no horizontal scroll.
- Forms: errors named in text next to the field and announced
  (`aria-describedby` / live region), required fields marked in
  text not colour only, autocomplete attributes on name/phone/
  email fields.
- Motion & media: respect `prefers-reduced-motion`, no
  auto-playing sound, captions/transcript for video, nothing
  flashing more than 3 times per second.
- Language: set `lang` correctly (`bn` for Bengali content) so
  screen readers pronounce it right; keep link text meaningful
  ("Price list", not "click here").

## Audit workflow in this app

1. `search_files` for `onClick` on non-button elements, `<img`
   without `alt`, `outline-none`, placeholder-only inputs.
2. `read_file` the main pages/components; walk the tab order and
   heading outline mentally.
3. Report findings by user impact ("a screen-reader user cannot
   submit the order form — the button has no name"), file and
   line, with the smallest fix. Fix with `edit_file` if asked,
   then re-read to verify.
