---
name: open-code-review-delegate
description: NOT AVAILABLE on this site: Alibaba Open Code Review delegation was removed — use the built-in code-review skill and reviewer pass instead.
triggers: open code review, open-code-review, ocr delegation, ocr delegate, delegate review, delegation mode, alibaba code review
---

# Open Code Review — delegation mode (NOT AVAILABLE)
1. NOT AVAILABLE (R1 H4): OCR delegation review is NOT wired on this site — the server never appends OCR's selection to the reviewer-pass brief, there is no ocr CLI integration, and no `ocr` tool exists. Do not call `ocr`, do not tell the user a delegation review ran, and do not claim the server runs one automatically. This skill entry stays in the registry only so a model that discovers it gets this honest answer instead of instructions for a missing feature.
2. WHAT TO DO INSTEAD: use the built-in reviewer pass (code-review skill + the reviewer's own read tools). For a second opinion on a diff, read the changed files with view_file / git_diff and review them against the same rules yourself.
3. WHY IT WAS REMOVED: OCR delegation needs a git checkout (Git >= 2.41); session builds live in projects/<session>/, which are not git checkouts, so delegation could never run for the builds this site actually makes.
