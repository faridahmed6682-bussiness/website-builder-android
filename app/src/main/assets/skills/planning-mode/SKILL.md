---
name: planning-mode
description: Clarifying ambiguous user requests with ask_question and producing structured architectural implementation plans before coding.
triggers: plan, architecture, clarify, design first, spec
---

# Planning Mode & Focus Mode Skill
1. When requirements are ambiguous or multi-faceted, call 'ask_question' with concise plain-text questions and 2-6 short options.
2. Outline clear architectural decisions (files to create/edit, data models, verification steps) before writing code.
3. In Focus Mode (when a user targets a specific CSS selector or UI element), apply surgical edits via 'replace_file_content' without disturbing unrelated sections.

## BACKEND RULE — FRONTEND-ONLY BY DEFAULT (user rule, never override)
4. DEFAULT BUILDS ARE FRONTEND-ONLY (HTML/CSS/JS/React). Do NOT plan any backend, Auth, Firestore or Firebase work unless the user explicitly asked for backend or Firebase work. Never add Firebase "just in case".
5. If the request IMPLIES backend needs (login, saving user data, orders, user accounts) but the user did NOT say backend/Firebase: ask ONCE with ask_question ("Add a Firebase backend (login + database)?") and plan backend ONLY on yes. If no, plan frontend-only.
6. When backend work IS asked for, Firebase is the DEFAULT backend: plan Firebase-direct (browser → Firebase Auth + Firestore + Storage + Hosting), no Express. Express ONLY if the user explicitly says the word "Express" (or asks for a custom Node/Express server) — NEVER add an Express server on your own. If server logic is needed and the user did NOT ask for Express, plan Firebase Cloud Functions first — and ask before adding any server at all. (Cloning a repo that already contains Express is different: leave its code as-is.)
