---
name: multi-file-context-diff
description: Reads multiple workspace files together, tracks line-by-line diffs, and preserves cross-file consistency.
triggers: multi-file, diff, compare, refactor, context, cross-file
---

# Multi-File Context & Diff Management Skill
1. Use 'read_multiple_files' or 'view_file' to load related frontend, backend, and type definition files before making cross-file edits.
2. Use 'compute_file_diff' or 'git_diff' to verify exact line changes and ensure imports, types, and API contracts stay synchronized.
