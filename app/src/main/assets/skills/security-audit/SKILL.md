---
name: security-audit
description: Detect secrets and common vulnerabilities in generated code: leaked API keys, XSS, injection, insecure storage, overly broad permissions.
triggers: security, security audit, vulnerability, secret, leaked key, xss, injection, safe, audit
---

# Security Audit Skill
1. Scan every generated file before presenting: grep for key-like literals (AIza, sk-, ghp_, xoxb-, AKIA, Bearer tokens, passwords) — a real key in code is a defect, never ship it. Use detect_secrets.
2. Check for common vulnerabilities: XSS (unescaped user input into innerHTML), injection (unsanitised input into queries/commands), secrets in URLs or logs, localStorage holding tokens, overly broad Firebase rules (allow read/write: if true on all paths).
3. Fix what you find: move secrets to env vars / the Keys tab, escape output, validate input, tighten rules. Re-scan after the fix.
4. Never write a real API key, token or password into generated code, config, logs or chat — keys come only from env vars or the Keys tab at runtime.
