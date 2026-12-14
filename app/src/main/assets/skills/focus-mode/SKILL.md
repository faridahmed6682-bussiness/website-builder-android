---
name: focus-mode
description: Applies surgical edits to specific CSS selectors or selected UI components without modifying surrounding code.
triggers: focus mode, css selector, edit element, targeted edit, selected element, highlighted component
---

# Focus Mode Skill
1. When user selects a specific element (by CSS selector, ID, or class), locate its exact lines in the target file.
2. Use 'replace_file_content' to make a single contiguous edit to that component only.
3. Preserve all existing event handlers, state bindings, and props of surrounding sibling elements.
