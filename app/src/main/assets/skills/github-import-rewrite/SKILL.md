---
name: github-import-rewrite
description: Cross-framework rewrite protocol when an imported project uses an unsupported runtime or mobile framework (Flutter, Python, Go, React Native).
triggers: rewrite, python, django, flask, fastapi, flutter, react-native, go
---

# GitHub Cross-Framework Rewrite Skill
1. Catalog core endpoints, data models, UI routes, and authentication flows from the source repo.
2. Target Stack: Vite + React + TypeScript + Tailwind CSS + Express (server.ts) on port 3000.
3. Reimplement core 3-5 workflows cleanly with in-memory or local persistence, verify with compile_applet + lint_applet + run_build + run_tests.
