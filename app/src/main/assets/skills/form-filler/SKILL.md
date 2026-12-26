---
name: form-filler
description: Safe, script-free playbook for mapping structured data into web forms, multi-step wizards, and PDF forms with strict validation and user review before submission.
triggers: form filler, web form, pdf form, autofill, ফর্ম ফিলাপ, ফর্ম পূরণ, অটোফিল
---

> **Source:** Local Website Builder playbook (script-free workflow, no external scripts or installers)
> **License:** MIT (original concise workflow for Website Builder Android)

## Adaptation Notes
- Pure Markdown workflow — **no shell commands, no browser-automation scripts, no installers**.
- Never auto-submit irreversible actions (payments, legal filings, bank/tax forms, account deletions, password changes) or invent missing personal details. Always pause for user review and leave signatures/CAPTCHAs to the user.

# Form Filler Playbook

Use this workflow when building form-autofill features, mapping user-supplied data into web or PDF forms, or designing multi-step onboarding/application wizards.

## 1. Inventory Target Fields
- List every visible input: label, type (`text`, `email`, `tel`, `date`, `select`, `radio`, `checkbox`, `file`), required status, validation rules, and max length.
- Group fields by section or step so multi-step wizards keep consistent state across Back/Next transitions.
- Flag sensitive fields (password, OTP, national ID, card number, signature, consent checkboxes) that must never be stored in plain text or auto-confirmed.

## 2. Normalize & Map User Data
- Match source keys to target fields explicitly (avoid silent fuzzy guesses on high-stakes fields like DOB, ID numbers, or amounts).
- Normalize formats cleanly:
  - Dates to the form's required pattern (`YYYY-MM-DD`, `DD/MM/YYYY`, etc.).
  - Phone numbers with/without country code per field mask.
  - Trim extra whitespace and normalize Bengali/English digits when the target field requires ASCII digits.
- Mark any unknown or ambiguous field as **needs user input** instead of fabricating placeholders.

## 3. Validate Before Fill or Submit
- Check required fields, regex/format rules, numeric bounds, dropdown options, and conditional dependencies ("If Country = BD, show Division").
- Surface clear, field-level inline error messages in the user's language (Bengali or English) and preserve entered values on error.

## 4. Accessible & Reliable UX
- Provide proper `<label>`/`contentDescription` bindings, logical focus order, keyboard `next`/`done` actions, and clear `48dp`+ touch targets on mobile.
- Support Save Draft / Restore Draft (excluding secrets) so users do not lose long form progress.
- Show a final **Review & Confirm** summary before any real submission.
